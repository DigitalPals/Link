import Foundation
import Observation

/// the owner's vocabulary (`/v1/vocabulary`): the names and words transcripts at home spell his way.
/// One list on Link for every phone, kept apart from the calls. Held in memory only, never
/// written to disk or logged: log lines carry counts, versions and error codes.
///
/// A change shows at once and is sent as the whole new list with the version it was made
/// from, one at a time. When another phone changed the list meanwhile (`409
/// vocabulary_changed`), it is read again and the same change made on it and sent again.
@MainActor
@Observable
public final class VocabularyModel {
    /// Sends of one change, the first one included, before it gives up on 409s.
    static let tries = 3

    /// The list as shown: Link's, with the change on its way made on it.
    public private(set) var terms: [String] = []
    /// Link's version; nil before its first answer.
    public private(set) var version: Int64?
    /// A read is on its way.
    public private(set) var loading = false
    /// A change is on its way.
    public private(set) var saving = false
    /// The last read or change couldn't reach Link.
    public private(set) var offline = false
    /// `404`: a Link from before the vocabulary.
    public private(set) var notFound = false
    /// Why the last change didn't happen; cleared by the next one.
    public private(set) var error: String?

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var server: [String] = []
    @ObservationIgnored private var queue: [VocabularyChange] = []
    @ObservationIgnored private var worker: Task<Void, Never>?
    @ObservationIgnored private var reading: Task<Void, Never>?
    /// Bumped by sign-out: a late answer for the phone before is dropped.
    @ObservationIgnored private var generation = 0

    public init(log: @escaping LinkLogger = { _ in }) {
        self.log = log
    }

    /// Link has answered and a change can be sent.
    public var editable: Bool { version != nil && !offline && !notFound }

    /// The list has `term`, written any way.
    public func contains(_ term: String) -> Bool { VocabularyRules.contains(terms, term) }

    // MARK: Reading

    /// Reads the list; a second caller waits for the read on its way.
    public func reload() async {
        if let reading {
            await reading.value
            return
        }
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            await self.read()
        }
        reading = task
        await task.value
        reading = nil
    }

    /// Reads the list without waiting (a screen opened, a spelling remembered).
    public func reloadSoon() {
        Task { @MainActor [weak self] in await self?.reload() }
    }

    private func read() async {
        guard let api = api() else { return }
        let gen = generation
        loading = true
        defer { if gen == generation { loading = false } }
        do {
            let v = try await api.vocabulary()
            guard gen == generation else { return }
            accept(v)
            log("vocabulary loaded count=\(v.terms.count) version=\(v.version)")
        } catch let e as APIError {
            guard gen == generation else { return }
            offline = false
            log("vocabulary read failed status=\(e.httpStatus) code=\(e.code)")
            if e.httpStatus == 401 { onUnauthorized() }
            if e.httpStatus == 404 { notFound = true }
        } catch is CancellationError {
            return
        } catch {
            guard gen == generation else { return }
            offline = true
        }
    }

    private func accept(_ v: Vocabulary) {
        server = v.terms
        version = v.version
        offline = false
        notFound = false
        recompute()
    }

    // MARK: Changing

    /// Checks a change against the list as shown, shows it and sends it. Returns why it
    /// can't be made (and sets `error`), or nil; a refusal from Link comes later in `error`.
    @discardableResult
    public func change(_ change: VocabularyChange) -> String? {
        let next: [String]
        switch VocabularyRules.apply(change, to: terms) {
        case .failure(let refusal):
            error = refusal.message
            return refusal.message
        case .success(let list):
            next = list
        }
        if next == terms { return nil }
        guard editable else {
            let message = notFound ? VocabularyRules.notFound : VocabularyRules.unreachable
            error = message
            return message
        }
        error = nil
        queue.append(change)
        recompute()
        saving = true
        if worker == nil {
            worker = Task { @MainActor [weak self] in
                await self?.drain()
                self?.worker = nil
            }
        }
        return nil
    }

    /// Adds a term and waits for Link's answer: nil once it is saved, else why not.
    public func add(_ term: String) async -> String? {
        if let refusal = change(.add(term)) { return refusal }
        await worker?.value
        return error
    }

    private func drain() async {
        while let next = queue.first {
            await send(next)
            guard !queue.isEmpty else { break }
            queue.removeFirst()
            if offline { queue.removeAll() }
            recompute()
        }
        saving = false
    }

    private func send(_ change: VocabularyChange) async {
        let gen = generation
        for _ in 0..<Self.tries {
            guard let api = api(), let version else {
                error = VocabularyRules.unreachable
                return
            }
            let next: [String]
            switch VocabularyRules.apply(change, to: server) {
            case .failure(let refusal):
                // Made on another phone already (a duplicate add): nothing to send.
                if refusal.message != VocabularyRules.duplicate { error = refusal.message }
                return
            case .success(let list):
                next = list
            }
            if next == server { return }
            do {
                let v = try await api.putVocabulary(Vocabulary(version: version, terms: next))
                guard gen == generation else { return }
                accept(v)
                log("vocabulary saved \(change) count=\(v.terms.count) version=\(v.version)")
                return
            } catch let e as APIError {
                guard gen == generation else { return }
                log("vocabulary \(change) failed status=\(e.httpStatus) code=\(e.code)")
                if e.httpStatus == 401 {
                    onUnauthorized()
                    return
                }
                if e.httpStatus == 409 {
                    await read()
                    continue
                }
                if e.httpStatus == 404 {
                    notFound = true
                    error = VocabularyRules.notFound
                } else {
                    error = VocabularyRules.refused
                }
                return
            } catch is CancellationError {
                return
            } catch {
                guard gen == generation else { return }
                offline = true
                self.error = VocabularyRules.unreachable
                return
            }
        }
        error = VocabularyRules.busy
    }

    /// The list as shown: Link's with the queued changes made on it.
    private func recompute() {
        var list = server
        for c in queue {
            if case .success(let next) = VocabularyRules.apply(c, to: list) { list = next }
        }
        terms = list
    }

    /// Sign-out: everything goes.
    func clear() {
        generation += 1
        worker?.cancel()
        worker = nil
        reading?.cancel()
        reading = nil
        queue = []
        server = []
        terms = []
        version = nil
        loading = false
        saving = false
        offline = false
        notFound = false
        error = nil
    }

    /// Waits for the reads and changes on their way (tests).
    public func settle() async {
        for _ in 0..<20 {
            for _ in 0..<10 { await Task.yield() }
            if let worker { await worker.value; continue }
            if let reading { await reading.value; continue }
            return
        }
    }
}
