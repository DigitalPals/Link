import Foundation
import Observation

/// The favourites on this phone (contract 4.8): one ordered list of numbers on the Link
/// server, the same on every phone. The last list the server gave is kept in app-private
/// storage, so favourites call offline; changing them needs the server.
///
/// A change shows at once and is sent as the whole new list with the version it was made
/// from, one change at a time. When the other phone changed the list meanwhile
/// (`409 favourites_changed`), the list is read again and the same one change (add, remove
/// or move) is made on it and sent again.
@MainActor
@Observable
public final class FavouritesModel {
    public static let unreachable = "Can't reach the Link server."
    public static let busy = "The favourites keep changing on another phone. Try again."
    /// Sends of one change, the first one included, before it gives up on 409s.
    static let tries = 3

    /// The list as shown: the server's, with the changes on their way made on it. E.164.
    public private(set) var numbers: [String] = []
    /// The server's version of the list; nil before the first answer (and without a cache).
    public private(set) var version: Int64?
    /// The server answered since launch.
    public private(set) var loaded = false
    /// The last request couldn't reach the Link server.
    public private(set) var offline = false
    /// A change is on its way.
    public private(set) var saving = false
    /// Why the last change didn't happen; cleared by the next one.
    public private(set) var error: String?

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let store: FavouritesStore
    @ObservationIgnored private let log: LinkLogger
    /// The list as the server last gave it.
    @ObservationIgnored private var server: [String] = []
    /// Changes not sent yet, oldest first.
    @ObservationIgnored private var queue: [FavouriteChange] = []
    @ObservationIgnored private var worker: Task<Void, Never>?
    @ObservationIgnored private var reloadTask: Task<Void, Never>?
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    /// `byKey` and its keys as a set, for the list they were made from.
    @ObservationIgnored private var keyIndex: (numbers: [String], keys: [String: String], set: Set<String>)?

    public init(store: FavouritesStore, log: @escaping LinkLogger = { _ in }) {
        self.store = store
        self.log = log
        reloadLocal()
    }

    /// Edit, add and remove need the server: off while it can't be reached, and before
    /// there is any list to change.
    public var editable: Bool { version != nil && !offline }

    /// The number is a favourite (by contact key, so any way of writing it counts).
    public func contains(_ number: String?) -> Bool {
        guard let number, let key = ContactNumber.key(number) else { return false }
        return byKey()[key] != nil
    }

    /// The favourite as the list writes it, for a number written any way.
    public func favourite(for number: String) -> String? {
        guard let key = ContactNumber.key(number) else { return nil }
        return byKey()[key]
    }

    /// Contact key → the first favourite with it, for the list as it is now (read through
    /// `numbers`, so a screen that asks is told when the list changes).
    private func byKey() -> [String: String] {
        index().keys
    }

    /// The contact keys of the favourites (the lists' stars), for the list as it is now.
    public var keys: Set<String> { index().set }

    private func index() -> (numbers: [String], keys: [String: String], set: Set<String>) {
        let numbers = numbers
        if let k = keyIndex, k.numbers == numbers { return k }
        var keys: [String: String] = [:]
        for n in numbers {
            if let key = ContactNumber.key(n), keys[key] == nil { keys[key] = n }
        }
        let k = (numbers, keys, Set(keys.keys))
        keyIndex = k
        return k
    }

    // MARK: Loading

    /// Reads the list; one read at a time, a second caller waits for it.
    public func reload() async {
        if let running = reloadTask {
            await running.value
            return
        }
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            await self.load()
        }
        reloadTask = task
        await task.value
        reloadTask = nil
    }

    public func reloadSoon() {
        spawn { await self.reload() }
    }

    /// The `favourites` event: the list is at `version` on the server.
    public func changed(version: Int64) {
        guard version != self.version else { return }
        reloadSoon()
    }

    private func load() async {
        guard let api = api() else { return }
        do {
            let r = try await api.favourites()
            accept(r, fromChange: false)
            log("favourites loaded count=\(r.favourites.count) version=\(r.version)")
        } catch let e as APIError {
            offline = false
            if e.httpStatus == 401 { onUnauthorized() }
        } catch is CancellationError {
            return
        } catch {
            offline = true
        }
    }

    // MARK: Changing

    /// Checks a change against the list as shown, shows it at once and sends it. Returns
    /// why it can't be made (and sets `error`), or nil; a refusal from the server comes
    /// later, in `error`, and the list goes back to the server's.
    @discardableResult
    public func change(_ change: FavouriteChange) -> String? {
        let next: [String]
        switch FavouritesRules.apply(change, to: numbers) {
        case .failure(let refusal):
            error = refusal.message
            return refusal.message
        case .success(let list):
            next = list
        }
        if next == numbers { return nil }
        guard editable else {
            error = Self.unreachable
            return Self.unreachable
        }
        if let refusal = FavouritesRules.check(next) {
            error = refusal.message
            return refusal.message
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

    /// Sends the queued changes one by one.
    private func drain() async {
        saving = true
        while let next = queue.first {
            await send(next)
            // Sign-out emptied the queue meanwhile.
            guard !queue.isEmpty else { break }
            queue.removeFirst()
            if offline {
                // The rest can't be sent either: the list goes back to the server's.
                queue.removeAll()
            }
            recompute()
        }
        saving = false
    }

    /// One change: made on the server's list, checked, sent; after a 409 the list is read
    /// again and the change made on it again.
    private func send(_ change: FavouriteChange) async {
        for _ in 0..<Self.tries {
            guard let api = api(), let version else {
                fail(Self.unreachable)
                return
            }
            let next: [String]
            switch FavouritesRules.apply(change, to: server) {
            case .failure(let refusal):
                error = refusal.message
                return
            case .success(let list):
                next = list
            }
            // The other phone made the same change meanwhile.
            if next == server { return }
            if let refusal = FavouritesRules.check(next) {
                error = refusal.message
                return
            }
            do {
                let r = try await api.putFavourites(FavouritesPutRequest(numbers: next, version: version))
                accept(r, fromChange: true)
                log("favourites saved count=\(r.favourites.count) version=\(r.version)")
                return
            } catch let e as APIError where e.httpStatus == 409 {
                log("favourites changed on the server (version \(version)); reading them again")
                do {
                    accept(try await api.favourites(), fromChange: true)
                } catch let e as APIError {
                    if e.httpStatus == 401 { onUnauthorized() }
                    error = Self.message(e)
                    return
                } catch is CancellationError {
                    return
                } catch {
                    fail(Self.unreachable)
                    return
                }
            } catch let e as APIError {
                if e.httpStatus == 401 {
                    onUnauthorized()
                    return
                }
                log("favourites change refused code=\(e.code)")
                error = Self.message(e)
                return
            } catch is CancellationError {
                return
            } catch {
                fail(Self.unreachable)
                return
            }
        }
        error = Self.busy
    }

    private func fail(_ message: String) {
        offline = true
        error = message
    }

    /// What a refusal from the server says.
    static func message(_ e: APIError) -> String {
        if let refusal = NumberRefusal(code: e.code) { return refusal.message }
        switch e.code {
        case "device_disabled": return "This phone is paused on the server."
        case "rate_limited": return "Too many changes in a short time. Try again in \(e.retryAfterS ?? 60) s."
        default: return "The server refused the change (\(e.code))."
        }
    }

    /// Takes the server's list. A read that started before a change was saved can arrive
    /// after it: an older version than the one a change left doesn't replace it.
    private func accept(_ r: FavouritesResponse, fromChange: Bool) {
        if !fromChange, saving, let v = version, r.version < v { return }
        server = r.numbers
        version = r.version
        loaded = true
        offline = false
        store.save(r)
        recompute()
    }

    private func recompute() {
        var list = server
        for change in queue {
            if case .success(let next) = FavouritesRules.apply(change, to: list) { list = next }
        }
        if list != numbers { numbers = list }
    }

    // MARK: Account

    /// Reads the saved list again (at launch, and after the first unlock since a restart).
    public func reloadLocal() {
        guard version == nil, let saved = store.load() else { return }
        server = saved.numbers
        version = saved.version
        recompute()
    }

    /// Sign-out: forgets the list here and erases the saved one (the server keeps it).
    public func clear() {
        for t in tasks.values { t.cancel() }
        tasks = [:]
        worker?.cancel()
        worker = nil
        reloadTask?.cancel()
        reloadTask = nil
        store.clear()
        server = []
        queue = []
        numbers = []
        version = nil
        loaded = false
        offline = false
        saving = false
        error = nil
    }

    /// The person saw the error.
    public func dismissError() {
        error = nil
    }

    // MARK: Plumbing

    private func spawn(_ work: @escaping @MainActor () async -> Void) {
        let id = UUID()
        tasks[id] = Task { @MainActor [weak self] in
            await work()
            self?.tasks[id] = nil
        }
    }

    /// Waits for every request this model started (tests).
    public func settle() async {
        for _ in 0..<50 {
            for _ in 0..<10 { await Task.yield() }
            var pending = Array(tasks.values)
            if let reloadTask { pending.append(reloadTask) }
            if let worker { pending.append(worker) }
            if pending.isEmpty { return }
            for t in pending { await t.value }
        }
    }
}
