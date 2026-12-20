import Foundation

// Deleting calls and texts (contract 4.6 and 4.7). Call history and the SMS inbox live on the
// Link server, shared by every phone, so a delete goes to the server and the server tells
// every phone (`deleted` on the event stream). Until the server has confirmed it, and on a
// server from before deleting, this phone keeps what was deleted hidden itself, so it never
// comes back on the next load.
//
// A deleted conversation goes to the server as the ids of the messages it showed, never as
// its number: a delete by number that is sent again later (after being offline, at the next
// load) would also take texts that arrived after the person tapped Delete.

/// A conversation deleted on this phone by an earlier version of Link, which deleted by
/// number: its messages up to `upTo` (the newest that phone had when it was deleted) stay
/// hidden; a text that arrives later shows as new. Only read from files those versions wrote,
/// and kept on this phone only: never sent to the server (see `DeletedItems`).
public struct DeletedConversation: Codable, Sendable, Equatable, Hashable {
    enum CodingKeys: String, CodingKey {
        case peer
        case upTo = "up_to"
    }

    public var peer: String
    public var upTo: Date

    public init(peer: String, upTo: Date) {
        self.peer = peer
        self.upTo = upTo
    }
}

/// What this phone deleted and still hides. Kept in app-private storage (`DeletedStore`),
/// erased at sign-out.
public struct DeletedItems: Codable, Sendable, Equatable {
    /// The keys in the file (and in the first versions, which `LinkJSON` wrote in snake_case).
    enum CodingKeys: String, CodingKey {
        case pendingCalls = "pending_calls"
        case pendingMessages = "pending_messages"
        case pendingConversations = "pending_conversations"
        case hiddenCalls = "hidden_calls"
        case hiddenMessages = "hidden_messages"
        case hiddenConversations = "hidden_conversations"
    }

    /// At most this many calls and conversations are kept; the oldest go first.
    public static let cap = 1000
    /// At most this many message ids of each list: the server keeps up to 1000 messages, so
    /// a whole inbox deleted while offline still fits beside those already confirmed.
    public static let messageCap = 2000

    /// Deletes the server hasn't confirmed yet (not reached, a server error): sent again
    /// at the next load (Link coming to the foreground, a pull to refresh, the event
    /// stream reconnecting). A deleted conversation is here as its message ids.
    public var pendingCalls: [String] = []
    public var pendingMessages: [String] = []
    /// Conversations an earlier version of Link deleted by number and the server hadn't
    /// confirmed. `DeleteBook` never sends them (a late delete by number could take texts
    /// that came after it): it moves them to `hiddenConversations` as it reads the file,
    /// so they stay hidden on this phone only. Kept in the format so those files still read.
    public var pendingConversations: [DeletedConversation] = []
    /// Hidden on this phone: deletes the server confirmed (so a load that was already on
    /// its way can't bring them back), and those a server from before deleting couldn't
    /// do. Forgotten once a load that read the whole inbox no longer lists them.
    public var hiddenCalls: [String] = []
    public var hiddenMessages: [String] = []
    public var hiddenConversations: [DeletedConversation] = []

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        pendingCalls = try c.decodeIfPresent([String].self, forKey: .pendingCalls) ?? []
        pendingMessages = try c.decodeIfPresent([String].self, forKey: .pendingMessages) ?? []
        pendingConversations = try c.decodeIfPresent([DeletedConversation].self, forKey: .pendingConversations) ?? []
        hiddenCalls = try c.decodeIfPresent([String].self, forKey: .hiddenCalls) ?? []
        hiddenMessages = try c.decodeIfPresent([String].self, forKey: .hiddenMessages) ?? []
        hiddenConversations = try c.decodeIfPresent([DeletedConversation].self, forKey: .hiddenConversations) ?? []
    }

    public var isEmpty: Bool { self == DeletedItems() }
}

/// The deleted items in app-private storage (a file in the app, memory in tests).
public protocol DeletedStore: Sendable {
    func load() -> DeletedItems?
    func save(_ items: DeletedItems)
    func clear()
}

public final class MemoryDeletedStore: DeletedStore, @unchecked Sendable {
    private let lock = NSLock()
    private var value: DeletedItems?

    public init(_ value: DeletedItems? = nil) { self.value = value }

    public func load() -> DeletedItems? {
        lock.lock(); defer { lock.unlock() }
        return value
    }

    public func save(_ items: DeletedItems) {
        lock.lock(); defer { lock.unlock() }
        value = items
    }

    public func clear() {
        lock.lock(); defer { lock.unlock() }
        value = nil
    }
}

/// How a delete request ended.
enum DeleteOutcome: Equatable {
    /// The server can't delete (`404`/`405`: from before deleting), or refused the request
    /// itself: hidden on this phone only.
    case hideHere(String)
    /// Signed out on the server.
    case unauthorized
    /// Not reached, a server error, too many requests, a paused phone: sent again later.
    case later(String)

    static func of(_ error: Error) -> DeleteOutcome {
        guard let e = error as? APIError else {
            if error is CancellationError { return .later("cancelled") }
            return .later(error.isPinMismatch ? "pin mismatch" : "not reached")
        }
        switch e.httpStatus {
        case 401: return .unauthorized
        case 404, 405: return .hideHere("server can't delete (\(e.code))")
        case 403, 408, 429, 500...: return .later(e.code)
        default: return .hideHere("refused (\(e.code))")
        }
    }
}

/// The deleted items, shared by Recents (`LinkModel`) and Messages (`SMSModel`): what to
/// hide, what to send again, and what to forget once the server no longer lists it.
///
/// The lists keep their order and their file format; beside them in memory are sets of the
/// ids and, per peer, the newest cut of a deleted conversation, so `hides` is a lookup
/// rather than a walk through up to a thousand ids per message.
@MainActor
public final class DeleteBook {
    public private(set) var items: DeletedItems {
        didSet { index() }
    }
    private let store: DeletedStore
    /// Pending and hidden call ids.
    private var callIds: Set<String> = []
    /// Pending and hidden message ids.
    private var messageIds: Set<String> = []
    /// Per peer, the newest `upTo` of the conversations an earlier version deleted by
    /// number: a message created up to it is hidden.
    private var cutByPeer: [String: Date] = [:]

    public init(store: DeletedStore = MemoryDeletedStore()) {
        self.store = store
        items = DeletedItems()
        adopt(store.load())
        index()
    }

    /// Reads the file again (after the first unlock since a restart).
    public func reload() {
        adopt(store.load())
    }

    /// Takes what the file holds. Conversations an earlier version left waiting to be deleted
    /// by number become hidden on this phone only, and the file is written without them.
    private func adopt(_ stored: DeletedItems?) {
        guard var stored else { return }
        guard !stored.pendingConversations.isEmpty else {
            items = stored
            return
        }
        Self.add(stored.pendingConversations, to: &stored.hiddenConversations, cap: DeletedItems.cap)
        stored.pendingConversations = []
        items = stored
        store.save(stored)
    }

    /// Sign-out.
    public func clear() {
        items = DeletedItems()
        store.clear()
    }

    private func index() {
        callIds = Set(items.pendingCalls)
        callIds.formUnion(items.hiddenCalls)
        messageIds = Set(items.pendingMessages)
        messageIds.formUnion(items.hiddenMessages)
        var cuts: [String: Date] = [:]
        for c in items.pendingConversations { cuts[c.peer] = max(cuts[c.peer] ?? c.upTo, c.upTo) }
        for c in items.hiddenConversations { cuts[c.peer] = max(cuts[c.peer] ?? c.upTo, c.upTo) }
        cutByPeer = cuts
    }

    // MARK: Calls

    public func hides(call id: String) -> Bool {
        callIds.contains(id)
    }

    func deleteCalls(_ ids: [String]) {
        change { Self.add(ids, to: &$0.pendingCalls) }
    }

    /// The server deleted them, or can't: hidden here until it no longer lists them.
    func settleCalls(_ ids: [String]) {
        change { d in
            d.pendingCalls.removeAll(where: Set(ids).contains)
            Self.add(ids, to: &d.hiddenCalls)
        }
    }

    /// A history load: what the server no longer lists needs hiding no more.
    func pruneCalls(listed: Set<String>) {
        change { d in
            d.pendingCalls.removeAll { !listed.contains($0) }
            d.hiddenCalls.removeAll { !listed.contains($0) }
        }
    }

    // MARK: Texts

    public func hides(_ m: SMSMessage, createdAt: Date) -> Bool {
        if messageIds.contains(m.messageId) { return true }
        guard let cut = cutByPeer[m.peer] else { return false }
        return createdAt <= cut
    }

    func deleteMessages(_ ids: [String]) {
        change { Self.add(ids, to: &$0.pendingMessages, cap: DeletedItems.messageCap) }
    }

    func settleMessages(_ ids: [String]) {
        change { d in
            d.pendingMessages.removeAll(where: Set(ids).contains)
            Self.add(ids, to: &d.hiddenMessages, cap: DeletedItems.messageCap)
        }
    }

    /// A load that read the whole inbox: what was deleted before it asked the server
    /// (`before`) and the server no longer lists needs hiding, or sending, no more; so do
    /// conversations with nothing left up to their cut. Deletes made while it was on its way
    /// stay until the next such load: its list may be from before them.
    func pruneMessages(listed: [SMSEntry], before: DeletedItems) {
        var ids = Set<String>()
        ids.reserveCapacity(listed.count)
        // A conversation still has a message up to its cut when its oldest listed one is.
        var oldestByPeer: [String: Date] = [:]
        for e in listed {
            ids.insert(e.id)
            if let cur = oldestByPeer[e.message.peer], cur <= e.createdAt { continue }
            oldestByPeer[e.message.peer] = e.createdAt
        }
        func stillListed(_ c: DeletedConversation) -> Bool {
            guard let oldest = oldestByPeer[c.peer] else { return false }
            return oldest <= c.upTo
        }
        var gone = Set(before.pendingMessages)
        gone.formUnion(before.hiddenMessages)
        gone.subtract(ids)
        let goneConversations = Set(before.hiddenConversations.filter { !stillListed($0) })
        guard !gone.isEmpty || !goneConversations.isEmpty else { return }
        change { d in
            d.pendingMessages.removeAll(where: gone.contains)
            d.hiddenMessages.removeAll(where: gone.contains)
            d.hiddenConversations.removeAll(where: goneConversations.contains)
        }
    }

    // MARK: Plumbing

    private func change(_ edit: (inout DeletedItems) -> Void) {
        var next = items
        edit(&next)
        guard next != items else { return }
        items = next
        if next.isEmpty { store.clear() } else { store.save(next) }
    }

    /// Appends the values the list doesn't have yet (each once), then keeps the newest `cap`.
    private static func add<T: Hashable>(_ values: [T], to list: inout [T], cap: Int = DeletedItems.cap) {
        var have = Set(list)
        for v in values where have.insert(v).inserted { list.append(v) }
        if list.count > cap { list.removeFirst(list.count - cap) }
    }
}

extension Array {
    /// Consecutive slices of at most `size` elements.
    func chunked(_ size: Int) -> [[Element]] {
        stride(from: 0, to: count, by: size).map { Array(self[$0..<Swift.min($0 + size, count)]) }
    }
}
