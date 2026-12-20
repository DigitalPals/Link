import Foundation
import Observation

/// What a tap on Send did.
public enum SMSSendStart: Sendable, Equatable {
    /// Sending: show this conversation (E.164).
    case started(peer: String)
    /// The recipient can't be texted: the line under "To".
    case recipient(String)
    /// The body can't be sent: the line under the composer.
    case body(String)
    /// SMS isn't set up or can't work through the Pixel (the composer is off).
    case unavailable(String)
}

/// The shared SMS inbox on this phone (docs/sms.md section 5): the messages the server
/// has, sends this phone started, Check now / Try again, and per-phone unread markers.
/// Message bodies stay in memory and on screen: never in a log line.
@MainActor
@Observable
public final class SMSModel {
    /// The first load of a session, and a resync (the event stream connecting, pull to
    /// refresh), read up to 1000 messages in pages of 200; other loads read the newest 100
    /// and merge them by `message_id`. Each load also drops what the server no longer lists
    /// in the part of the inbox it read (deleted while this phone missed the event).
    public static let firstLoadMax = 1000
    public static let firstLoadPage = 200
    public static let laterLoad = 100

    public private(set) var entries: [String: SMSEntry] = [:]
    /// Changes whenever `entries` does: what the cached lists below are worked out from.
    public private(set) var revision: UInt64 = 0
    /// The server's `status`; nil until the first answer.
    public private(set) var status: SMSAvailability?
    public private(set) var limits = SMSLimits()
    public private(set) var loaded = false
    public private(set) var refreshing = false
    /// The last load couldn't reach the Link server.
    public private(set) var offline = false
    public private(set) var pending: [SMSPending] = []
    public private(set) var notes: [String: SMSNote] = [:]
    public private(set) var readUpTo: [String: Date] = [:]
    public private(set) var baseline: Date?

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var selfDeviceId: @MainActor () -> String? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let local: LocalState
    @ObservationIgnored private let now: @MainActor () -> Date
    @ObservationIgnored private let newKey: @MainActor () -> String
    @ObservationIgnored private let log: LinkLogger
    /// What this phone deleted (shared with Recents): hidden, and sent again until the
    /// server has it.
    @ObservationIgnored let deletions: DeleteBook
    /// The deletes on their way (`sendDeletes`), one run at a time.
    @ObservationIgnored private var deleting: Task<Void, Never>?
    @ObservationIgnored private var deleteAgain = false
    /// Messages a send of this phone already stands for.
    @ObservationIgnored private var claimed: Set<String> = []
    /// Each message id, numbered when this phone first saw it.
    @ObservationIgnored private var firstSeen: [String: Int] = [:]
    @ObservationIgnored private var seenCounter = 0
    @ObservationIgnored private var fullyLoaded = false
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var reloadTask: Task<Void, Never>?
    /// Resyncs asked for, and the last of them a load that read the whole inbox covers (it
    /// asked the server after it). Asked while a load is on its way, another one follows.
    @ObservationIgnored private var resyncWanted = 0
    @ObservationIgnored private var resyncDone = 0
    /// Each message, numbered whenever it was added or changed here: a load leaves what
    /// changed after it asked the server (an event, a send's answer), its list can't know it.
    @ObservationIgnored private var touchCounter = 0
    @ObservationIgnored private var touched: [String: Int] = [:]
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    /// What the screens read, worked out once per change of the messages.
    @ObservationIgnored private var cache = Cache()

    private struct Cache {
        var revision: UInt64 = .max
        var values: [SMSEntry] = []
        var messages: [SMSMessage] = []
        /// Peer → indexes into `values`.
        var byPeer: [String: [Int]] = [:]
        var summary: (pending: [SMSPending], readUpTo: [String: Date], baseline: Date?, value: SMSRules.Summary)?
        /// `conversations` for `summary`, a calendar day and a contacts index.
        var rows: (day: CalendarKey, names: UInt64, value: [SMSConversationRow])?
        var unread: (readUpTo: [String: Date], baseline: Date?, value: Int)?
    }

    public init(
        local: LocalState,
        now: @escaping @MainActor () -> Date,
        newKey: @escaping @MainActor () -> String = { UUID().uuidString.lowercased() },
        deletions: DeleteBook? = nil,
        log: @escaping LinkLogger = { _ in }
    ) {
        self.local = local
        self.now = now
        self.newKey = newKey
        self.deletions = deletions ?? DeleteBook()
        self.log = log
        reloadLocal()
    }

    // MARK: What the screens show

    public var messages: [SMSMessage] { cached().messages }

    public var unreadCount: Int {
        let c = cached()
        let readUpTo = readUpTo, baseline = baseline
        if let u = c.unread, u.baseline == baseline, u.readUpTo == readUpTo { return u.value }
        let value = SMSRules.unreadCount(c.values, readUpTo: readUpTo, baseline: baseline)
        cache.unread = (readUpTo, baseline, value)
        return value
    }

    /// The entries as an array and by peer, for this revision (read through `revision`, so a
    /// screen that reads them is told when they change).
    private func cached() -> Cache {
        if cache.revision != revision {
            let values = Array(entries.values)
            var byPeer: [String: [Int]] = [:]
            for (i, e) in values.enumerated() { byPeer[e.message.peer, default: []].append(i) }
            cache = Cache(revision: revision, values: values, messages: values.map(\.message), byPeer: byPeer)
        }
        return cache
    }

    /// The entries of one conversation.
    private func peerEntries(_ peer: String) -> [SMSEntry] {
        let c = cached()
        return c.byPeer[peer]?.map { c.values[$0] } ?? []
    }

    public var banner: String? { SMSRules.banner(status, offline: offline) }

    public var composerOn: Bool { SMSRules.composerOn(status) }

    public func conversations(calendar: SMSCalendar, names: ContactNames = .none) -> [SMSConversationRow] {
        let c = cached()
        let pending = pending, readUpTo = readUpTo, baseline = baseline
        let summary: SMSRules.Summary
        if let s = c.summary, s.baseline == baseline, s.pending == pending, s.readUpTo == readUpTo {
            summary = s.value
            if let r = c.rows, r.day == calendar.key, r.names == names.revision { return r.value }
        } else {
            summary = SMSRules.summarize(c.values, pending: pending, readUpTo: readUpTo, baseline: baseline)
            cache.summary = (pending, readUpTo, baseline, summary)
        }
        let rows = SMSRules.rows(summary, entries: c.values, pending: pending, calendar: calendar, names: names)
        cache.rows = (calendar.key, names.revision, rows)
        return rows
    }

    /// The conversation on screen (set by the screens), so an alert push about it isn't shown
    /// as a banner over it.
    @ObservationIgnored public var openPeer: String?

    /// The peer of a message this phone has loaded.
    public func peer(ofMessage id: String) -> String? { entries[id]?.message.peer }

    public func thread(peer: String, calendar: SMSCalendar) -> [SMSThreadItem] {
        SMSRules.thread(peer: peer, entries: peerEntries(peer), pending: pending, notes: notes, selfDeviceId: selfDeviceId(), calendar: calendar)
    }

    public func composer(_ draft: String) -> SMSBodyCheck { SMSRules.check(draft, limits: limits) }

    // MARK: Loading

    /// Loads (or merges) the list; one load at a time, a second caller waits for it.
    /// `resync`: read the whole inbox again, so what was deleted while this phone missed the
    /// event goes too (the event stream connected, pull to refresh). Asked while a load is
    /// on its way that already asked the server, another load follows it.
    public func reload(resync: Bool = false) async {
        if resync { resyncWanted += 1 }
        await (reloadTask ?? startReload()).value
    }

    public func reloadSoon(resync: Bool = false) {
        if resync { resyncWanted += 1 }
        if reloadTask == nil { _ = startReload() }
    }

    /// The loads: again while a resync is wanted that the last one doesn't cover; a load
    /// that didn't read the list (offline, signed out) leaves it to the next one.
    private func startReload() -> Task<Void, Never> {
        let gen = generation
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            while await self.load(), gen == self.generation, self.resyncWanted > self.resyncDone {}
            if gen == self.generation { self.reloadTask = nil }
        }
        reloadTask = task
        return task
    }

    /// Pull to refresh: the server takes in what the Pixel reported now, then the list loads.
    public func refresh() async {
        let gen = generation
        if let api = api() {
            do {
                _ = try await api.syncSMS()
            } catch let e as APIError where e.httpStatus == 401 {
                guard gen == generation else { return }
                onUnauthorized()
                return
            } catch {
                // The list still loads; its status says what's wrong.
            }
        }
        guard gen == generation else { return }
        await reload(resync: true)
    }

    /// One load; true when the list was read.
    private func load() async -> Bool {
        guard let api = api() else { return false }
        let gen = generation
        // Deletes that didn't reach the server yet go first: the list then comes without them.
        await sendDeletes()
        guard gen == generation else { return false }
        refreshing = true
        defer { if gen == generation { refreshing = false } }
        // What this load can answer for, as it asks the server.
        let full = !fullyLoaded || resyncWanted > resyncDone
        let covers = resyncWanted
        let mark = touchCounter
        let deletedBefore = deletions.items
        do {
            var fetched: [SMSMessage] = []
            var page: SMSMessagesResponse
            // The list reached the oldest message the server has.
            var complete = false
            if !full {
                page = try await api.smsMessages(limit: Self.laterLoad)
                guard gen == generation else { return false }
                fetched = page.messages
                complete = page.messages.isEmpty || (page.nextBefore ?? "").isEmpty
            } else {
                var before: String?
                var seenCursors: Set<String> = []
                repeat {
                    page = try await api.smsMessages(limit: Self.firstLoadPage, before: before)
                    guard gen == generation else { return false }
                    if page.messages.isEmpty {
                        complete = true
                        break
                    }
                    fetched += page.messages
                    guard let next = page.nextBefore, !next.isEmpty else {
                        complete = true
                        break
                    }
                    // A cursor seen before: stop rather than go round.
                    guard seenCursors.insert(next).inserted else { break }
                    before = next
                } while fetched.count < Self.firstLoadMax
            }
            guard gen == generation else { return false }
            status = page.statusValue
            limits = page.limits
            // Each message read once; the list changes once for the whole load.
            let fetchedEntries = fetched.map(SMSEntry.init)
            // Only a list that reached the end can tell what the server no longer has at all.
            if complete { deletions.pruneMessages(listed: fetchedEntries, before: deletedBefore) }
            var next = entries
            var changed = false
            for e in fetchedEntries where accept(e, over: next[e.id]) {
                next[e.id] = e
                changed = true
            }
            // Deleted on the server while this phone missed the event: what the list leaves
            // out in the part of the inbox it read, unless it changed here after it was asked.
            let gone = Self.unlisted(next, fetched: fetchedEntries, complete: complete) { (self.touched[$0] ?? 0) <= mark }
            for id in gone {
                next[id] = nil
                notes[id] = nil
                touched[id] = nil
            }
            if changed || !gone.isEmpty {
                entries = next
                revision &+= 1
            }
            if full { resyncDone = max(resyncDone, covers) }
            fullyLoaded = true
            if baseline == nil {
                let newest = fetchedEntries.lazy.map(\.createdAt).max() ?? .distantPast
                baseline = newest
                local.smsBaseline = newest
            }
            loaded = true
            offline = false
            rematch()
            log("sms list loaded messages=\(fetched.count) gone=\(gone.count) status=\(page.status)")
            return true
        } catch let e as APIError {
            guard gen == generation else { return false }
            loaded = true
            offline = false
            if e.httpStatus == 401 { onUnauthorized() }
            return false
        } catch is CancellationError {
            return false
        } catch {
            guard gen == generation else { return false }
            loaded = true
            offline = true
            return false
        }
    }

    /// The ids in `entries` that a list (`fetched`, in the server's order: newest
    /// `created_at` first, then `message_id` descending) leaves out within the part of the
    /// inbox it covers: all of it when `complete`, else down to its oldest message.
    /// `removable` says which may go.
    static func unlisted(
        _ entries: [String: SMSEntry], fetched: [SMSEntry], complete: Bool, removable: (String) -> Bool
    ) -> [String] {
        // Where an incomplete list ends; nothing read, it covers nothing.
        var floor: SMSEntry?
        if !complete {
            guard var oldest = fetched.first else { return [] }
            for e in fetched.dropFirst() where Self.inboxOrder(oldest, e) { oldest = e }
            floor = oldest
        }
        var listed = Set<String>()
        listed.reserveCapacity(fetched.count)
        for e in fetched { listed.insert(e.id) }
        var gone: [String] = []
        for (id, e) in entries where !listed.contains(id) {
            if let floor, Self.inboxOrder(floor, e) { continue }
            if removable(id) { gone.append(id) }
        }
        return gone
    }

    /// Whether `a` comes before `b` in the server's list (newer, or as new with a greater id).
    static func inboxOrder(_ a: SMSEntry, _ b: SMSEntry) -> Bool {
        if a.createdAt != b.createdAt { return a.createdAt > b.createdAt }
        return a.id > b.id
    }

    /// One message, for an alert push about it: its peer, or nil when the server doesn't
    /// answer within `timeout` (or can't). The request goes on after that; a message that
    /// arrives is kept, as a load would.
    public func fetch(_ id: String, timeout: TimeInterval) async -> String? {
        guard let api = api() else { return nil }
        let gen = generation
        let request = Task { @MainActor [weak self] () -> String? in
            guard let m = try? await api.smsMessage(id), !Task.isCancelled, let self, gen == self.generation else { return nil }
            self.upsert(m)
            self.rematch()
            return m.peer
        }
        // Kept with the other requests: sign-out (`clear`) cancels it.
        spawn { await withTaskCancellationHandler { _ = await request.value } onCancel: { request.cancel() } }
        return await withCheckedContinuation { (c: CheckedContinuation<String?, Never>) in
            let answer = FirstAnswer(c)
            let timer = Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(max(0, timeout) * 1_000_000_000))
                answer.give(nil)
            }
            Task { @MainActor in
                answer.give(await request.value)
                timer.cancel()
            }
        }
    }

    /// The event stream's `sms` event: a message arrived, was sent, or changed status.
    public func apply(_ message: SMSMessage) {
        upsert(message)
        rematch()
    }

    // MARK: Sending

    /// Checks the recipient and the body, then sends with a new `Idempotency-Key`.
    @discardableResult
    public func send(to raw: String, body: String) -> SMSSendStart {
        let e164: String
        switch SMSRules.recipient(raw) {
        case .allowed(let n): e164 = n
        case .refused(let refusal): return .recipient(SMSRules.recipientMessage(refusal))
        }
        if !composerOn, let text = SMSRules.banner(status, offline: false) { return .unavailable(text) }
        let check = SMSRules.check(body, limits: limits)
        guard check.ok else { return .body(check.error ?? "") }
        let p = SMSPending(key: newKey(), to: e164, body: check.body, startedAt: now(), seenMark: seenCounter)
        pending.append(p)
        log("sms send started key=\(p.key) chars=\(check.count)")
        spawn { await self.post(p.key) }
        return .started(peer: e164)
    }

    /// A bubble's button. `id` is a message id or a pending send's `pending:<key>`.
    public func perform(_ action: SMSAction, on id: String) {
        if id.hasPrefix(SMSRules.pendingPrefix) {
            let key = String(id.dropFirst(SMSRules.pendingPrefix.count))
            guard let p = pending.first(where: { $0.key == key }), !p.busy, p.state != .sending else { return }
            switch (action, p.state) {
            case (.checkNow, .unsure) where !p.lookupClosed:
                update(key) { $0.busy = true }
                spawn { await self.post(key, checking: true) }
            case (.tryAgain, .notSent):
                update(key) { $0.state = .sending }
                spawn { await self.post(key) }
            case (.delete, .unsure) where p.lookupClosed, (.delete, .notSent):
                pending.removeAll { $0.key == key }
            default:
                break
            }
            return
        }
        if action == .delete {
            deleteMessages([id])
            return
        }
        guard let e = entries[id], notes[id]?.busy != true, api() != nil else { return }
        switch (action, e.message.statusValue) {
        case (.checkNow, .uncertain):
            notes[id] = SMSNote(busy: true)
            spawn { await self.reconcile(id) }
        case (.tryAgain, .failed):
            notes[id] = SMSNote(busy: true)
            spawn { await self.retry(id) }
        default:
            break
        }
    }

    /// Only a deliberate send or a retry after a refusal can submit text.
    private func post(_ key: String, checking: Bool = false) async {
        guard let p = pending.first(where: { $0.key == key }) else { return }
        let gen = generation
        guard let api = api() else {
            update(key) { $0.state = .unsure; $0.busy = false }
            return
        }
        do {
            let m: SMSMessage
            if checking {
                m = try await api.checkSMS(key)
            } else {
                m = try await api.sendSMS(SendSMSRequest(to: p.to, body: p.body), idempotencyKey: key)
            }
            guard gen == generation else { return }
            claimed.insert(m.messageId)
            pending.removeAll { $0.key == key }
            upsert(m)
            rematch()
            log("sms send answered key=\(key) message=\(m.messageId) status=\(m.status)")
        } catch let e as APIError {
            guard gen == generation else { return }
            if e.httpStatus == 401 {
                pending.removeAll { $0.key == key }
                onUnauthorized()
                return
            }
            if checking || e.code == "sms_send_unknown" {
                update(key) {
                    $0.state = .unsure
                    $0.busy = false
                    $0.checkFailed = true
                    $0.lookupClosed = e.httpStatus == 409 && e.code == "sms_send_unknown"
                }
            } else if Self.definite(e) {
                let reason = SMSRules.reason(e, body: p.body, maxChars: limits.maxChars)
                update(key) { $0.state = .notSent(reason); $0.busy = false }
                log("sms send refused key=\(key) code=\(e.code)")
                if e.code == "sms_already_sent" { reloadSoon() }
            } else {
                update(key) { $0.state = .unsure; $0.busy = false }
                log("sms send unsure key=\(key) http=\(e.httpStatus)")
            }
        } catch is CancellationError {
            return
        } catch {
            guard gen == generation else { return }
            update(key) { $0.state = .unsure; $0.busy = false; $0.checkFailed = checking }
            log("sms send unsure key=\(key) (no answer)")
        }
    }

    /// Refused before anything was sent: every 4xx, and a 503 that says the Pixel couldn't
    /// be used. Any other 5xx might have come after the send: not sure.
    static func definite(_ e: APIError) -> Bool {
        if e.httpStatus >= 500 { return e.httpStatus == 503 && (e.code == "sms_unavailable" || e.code == "sms_unsupported") }
        return e.httpStatus >= 400
    }

    /// Check now on an uncertain message: the server checks what the Pixel reported for it.
    private func reconcile(_ id: String) async {
        let gen = generation
        guard let api = api() else {
            notes[id] = nil
            return
        }
        do {
            let m = try await api.reconcileSMS(id)
            guard gen == generation else { return }
            upsert(m)
            notes[id] = m.statusValue == .uncertain ? SMSNote(text: SMSRules.stillNotConfirmed) : nil
            log("sms reconciled message=\(id) status=\(m.status)")
        } catch let e as APIError {
            guard gen == generation else { return }
            notes[id] = nil
            if e.httpStatus == 401 { onUnauthorized(); return }
            if e.httpStatus == 404 { reloadSoon(); return }
            notes[id] = SMSNote(text: SMSRules.reason(e, onSend: false))
        } catch is CancellationError {
            if gen == generation { notes[id] = nil }
        } catch {
            guard gen == generation else { return }
            notes[id] = SMSNote(text: SMSRules.serverUnreachable)
        }
    }

    /// Try again on a failed message.
    private func retry(_ id: String) async {
        let gen = generation
        guard let api = api() else {
            notes[id] = nil
            return
        }
        do {
            let m = try await api.retrySMS(id)
            guard gen == generation else { return }
            notes[id] = nil
            upsert(m)
            log("sms retried message=\(id) status=\(m.status)")
        } catch let e as APIError {
            guard gen == generation else { return }
            notes[id] = nil
            if e.httpStatus == 401 { onUnauthorized(); return }
            switch e.code {
            case "sms_already_sent", "sms_invalid_state": await refetch(id)
            case "not_found": reloadSoon()
            default: notes[id] = SMSNote(text: SMSRules.reason(e, onSend: false))
            }
        } catch is CancellationError {
            if gen == generation { notes[id] = nil }
        } catch {
            guard gen == generation else { return }
            notes[id] = SMSNote(text: SMSRules.serverUnreachable)
        }
    }

    private func refetch(_ id: String) async {
        let gen = generation
        guard let api = api(), let m = try? await api.smsMessage(id), gen == generation else { return }
        upsert(m)
    }

    // MARK: Deleting

    /// A bubble's Delete: the messages go at once, here and (through the server) on every
    /// phone. Not sent yet, they stay hidden and are sent again at the next load.
    public func deleteMessages(_ ids: [String]) {
        let known = ids.filter { entries[$0] != nil }
        guard !known.isEmpty else { return }
        for id in known {
            entries[id] = nil
            notes[id] = nil
            touched[id] = nil
        }
        revision &+= 1
        deletions.deleteMessages(known)
        log("sms delete messages=\(known.count)")
        spawn { await self.sendDeletes() }
    }

    /// A conversation's Delete (after "Delete conversation?"): the messages with `peer` it
    /// shows, by id (in requests of up to 500), so a text that arrives after the tap, or
    /// while the delete waits to be sent again, stays. Refused sends and sends that got no
    /// answer go too; a send still on its way stays.
    public func deleteConversation(peer: String) {
        let gone = peerEntries(peer).sorted(by: Self.inboxOrder)
        let unsent = pending.filter { $0.to == peer && $0.state != .sending }
        guard !gone.isEmpty || !unsent.isEmpty else { return }
        pending.removeAll { $0.to == peer && $0.state != .sending }
        for e in gone {
            entries[e.id] = nil
            notes[e.id] = nil
            touched[e.id] = nil
        }
        if !gone.isEmpty { revision &+= 1 }
        log("sms delete conversation messages=\(gone.count) unsent=\(unsent.count)")
        // Only unsent texts: nothing on the server to delete.
        guard !gone.isEmpty else { return }
        deletions.deleteMessages(gone.map(\.id))
        spawn { await self.sendDeletes() }
    }

    /// The event stream's `deleted` event for texts: gone on the server, gone here.
    public func removed(_ ids: [String]) {
        let known = ids.filter { entries[$0] != nil }
        for id in known {
            entries[id] = nil
            notes[id] = nil
            touched[id] = nil
        }
        if !known.isEmpty { revision &+= 1 }
        // A load that was already on its way can't bring them back.
        deletions.settleMessages(ids)
        if !known.isEmpty { log("sms deleted elsewhere messages=\(known.count)") }
    }

    /// Sends the deletes the server hasn't confirmed, one run at a time: asked while one
    /// runs, it runs again after it with what's waiting then.
    func sendDeletes() async {
        deleteAgain = true
        if let deleting {
            await deleting.value
            return
        }
        let task = Task { @MainActor [weak self] in
            while let self, self.deleteAgain {
                self.deleteAgain = false
                guard await self.sendDeletesOnce() else { break }
            }
            self?.deleting = nil
        }
        deleting = task
        await task.value
    }

    /// One pass over what's waiting; false when the server can't be reached or the phone
    /// was signed out (the rest waits for the next load).
    private func sendDeletesOnce() async -> Bool {
        // Only ids: a conversation an earlier version deleted by number stays hidden on this
        // phone (`DeleteBook`), it never goes to the server as a number.
        let ids = deletions.items.pendingMessages
        guard !ids.isEmpty else { return true }
        guard let api = api() else { return false }
        let gen = generation
        for chunk in ids.chunked(SMSDeleteRequest.maxIds) {
            let done = await sendDelete(api, SMSDeleteRequest(messageIds: chunk), what: "messages=\(chunk.count)", gen: gen)
            guard let done else { return false }
            if done { deletions.settleMessages(chunk) }
        }
        return true
    }

    /// True when the delete is settled (done, or hidden on this phone only); nil to stop.
    private func sendDelete(_ api: LinkAPI, _ request: SMSDeleteRequest, what: String, gen: Int) async -> Bool? {
        do {
            try await api.deleteSMS(request)
            guard gen == generation else { return nil }
            log("sms delete sent \(what)")
            return true
        } catch {
            guard gen == generation else { return nil }
            switch DeleteOutcome.of(error) {
            case .hideHere(let why):
                log("sms delete \(what) kept on this phone only: \(why)")
                return true
            case .unauthorized:
                onUnauthorized()
                return nil
            case .later(let why):
                log("sms delete \(what) not sent yet: \(why)")
                return nil
            }
        }
    }

    // MARK: Unread

    /// The conversation is on screen: its received messages so far are read on this phone.
    public func markRead(peer: String) {
        let newest = peerEntries(peer)
            .lazy
            .filter { $0.message.directionValue == .inbound }
            .map(\.createdAt)
            .max()
        guard let newest, newest > (readUpTo[peer] ?? .distantPast) else { return }
        readUpTo[peer] = newest
        local.smsReadUpTo = readUpTo
    }

    // MARK: Account

    /// Reads the unread markers again (after the first unlock since a restart).
    public func reloadLocal() {
        readUpTo = local.smsReadUpTo
        baseline = local.smsBaseline
    }

    /// Sign-out: forgets every message, send and marker (the local state is cleared by the caller).
    public func clear() {
        generation += 1
        openPeer = nil
        for t in tasks.values { t.cancel() }
        tasks = [:]
        reloadTask?.cancel()
        reloadTask = nil
        deleting?.cancel()
        deleting = nil
        deleteAgain = false
        entries = [:]
        cache = Cache()
        revision &+= 1
        pending = []
        notes = [:]
        readUpTo = [:]
        baseline = nil
        status = nil
        limits = SMSLimits()
        loaded = false
        refreshing = false
        offline = false
        claimed = []
        firstSeen = [:]
        fullyLoaded = false
        resyncWanted = 0
        resyncDone = 0
        touched = [:]
    }

    // MARK: Plumbing

    /// Adds or updates a message; an older view of it (by `updated_at`) doesn't replace a newer one.
    private func upsert(_ m: SMSMessage) {
        let entry = SMSEntry(m)
        guard accept(entry, over: entries[m.messageId]) else { return }
        entries[m.messageId] = entry
        revision &+= 1
    }

    /// Whether `entry` goes in over `cur` (the message as this phone has it, if it does); a
    /// new message is numbered, and a changed status drops a finished note.
    private func accept(_ entry: SMSEntry, over cur: SMSEntry?) -> Bool {
        let m = entry.message
        // Deleted on this phone: a late answer or event doesn't bring it back.
        if deletions.hides(m, createdAt: entry.createdAt) { return false }
        if let cur {
            if cur.message == m { return false }
            if cur.message.updatedAt != m.updatedAt,
               let a = Timestamp.parse(cur.message.updatedAt), let b = Timestamp.parse(m.updatedAt), a > b {
                return false
            }
            if cur.message.status != m.status, notes[m.messageId]?.busy != true { notes[m.messageId] = nil }
        } else if firstSeen[m.messageId] == nil {
            seenCounter += 1
            firstSeen[m.messageId] = seenCounter
        }
        touchCounter += 1
        touched[m.messageId] = touchCounter
        return true
    }

    /// Answer-less sends whose message turned up anyway give way to it (docs/sms.md 5.3).
    private func rematch() {
        guard pending.contains(where: { $0.state == .sending || $0.state == .unsure }) else { return }
        let found = SMSRules.claims(pending, entries: cached().values, firstSeen: firstSeen, selfDeviceId: selfDeviceId(), claimed: claimed)
        guard !found.isEmpty else { return }
        for (key, id) in found {
            claimed.insert(id)
            log("sms send key=\(key) turned up as message=\(id)")
        }
        pending.removeAll { found[$0.key] != nil }
    }

    private func update(_ key: String, _ change: (inout SMSPending) -> Void) {
        guard let i = pending.firstIndex(where: { $0.key == key }) else { return }
        change(&pending[i])
    }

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
            var pendingTasks = Array(tasks.values)
            if let reloadTask { pendingTasks.append(reloadTask) }
            if let deleting { pendingTasks.append(deleting) }
            if pendingTasks.isEmpty { return }
            for t in pendingTasks { await t.value }
        }
    }
}

/// Resumes a continuation with the first answer given; later ones are dropped.
@MainActor
private final class FirstAnswer<Value: Sendable> {
    private var continuation: CheckedContinuation<Value, Never>?

    init(_ continuation: CheckedContinuation<Value, Never>) { self.continuation = continuation }

    func give(_ value: Value) {
        continuation?.resume(returning: value)
        continuation = nil
    }
}
