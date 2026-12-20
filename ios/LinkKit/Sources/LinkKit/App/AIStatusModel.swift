import Foundation
import Observation

/// Link AI's status (`GET /v1/ai/status`): this month's OpenAI use, its estimated cost and what
/// needs a look. Read when Settings or Settings › Link AI opens; in memory only. An older Link
/// answers `404`: the status hides and the rest of Link AI works as before.
@MainActor
@Observable
public final class AIStatusModel {
    /// Link's last answer; kept while Link can't be reached.
    public private(set) var status: AIStatus?
    /// `404`: a Link from before the status.
    public private(set) var notFound = false
    /// The last read failed (the last answer stays).
    public private(set) var failed = false
    public private(set) var loading = false

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var reading: Task<Void, Never>?
    /// Bumped by sign-out: a late answer for the phone before is dropped.
    @ObservationIgnored private var generation = 0

    public init(log: @escaping LinkLogger = { _ in }) {
        self.log = log
    }

    /// Reads the status; a second caller waits for the read on its way.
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

    /// Reads without waiting (a screen opened).
    public func reloadSoon() {
        Task { @MainActor [weak self] in await self?.reload() }
    }

    private func read() async {
        guard let api = api() else { return }
        let gen = generation
        loading = true
        defer { if gen == generation { loading = false } }
        do {
            let s = try await api.aiStatus()
            guard gen == generation else { return }
            status = s
            notFound = false
            failed = false
            log("ai status loaded month=\(s.month) seconds=\(s.seconds) issues=\(s.issueValues.map(\.rawValue).joined(separator: ","))")
        } catch is CancellationError {
            return
        } catch let e as APIError {
            guard gen == generation else { return }
            log("ai status read failed status=\(e.httpStatus) code=\(e.code)")
            if e.httpStatus == 401 { onUnauthorized() }
            if e.httpStatus == 404 {
                notFound = true
                status = nil
                failed = false
            } else {
                failed = true
            }
        } catch {
            guard gen == generation else { return }
            failed = true
        }
    }

    /// Sign-out: everything goes.
    func clear() {
        generation += 1
        reading?.cancel()
        reading = nil
        status = nil
        notFound = false
        failed = false
        loading = false
    }

    /// Waits for the read on its way (tests).
    public func settle() async {
        for _ in 0..<20 { await Task.yield() }
        await reading?.value
    }
}
