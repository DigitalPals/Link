import Foundation
import Observation

/// A send whose outcome isn't known yet, kept on the phone until it is (contract 4.20: "one
/// message, one key"). Only sends still on their way or in doubt are written; their text
/// stays in app-private storage, protected and out of backups, and never in a log.
public struct WhatsAppOutboxEntry: Codable, Sendable, Equatable {
    public var key: String
    public var chatId: String?
    public var to: String?
    /// The text, or a photo's caption.
    public var text: String
    public var startedAt: Date
    /// The linked account (`linked_at`) it went to.
    public var account: String?
    /// The phone that sent it: keys are per phone.
    public var deviceId: String
    /// A photo send. Its picture is never written here: only the key and caption, so it can be
    /// asked about after a restart, never sent again. Absent from what older versions wrote.
    public var photo: Bool?

    public init(
        key: String, chatId: String?, to: String?, text: String, startedAt: Date, account: String?, deviceId: String, photo: Bool? = nil
    ) {
        self.key = key
        self.chatId = chatId
        self.to = to
        self.text = text
        self.startedAt = startedAt
        self.account = account
        self.deviceId = deviceId
        self.photo = photo
    }
}

extension WhatsAppOutboxEntry: CustomStringConvertible {
    public var description: String { "WhatsAppOutboxEntry(\(key), chat: \(chatId ?? "new"))" }
}

/// What the outbox holds now.
public enum WhatsAppOutboxContents: Sendable, Equatable {
    case entries([WhatsAppOutboxEntry])
    /// There is a file, but it can't be read now (before the first unlock, a read error). It
    /// is left as it is, and nothing new is sent until it reads.
    case unreadable
}

/// The outbox could not keep a send: it wasn't sent.
public struct WhatsAppOutboxError: Error, Sendable, Equatable {
    public init() {}
}

/// The protected file in the app, memory in tests. Erased at sign-out and unlink.
public protocol WhatsAppOutbox: Sendable {
    func load() -> WhatsAppOutboxContents
    /// Replaces what is held, atomically, protected and out of backups. Throws when that isn't
    /// certain; the file then holds what it held before.
    func save(_ entries: [WhatsAppOutboxEntry]) throws
    func clear()
}

public final class MemoryWhatsAppOutbox: WhatsAppOutbox, @unchecked Sendable {
    private let lock = NSLock()
    private var value: [WhatsAppOutboxEntry]
    private var _failSaves = false
    private var _unreadable = false
    private var _saves = 0

    public init(_ value: [WhatsAppOutboxEntry] = []) { self.value = value }

    /// What it holds, whatever `unreadable` says (tests).
    public var held: [WhatsAppOutboxEntry] { lock.withLock { value } }
    /// Saves throw and change nothing (tests: a full disk).
    public var failSaves: Bool {
        get { lock.withLock { _failSaves } }
        set { lock.withLock { _failSaves = newValue } }
    }
    /// Loads answer `.unreadable` (tests: before the first unlock).
    public var unreadable: Bool {
        get { lock.withLock { _unreadable } }
        set { lock.withLock { _unreadable = newValue } }
    }
    /// Saves that went through.
    public var saves: Int { lock.withLock { _saves } }

    public func load() -> WhatsAppOutboxContents {
        lock.lock(); defer { lock.unlock() }
        return _unreadable ? .unreadable : .entries(value)
    }

    public func save(_ entries: [WhatsAppOutboxEntry]) throws {
        lock.lock(); defer { lock.unlock() }
        guard !_failSaves, !_unreadable else { throw WhatsAppOutboxError() }
        value = entries
        _saves += 1
    }

    public func clear() {
        lock.lock(); defer { lock.unlock() }
        value = []
    }
}

/// What a tap on Send did.
public enum WhatsAppSendStart: Sendable, Equatable {
    /// On its way, with its own key.
    case started(key: String)
    /// The text can't go: the line under the composer.
    case problem(String)
    /// WhatsApp can't send now (paused, offline, not linked, a read-only chat): Send is off.
    case unavailable(String)
}

/// A number the person typed or picked on New message, checked with Link.
public enum WhatsAppLookup: Sendable, Equatable {
    case checking
    /// On WhatsApp; the chat when Link holds one already.
    case onWhatsApp(chatId: String?)
    case notOnWhatsApp
    case failed(String)
}

/// A send by number that Link answered: the chat it went to. New message follows it only
/// while it still shows that number.
public struct WhatsAppStartedChat: Sendable, Equatable {
    public var key: String
    /// The E.164 number it went to.
    public var to: String
    public var chatId: String

    public init(key: String, to: String, chatId: String) {
        self.key = key
        self.to = to
        self.chatId = chatId
    }
}

/// A photo picked to send, made small enough on the phone (`WhatsAppPhotoRules`), with its
/// own caption. Memory only.
public struct WhatsAppPhotoDraft: Sendable, Equatable, Identifiable {
    public var id: String
    public var jpeg: Data
    public var caption: String

    public init(id: String = UUID().uuidString, jpeg: Data, caption: String = "") {
        self.id = id
        self.jpeg = jpeg
        self.caption = caption
    }
}

extension WhatsAppPhotoDraft: CustomStringConvertible {
    public var description: String { "WhatsAppPhotoDraft(\(jpeg.count) bytes, caption: \(caption.count))" }
}

/// The message replies are for: its id and version, as an edit keeps the id.
public struct WhatsAppSuggestionTarget: Sendable, Equatable {
    public var messageId: String
    public var version: Int64
}

/// Replies Link suggested for one version of one message of a chat.
public struct WhatsAppSuggestionSet: Sendable, Equatable {
    public var target: WhatsAppSuggestionTarget
    public var replies: [String]
}

/// One chat's messages as far as they were read.
public struct WhatsAppHistory: Sendable, Equatable {
    /// Older messages: `before` for the next page; nil once Link's history starts.
    public var nextBefore: String?
    public var historyBefore: String?
    public var retryOlder = false
    public var loaded = false
    public var loading = false
    public var error: String?
    public var atStart: Bool { loaded && nextBefore == nil && historyBefore == nil }
}

/// WhatsApp on this phone (contract 4.20, design B): Link's status, the chats and their
/// messages kept up with the changes feed, sends with one key each and no retries, typing,
/// reading, search, lookups, and the account's settings, linking and unlinking behind the
/// phone's own check and the home Wi-Fi. Texts, names, numbers and QR codes stay in memory
/// and on screen, never in a log line; sends in doubt are kept in `WhatsAppOutbox`.
///
/// Two counters keep late answers out: `generation` moves whenever what was read of Link's
/// store goes (a resync, a new store, the session's end), `sessionGeneration` only when the
/// session ends (sign-out, unlink, another account, the link lost, this phone disabled).
/// Sends belong to the session: their answers count while their key is still held.
@MainActor
@Observable
public final class WhatsAppModel {
    public static let pageSize = 50
    public static let changesPage = 200
    /// Pages of changes read in one catch-up before it lets the screen draw.
    static let maxChangePages = 50
    /// Removed ids remembered, so a page read before a removal can't bring them back.
    static let maxRemoved = 4000

    // MARK: State

    /// The server has no WhatsApp (`404`): Messages looks as before, no alerts are asked for.
    public private(set) var absent = false
    /// Link's answers can't be used now (this phone is disabled, or the server's key isn't
    /// the enrolled one): WhatsApp is hidden and nothing read stays until a status read works.
    public private(set) var suspended = false
    public private(set) var status: WhatsAppStatus?
    /// The last status read got no answer.
    public private(set) var unreachable = false
    public private(set) var chats: [String: WhatsAppChat] = [:]
    public private(set) var chatsLoaded = false
    public private(set) var chatsLoading = false
    /// More (older) chats: `before` of the next page.
    public private(set) var chatsNextBefore: String?
    public private(set) var messages: [String: [String: WhatsAppMessage]] = [:]
    public private(set) var history: [String: WhatsAppHistory] = [:]
    public private(set) var typing: [String: WhatsAppTypingEvent] = [:]
    public private(set) var pending: [WhatsAppPending] = []
    /// Messages Check now runs for.
    public private(set) var checking: Set<String> = []
    /// What Check now found, per message.
    public private(set) var notes: [String: String] = [:]
    /// Per chat (or `to:<number>` for a new one): memory only.
    public private(set) var drafts: [String: String] = [:]
    /// The chat on screen: its messages are marked read, its alerts don't show.
    public private(set) var openChatId: String?
    /// Changes with every change of what the screens read.
    public private(set) var revision: UInt64 = 0
    /// The last send by number Link answered: New message goes to its chat while it still
    /// shows that number.
    public private(set) var startedChat: WhatsAppStartedChat?
    /// Moves when the session ends: the screens drop what was typed, searched or opened for it.
    public private(set) var session = 0
    /// Chats that went while a screen may show them (removed, or Link's store is new).
    public private(set) var gone: Set<String> = []
    /// The outbox was read. Until then (before the first unlock, a read error) nothing new
    /// is sent and nothing is written to it.
    public private(set) var outboxReady = false

    // Photos
    /// Photos read from Link, by message id: memory only, gone with their message, a resync
    /// and the session. A photo not held shows `.idle` and is read again when it shows.
    public private(set) var photos: [String: WhatsAppBubblePhoto.State] = [:]
    /// The pictures of this phone's photo sends Link hasn't answered, by key: memory only,
    /// never in the outbox.
    private var pendingPhotos: [String: Data] = [:]
    /// Link answered a photo send with `404` for a chat it holds: an older server. Photos are
    /// offered again after the next refresh.
    public private(set) var photosUnsupported = false

    // Reply suggestions
    /// Reply suggestions are on for this phone (Settings › WhatsApp): off until the person
    /// turns them on, as they send the open chat's recent texts to OpenAI. A choice made while they went
    /// to Google Gemini doesn't count: the person agrees again (DefaultsLocalState).
    public internal(set) var smartReplies = false
    /// They were on while they went to Google Gemini: Settings says they need turning on again.
    public internal(set) var repliesAskAgain = false
    /// Link's replies per chat, for the message they were asked for.
    public private(set) var suggestions: [String: WhatsAppSuggestionSet] = [:]

    // Search
    public private(set) var query = ""
    public private(set) var hits: [WhatsAppSearchHit] = []
    public private(set) var searching = false
    public private(set) var searchError: String?

    // Lookups (New message)
    public private(set) var lookups: [String: WhatsAppLookup] = [:]

    // Managing the link
    public private(set) var unlocked = false
    public private(set) var checkingOwner = false
    public private(set) var lockMessage: String?
    public private(set) var busy = false
    public private(set) var error: String?
    /// The QR code being shown: memory only, gone when access ends or the app leaves the screen.
    public private(set) var linkCode: WhatsAppLinkCode?
    public private(set) var linking = false
    public private(set) var unlinkAsked = false
    /// A short line after a change ("Unlinked. Check Linked devices on your primary phone.").
    public private(set) var toast: String?
    /// Link refused a code while it reports `account_mismatch`: it holds another account's
    /// link, which needs a look on the server. Link WhatsApp isn't offered until the state
    /// changes.
    public private(set) var mismatchHeld = false

    // Resume from Messages or a chat
    /// A Resume from Messages or a chat is on its way: its own check, then the change.
    public private(set) var resuming = false
    /// Why the last Resume from Messages or a chat didn't resume (away from home, no screen
    /// lock, Link refused), for the place it was tapped. Settings' own lines are apart.
    public private(set) var resumeNote: String?

    public var connection: WhatsAppConnection { WhatsAppText.connection(status: status, absent: absent || suspended, unreachable: unreachable) }
    /// Why WhatsApp can't be used here now, and whether Link WhatsApp may be offered.
    public var unusable: WhatsAppUnusable? { WhatsAppText.unusable(status, connection: connection, mismatchHeld: mismatchHeld) }
    /// Link WhatsApp is offered: Link answered with a state it links from.
    public var canLink: Bool { shown && unusable?.canLink == true }
    /// WhatsApp shows in Messages: the server has it and answered.
    public var shown: Bool { !absent && !suspended && status != nil }
    /// The status says Link may read history (linked, paused included).
    public var canRead: Bool { shown && status?.stateValue.canRead == true }
    /// The WhatsApp badge, apart from the SMS badge (muted chats left out by Link).
    public var unreadMessages: Int { shown ? (status?.unreadMessages ?? 0) : 0 }

    // MARK: Ports

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored var selfDeviceId: @MainActor () -> String? = { nil }
    /// The status answered `200` (true) or `404` (false): the push registration follows it.
    @ObservationIgnored var onAvailability: @MainActor (Bool) -> Void = { _ in }
    /// The phone's own check. Until the app sets it, changes stay shut (fails closed).
    @ObservationIgnored public var ownerCheck: @MainActor (String) async -> OwnerCheck = { _ in .noScreenLock }
    /// Waits (a QR code's renewal, typing's end, the search's pause); tests make it instant.
    @ObservationIgnored public var wait: @Sendable (TimeInterval) async -> Void = { try? await Task.sleep(nanoseconds: UInt64(max(0, $0) * 1e9)) }
    @ObservationIgnored private let outbox: WhatsAppOutbox
    @ObservationIgnored private let now: @MainActor () -> Date
    @ObservationIgnored private let newKey: @MainActor () -> String
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var cursor: String?
    @ObservationIgnored private var epoch: String?
    /// The store last read, kept across a resync: another one means new chat ids.
    @ObservationIgnored private var lastEpoch: String?
    /// The linked account (`linked_at`) everything held belongs to.
    @ObservationIgnored private var account: String?
    /// Bumped whenever what was read of the store goes: a late answer about it is dropped.
    @ObservationIgnored private var generation = 0
    /// Bumped when the session ends: a late answer of any kind is dropped.
    @ObservationIgnored private var sessionGeneration = 0
    /// Bumped by every status applied: a status read that started before one is read again.
    @ObservationIgnored private var statusSeq = 0
    /// Bumped when access ends: a late check or QR code is dropped.
    @ObservationIgnored private var accessGeneration = 0
    /// Bumped when access ends: a change on its way no longer holds `busy`.
    @ObservationIgnored private var manageToken = 0
    /// Bumped by every Resume from Messages or a chat and when it ends (`endResume`, `lock`):
    /// a check or answer of an earlier one does nothing.
    @ObservationIgnored private var resumeRound = 0
    @ObservationIgnored private var catchUpTask: Task<Void, Never>?
    @ObservationIgnored private var catchUpAgain = false
    /// Resyncs since the last catch-up that ended well.
    @ObservationIgnored private var resyncs = 0
    @ObservationIgnored private var statusTask: Task<Void, Never>?
    @ObservationIgnored private var statusAgain = false
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    @ObservationIgnored private var foreground = false
    @ObservationIgnored private var typingSentAt: [String: Date] = [:]
    @ObservationIgnored private var reading: Set<String> = []
    /// The message each chat was last marked read through.
    @ObservationIgnored private var readThrough: [String: String] = [:]
    /// Ids the changes feed removed since the store was last read from its start.
    @ObservationIgnored private var removedChats: Set<String> = []
    @ObservationIgnored private var removedMessages: Set<String> = []
    @ObservationIgnored private var searchGeneration = 0
    /// The store was read again: the search runs again once its first page is in.
    @ObservationIgnored private var searchStale = false
    @ObservationIgnored private var linkGeneration = 0
    /// When this QR session started: it stops after `linkFor`.
    @ObservationIgnored private var linkStartedAt: Date?
    /// Entries of the outbox file that aren't this enrollment's: written back as they were.
    @ObservationIgnored private var outboxKept: [WhatsAppOutboxEntry] = []
    static let linkFor: TimeInterval = 6 * 60
    /// Ready photos kept in memory at most; the oldest goes first and is read again if shown.
    static let photosKept = 30
    /// Ready photos, oldest first.
    @ObservationIgnored private var photoOrder: [String] = []
    /// Photo sends to a chat go one after the other, in the order they were picked.
    @ObservationIgnored private var photoChain: [String: Task<Void, Never>] = [:]
    /// The message (and version) each chat's replies were last asked for, or are being asked for.
    @ObservationIgnored private var suggestionAsked: [String: WhatsAppSuggestionTarget] = [:]
    /// Bumped when every chat's replies go (turned off, a resync): a pause on its way ends.
    @ObservationIgnored private var suggestionGeneration = 0
    /// Per chat: bumped by each ask, so only the chat's own newer ask ends a pause on its way
    /// (another chat opened meanwhile doesn't).
    @ObservationIgnored private var suggestionRound: [String: Int] = [:]
    /// Link answered `404`: a server without suggestions. Asked again after the next refresh.
    @ObservationIgnored private var suggestionsUnsupported = false
    /// The pause after the chat settles before replies are asked for.
    static let suggestionPause: TimeInterval = 0.8
    /// Saves the reply suggestions switch (this phone's local state).
    @ObservationIgnored var onSmartReplies: @MainActor (Bool) -> Void = { _ in }

    public init(
        outbox: WhatsAppOutbox = MemoryWhatsAppOutbox(),
        now: @escaping @MainActor () -> Date = { Date() },
        newKey: @escaping @MainActor () -> String = { UUID().uuidString.lowercased() },
        log: @escaping LinkLogger = { _ in }
    ) {
        self.outbox = outbox
        self.now = now
        self.newKey = newKey
        self.log = log
    }

    private func changed() {
        revision &+= 1
        considerSuggestions()
    }

    // MARK: Lists for the screens

    /// The WhatsApp lane, newest first: the chats, and a row per number a first send went to
    /// that Link hasn't answered yet.
    public func rows(names: ContactNames, calendar: SMSCalendar) -> [WhatsAppChatRow] {
        let held = WhatsAppText.rows(Array(chats.values), pending: pending, typing: liveTyping(), names: names, calendar: calendar)
        let fresh = WhatsAppText.newChatRows(pending, names: names, calendar: calendar)
        guard !fresh.isEmpty else { return held }
        return (held + fresh).sorted { $0.lastAt != $1.lastAt ? $0.lastAt > $1.lastAt : $0.chatId > $1.chatId }
    }

    public func thread(_ chatId: String, names: ContactNames, calendar: SMSCalendar) -> [WhatsAppThreadItem] {
        guard let chat = chats[chatId] else { return [] }
        let h = history[chatId]
        var items = WhatsAppText.thread(
            chat, messages: Array((messages[chatId] ?? [:]).values), pending: pending.filter { $0.chatId == chatId }, checking: checking,
            notes: notes, atStart: h?.atStart == true, historySince: status?.historySince, names: names, calendar: calendar
        )
        for i in items.indices {
            guard case .bubble(var b) = items[i], let photo = b.photo else { continue }
            if photo.id.hasPrefix(WhatsAppText.pendingPrefix) {
                let key = String(photo.id.dropFirst(WhatsAppText.pendingPrefix.count))
                if let data = pendingPhotos[key] {
                    b.photo?.state = .ready(data)
                } else {
                    // The picture didn't outlive a restart: it can be asked about, not sent again.
                    b.actions.removeAll { $0 == .sendAgain }
                }
            } else {
                b.photo?.state = photos[photo.id] ?? .idle
            }
            items[i] = .bubble(b)
        }
        if items.first == .more, let h {
            if h.historyBefore != nil && !connection.canSend {
                items[0] = .historyStart("Older messages need a WhatsApp connection.")
            } else if h.retryOlder && !h.loading {
                items[0] = .retryOlder
            } else if let cursor = h.nextBefore ?? h.historyBefore {
                items[0] = .loadingOlder(cursor)
            }
        }
        return items
    }

    /// Someone types in the chat now (nil when no one does).
    public func typingNow(_ chatId: String) -> WhatsAppTypingEvent? { liveTyping()[chatId] }

    private func liveTyping() -> [String: WhatsAppTypingEvent] {
        let t = now()
        return typing.filter { ($0.value.stateValue == .typing || $0.value.stateValue == .recording) && (Timestamp.parse($0.value.expiresAt) ?? .distantPast) > t }
    }

    /// The direct chat with this number, when Link holds one (the per-contact switch).
    public func directChat(forPeer peer: String) -> WhatsAppChat? {
        guard canRead else { return nil }
        return chats.values.filter { $0.kindValue == .direct && $0.phone == peer }.max { $0.lastActivityAt < $1.lastActivityAt }
    }

    public func draft(_ chatId: String) -> String { drafts[chatId] ?? "" }

    /// The replies Link suggested for the open chat, while they still fit: reply suggestions on,
    /// the chat open and in front, connected, the chat can be sent to, nothing typed, nothing
    /// of this phone's on its way, and the newest message is still the received text they were
    /// asked for. Zero to three; they only fill the draft.
    public func quickReplies(_ chatId: String) -> [String] {
        guard let target = suggestionTarget(chatId), let s = suggestions[chatId], s.target == target else { return [] }
        return s.replies
    }

    /// Photos can be sent to this chat now.
    public func canSendPhotos(_ chatId: String) -> Bool {
        connection.canSend && chats[chatId]?.canSend == true && !photosUnsupported && !gone.contains(chatId)
    }

    /// The message replies would be for: the open chat's newest message as it is now (an edit
    /// is a new version of the same id), when it is a received text that wasn't deleted and
    /// everything else allows asking (`quickReplies`).
    private func suggestionTarget(_ chatId: String) -> WhatsAppSuggestionTarget? {
        guard smartReplies, !suggestionsUnsupported, foreground, openChatId == chatId, !gone.contains(chatId), connection.canSend else { return nil }
        guard let chat = chats[chatId], chat.canSend, draft(chatId).isEmpty, history[chatId]?.loaded == true else { return nil }
        guard pending.allSatisfy({ $0.chatId != chatId }) else { return nil }
        guard let newest = (messages[chatId] ?? [:]).values.max(by: { $0.readOrder < $1.readOrder }) else { return nil }
        guard newest.directionValue == .inbound, newest.kindValue == .text, newest.revoked != true,
              let text = newest.text, !text.allSatisfy(\.isWhitespace), WhatsAppRules.isMessageId(newest.messageId) else { return nil }
        return WhatsAppSuggestionTarget(messageId: newest.messageId, version: newest.version)
    }

    /// After every change: when the open chat now wants replies for a message they weren't
    /// asked for yet, they're asked for after a short pause, if it still wants them then. An
    /// answer for a message that is no longer the newest (or a chat typed in meanwhile) never
    /// shows (`quickReplies`). They are extra: a failure only logs, so it never changes how
    /// WhatsApp reads as connected, and nothing waits for them.
    private func considerSuggestions() {
        guard smartReplies, let chatId = openChatId, let target = suggestionTarget(chatId), suggestionAsked[chatId] != target else { return }
        suggestionAsked[chatId] = target
        suggestionRound[chatId, default: 0] &+= 1
        let round = suggestionRound[chatId]
        let epoch = suggestionGeneration
        let gen = generation
        let session = sessionGeneration
        spawn {
            await self.wait(Self.suggestionPause)
            guard round == self.suggestionRound[chatId], epoch == self.suggestionGeneration, gen == self.generation, session == self.sessionGeneration,
                  self.suggestionTarget(chatId) == target, let api = self.api() else {
                // Typed in, sent, or another chat open now: asked again once it fits again
                // (back in this chat, the draft empty again).
                if self.suggestionAsked[chatId] == target, self.suggestionTarget(chatId) != target { self.suggestionAsked[chatId] = nil }
                return
            }
            do {
                let replies = try await api.whatsappSuggestions(chatId, messageId: target.messageId)
                guard gen == self.generation, session == self.sessionGeneration, self.smartReplies, self.suggestionAsked[chatId] == target else { return }
                self.suggestions[chatId] = WhatsAppSuggestionSet(target: target, replies: replies)
                self.changed()
            } catch let e as APIError where e.httpStatus == 404 {
                guard session == self.sessionGeneration else { return }
                self.suggestionsUnsupported = true
                self.log("whatsapp suggestions not offered by this server")
            } catch let e as APIError {
                // Nothing shows; the next new message (or edit) asks again.
                self.log("whatsapp suggestions not read: \(WhatsAppText.logCode(e))")
            } catch {
                if !(error is CancellationError) { self.log("whatsapp suggestions not read (no answer)") }
            }
        }
    }

    /// Settings › WhatsApp › Reply suggestions, on this phone only.
    public func setSmartReplies(_ on: Bool) {
        guard smartReplies != on else { return }
        smartReplies = on
        repliesAskAgain = false
        onSmartReplies(on)
        if !on {
            suggestions = [:]
            suggestionAsked = [:]
            suggestionGeneration += 1
        }
        changed()
    }

    // MARK: Photos

    /// The message holding this id, and its chat.
    private func held(_ messageId: String) -> WhatsAppMessage? {
        for (_, list) in messages { if let m = list[messageId] { return m } }
        return nil
    }

    /// Reads a photo when its bubble shows (or again after a failure). Late answers about a
    /// message that went, was deleted or no longer has its photo are dropped.
    public func loadPhoto(_ messageId: String) {
        guard let m = held(messageId), m.hasPhoto else { return }
        switch photos[messageId] {
        case .loading?, .ready?, .gone?: return
        default: break
        }
        guard canRead, let api = api() else { return }
        let gen = generation
        photos[messageId] = .loading
        changed()
        spawn {
            do {
                let data = try await api.whatsappPhoto(messageId)
                guard gen == self.generation, self.photos[messageId] == .loading, self.held(messageId)?.hasPhoto == true else { return }
                self.keepPhoto(data, for: messageId)
            } catch let e as APIError where e.httpStatus == 404 || e.code == "invalid_photo" {
                guard gen == self.generation, self.photos[messageId] == .loading else { return }
                self.photos[messageId] = .gone
                self.log("whatsapp photo \(messageId) not available: \(e.httpStatus == 404 ? "gone" : "invalid")")
                self.changed()
            } catch {
                guard gen == self.generation, self.photos[messageId] == .loading else { return }
                self.photos[messageId] = .failed
                self.failed(error, what: "photo")
            }
        }
    }

    private func keepPhoto(_ data: Data, for messageId: String) {
        photos[messageId] = .ready(data)
        photoOrder.removeAll { $0 == messageId }
        photoOrder.append(messageId)
        while photoOrder.count > Self.photosKept {
            let old = photoOrder.removeFirst()
            photos[old] = nil
        }
        changed()
    }

    private func dropPhotos<S: Sequence>(_ ids: S) where S.Element == String {
        for id in ids where photos[id] != nil {
            photos[id] = nil
            photoOrder.removeAll { $0 == id }
        }
    }

    // MARK: Reading

    /// On launch, foreground and pull to refresh: the status, then what changed.
    public func refresh() async {
        if !outboxReady { reloadOutbox() }
        // The server may have been updated meanwhile.
        photosUnsupported = false
        suggestionsUnsupported = false
        await reloadStatus()
        guard shown else { return }
        if canRead {
            await catchUpNow()
            // A send in doubt to a chat that isn't on the first page: its chat, so it shows.
            for id in Set(pending.compactMap(\.chatId)) where chats[id] == nil {
                _ = await fetchChat(id)
            }
        }
        checkUnsure()
    }

    /// Reads the status. One at a time: asked while one is on its way, it reads once more.
    public func reloadStatus() async {
        statusAgain = true
        if let statusTask { return await statusTask.value }
        let task = Task { @MainActor [weak self] in
            while let self, self.statusAgain {
                self.statusAgain = false
                await self.readStatus()
            }
            self?.statusTask = nil
        }
        statusTask = task
        await task.value
    }

    private func readStatus() async {
        guard let api = api() else { return }
        let session = sessionGeneration
        let seq = statusSeq
        do {
            let s = try await api.whatsappStatus()
            guard session == sessionGeneration else { return }
            // A status that arrived meanwhile (an event, a settings answer) may be newer than
            // this one: it is read again, so the last word is the newest.
            guard seq == statusSeq else {
                statusAgain = true
                return
            }
            let was = absent || status == nil
            absent = false
            suspended = false
            unreachable = false
            apply(status: s)
            if was { onAvailability(true) }
        } catch let e as APIError {
            guard session == sessionGeneration else { return }
            if e.httpStatus == 401 {
                onUnauthorized()
            } else if e.code == "device_disabled" {
                suspend()
            } else if e.httpStatus == 404 {
                let had = !absent
                if status != nil || !chats.isEmpty { endSession(keepOutbox: true) }
                absent = true
                suspended = false
                unreachable = false
                status = nil
                changed()
                if had { onAvailability(false) }
            } else {
                unreachable = true
                changed()
            }
        } catch is CancellationError {
            return
        } catch {
            guard session == sessionGeneration else { return }
            if error.isPinMismatch {
                suspend()
            } else {
                unreachable = true
                changed()
            }
        }
    }

    /// A status from the server (read, an event, a settings answer).
    func apply(status s: WhatsAppStatus) {
        statusSeq &+= 1
        let newAccount = s.account?.linkedAt
        let state = s.stateValue
        var purged = false
        // Another account, or the link gone: nothing held belongs to what Link has now.
        if let held = account, let newAccount, held != newAccount {
            log("whatsapp account changed; dropping what was held")
            endSession(keepOutbox: false)
            purged = true
        } else if [.unlinked, .linking, .accountMismatch, .loggedOut].contains(state), account != nil || !chats.isEmpty || !pending.isEmpty {
            log("whatsapp not linked (\(state.rawValue)); dropping what was held")
            endSession(keepOutbox: false)
        }
        if let newAccount {
            account = newAccount
            // Sends kept from an earlier link (read from the outbox at launch): Link can't
            // answer for them in this one, and they never show in its chats.
            let before = pending.count
            pending.removeAll { $0.account != nil && $0.account != newAccount }
            if pending.count != before {
                log("whatsapp dropped \(before - pending.count) sends of an earlier link")
                saveOutbox()
            }
        }
        let wasRead = canRead
        status = s
        if s.stateValue.linked {
            linkCode = nil
            linking = false
            linkGeneration += 1
        }
        if state != .accountMismatch { mismatchHeld = false }
        // Resumed (or no longer paused) meanwhile: why the last Resume failed no longer counts.
        if state != .paused { resumeNote = nil }
        changed()
        if canRead && (!wasRead || purged) { catchUp() }
    }

    /// The first page of chats, at the start and after a resync, inside the catch-up (never on
    /// its own: two would race). False when it couldn't be read.
    private func loadFirstPage(_ api: LinkAPI) async -> Bool {
        var gen = generation
        chatsLoading = true
        do {
            let r = try await api.whatsappChats(limit: Self.pageSize)
            guard gen == generation else { return false }
            let e = WhatsAppText.epoch(ofCursor: r.cursor)
            if let known = epoch ?? lastEpoch, let e, known != e {
                // Link's store is new: its chats have new ids, so nothing read before stays.
                newStore()
                gen = generation
            }
            epoch = e
            if let e { lastEpoch = e }
            cursor = r.cursor
            var fresh: [String: WhatsAppChat] = [:]
            for c in r.chats where WhatsAppRules.isChatId(c.chatId) && !removedChats.contains(c.chatId) {
                fresh[c.chatId] = newer(c, than: chats[c.chatId])
                gone.remove(c.chatId)
            }
            // Chats on older pages stay until a resync says otherwise.
            for (id, c) in chats where fresh[id] == nil && !r.chats.isEmpty {
                if let oldest = r.chats.last, c.lastActivityAt < oldest.lastActivityAt { fresh[id] = c }
            }
            chats = fresh
            messages = messages.filter { chats[$0.key] != nil }
            history = history.filter { chats[$0.key] != nil }
            chatsNextBefore = r.nextBefore
            chatsLoaded = true
            chatsLoading = false
            changed()
            // The chat on screen stays on screen: its messages are read again.
            if let open = openChatId, !gone.contains(open) { await loadNewest(open) }
            if searchStale, gen == generation {
                searchStale = false
                runSearch()
            }
            return gen == generation
        } catch {
            guard gen == generation else { return false }
            chatsLoading = false
            failed(error, what: "chats")
            return false
        }
    }

    /// Older chats, when the list is scrolled to its end.
    public func loadMoreChats() {
        guard let before = chatsNextBefore, !chatsLoading, canRead, let api = api() else { return }
        let gen = generation
        chatsLoading = true
        spawn {
            do {
                let r = try await api.whatsappChats(limit: Self.pageSize, before: before)
                guard gen == self.generation else { return }
                for c in r.chats where WhatsAppRules.isChatId(c.chatId) && !self.removedChats.contains(c.chatId) {
                    self.chats[c.chatId] = self.newer(c, than: self.chats[c.chatId])
                }
                self.chatsNextBefore = r.nextBefore
                self.chatsLoading = false
                self.changed()
            } catch {
                guard gen == self.generation else { return }
                self.chatsLoading = false
                self.failed(error, what: "older chats")
            }
        }
    }

    /// One chat by its opaque id (an alert or a send for a chat that isn't on the first page).
    /// True when Link has it.
    public func fetchChat(_ chatId: String) async -> Bool {
        guard WhatsAppRules.isChatId(chatId), !removedChats.contains(chatId) else { return false }
        if chats[chatId] != nil { return true }
        guard canRead, let api = api() else { return false }
        let gen = generation
        do {
            let c = try await api.whatsappChat(chatId)
            guard gen == generation, c.chatId == chatId, !removedChats.contains(chatId) else { return false }
            chats[chatId] = newer(c, than: chats[chatId])
            gone.remove(chatId)
            changed()
            return true
        } catch let e as APIError where e.httpStatus == 404 {
            return false
        } catch {
            guard gen == generation else { return false }
            failed(error, what: "chat")
            return false
        }
    }

    /// Opens a chat: its newest messages, and they're read.
    public func open(_ chatId: String) {
        guard WhatsAppRules.isChatId(chatId) else { return }
        if openChatId != chatId, let old = openChatId { stopTyping(old) }
        openChatId = chatId
        guard !gone.contains(chatId) else { return }
        if history[chatId]?.loaded == true {
            markRead(chatId)
        } else if history[chatId]?.loading != true {
            spawn { await self.loadNewest(chatId) }
        }
    }

    /// The chat left the screen.
    public func close(_ chatId: String) {
        guard openChatId == chatId else { return }
        stopTyping(chatId)
        openChatId = nil
    }

    func loadNewest(_ chatId: String) async {
        guard canRead, let api = api(), !removedChats.contains(chatId) else { return }
        let gen = generation
        history[chatId, default: WhatsAppHistory()].loading = true
        do {
            let r = try await api.whatsappMessages(chatId, limit: Self.pageSize)
            guard gen == generation else { return }
            // Removed while it was read: the page is older than the removal.
            guard !removedChats.contains(chatId) else { return }
            chats[chatId] = newer(r.chat, than: chats[chatId])
            gone.remove(chatId)
            merge(r.messages, into: chatId)
            var h = history[chatId] ?? WhatsAppHistory()
            // Pages already read further back stay valid.
            if !h.loaded || h.atStart {
                h.nextBefore = r.nextBefore
                h.historyBefore = r.historyBefore
            }
            h.loaded = true
            h.loading = false
            h.error = nil
            history[chatId] = h
            changed()
            markRead(chatId)
        } catch let e as APIError where e.httpStatus == 404 {
            guard gen == generation else { return }
            // The chat is gone (Link dropped it): it leaves the list.
            remove(chats: [chatId])
        } catch {
            guard gen == generation else { return }
            history[chatId, default: WhatsAppHistory()].loading = false
            history[chatId, default: WhatsAppHistory()].error = WhatsAppText.unreachable
            failed(error, what: "messages")
        }
    }

    /// The page before the oldest message read, when scrolled to the top.
    public func loadOlder(_ chatId: String) {
        guard let h = history[chatId], h.loaded, !h.loading, let before = h.nextBefore ?? h.historyBefore,
              h.historyBefore == nil || connection.canSend, let api = api() else { return }
        let gen = generation
        history[chatId]?.loading = true
        changed()
        spawn {
            do {
                let r = try await api.whatsappMessages(chatId, limit: Self.pageSize, before: before)
                guard gen == self.generation, self.history[chatId] != nil, !self.removedChats.contains(chatId) else { return }
                self.merge(r.messages, into: chatId)
                let retry = h.historyBefore != nil && r.messages.isEmpty
                self.history[chatId]?.nextBefore = r.nextBefore
                self.history[chatId]?.historyBefore = retry ? h.historyBefore : r.historyBefore
                self.history[chatId]?.retryOlder = retry
                self.history[chatId]?.loading = false
                self.changed()
            } catch {
                guard gen == self.generation else { return }
                self.history[chatId]?.loading = false
                self.history[chatId]?.retryOlder = true
                self.failed(error, what: "older messages")
            }
        }
    }

    /// Marks the open chat's received messages read, through the newest one, while Link is
    /// in front. Paused: nothing (Link answers 409 anyway). One read at a time per chat; a
    /// message that came while it was on its way is read after it.
    func markRead(_ chatId: String) {
        guard foreground, openChatId == chatId, let chat = chats[chatId], chat.unread > 0, !reading.contains(chatId) else { return }
        guard status?.stateValue != .paused, let api = api() else { return }
        // The reply to a read can preview an arrival that isn't in the open thread yet.
        guard history[chatId]?.loaded == true else { return }
        let inbound = (messages[chatId] ?? [:]).values.filter { $0.directionValue == .inbound }
        guard let newest = inbound.max(by: { $0.readOrder < $1.readOrder }) else { return }
        // Read through it already, and still unread: what's newer hasn't arrived here yet.
        guard readThrough[chatId] != newest.messageId else { return }
        let gen = generation
        reading.insert(chatId)
        spawn {
            do {
                let c = try await api.whatsappRead(chatId, through: newest.messageId, throughSeq: newest.createdSeq)
                guard gen == self.generation else { return }
                self.reading.remove(chatId)
                self.readThrough[chatId] = newest.messageId
                if !self.removedChats.contains(chatId) { self.chats[chatId] = self.newer(c, than: self.chats[chatId]) }
                self.changed()
                await self.reloadStatus()
                self.markRead(chatId)
            } catch {
                guard gen == self.generation else { return }
                self.reading.remove(chatId)
                self.failed(error, what: "read receipt")
            }
        }
    }

    // MARK: Keeping up

    /// Something changed (an event, a push, the stream connecting, foreground): reads the
    /// changes feed. One read at a time and one more after it however many ask meanwhile, so a
    /// flood of events is a handful of reads.
    public func catchUp() {
        guard canRead else { return }
        catchUpAgain = true
        guard catchUpTask == nil else { return }
        catchUpTask = Task { @MainActor [weak self] in
            while let self, self.catchUpAgain {
                self.catchUpAgain = false
                await self.catchUpOnce()
            }
            self?.catchUpTask = nil
        }
    }

    /// The catch-up running now (or a new one), to its end. Never from inside the catch-up.
    func catchUpNow() async {
        if catchUpTask == nil { catchUp() }
        if let catchUpTask { await catchUpTask.value }
    }

    private func catchUpOnce() async {
        guard canRead, let api = api() else { return }
        if cursor == nil {
            guard await loadFirstPage(api) else { return }
        }
        let gen = generation
        guard var from = cursor else { return }
        for _ in 0..<Self.maxChangePages {
            do {
                let c = try await api.whatsappChanges(since: from, limit: Self.changesPage)
                guard gen == generation, cursor == from else { return }
                if let epoch, let e = WhatsAppText.epoch(ofCursor: c.cursor), e != epoch {
                    // Link's store is new (relinked, started anew): new ids, read from the start.
                    lastEpoch = e
                    newStore()
                    resyncs += 1
                    catchUpAgain = resyncs <= 2
                    return
                }
                apply(c)
                cursor = c.cursor
                from = c.cursor
                resyncs = 0
                if !c.more { break }
            } catch let e as APIError where e.httpStatus == 410 {
                guard gen == generation else { return }
                resync()
                return
            } catch let e as APIError where e.code == "whatsapp_not_linked" {
                guard gen == generation else { return }
                await reloadStatus()
                return
            } catch {
                guard gen == generation else { return }
                failed(error, what: "changes")
                return
            }
        }
        if let open = openChatId { markRead(open) }
    }

    /// `410` or a new store: what was read goes, and the catch-up reads the chats from the
    /// start (twice in a row at most; then the next event or foreground tries again). Drafts,
    /// sends and the chat on screen stay: a store that is the same keeps its ids.
    private func resync() {
        log("whatsapp resync")
        if let epoch { lastEpoch = epoch }
        resetStore()
        resyncs += 1
        catchUpAgain = resyncs <= 2
    }

    private func apply(_ c: WhatsAppChanges) {
        let removedChatIds = Set(c.removedChatIds)
        let removedMessageIds = Set(c.removedMessageIds)
        for chat in c.chats where WhatsAppRules.isChatId(chat.chatId) && !removedChatIds.contains(chat.chatId) {
            // The feed is in order: a chat it has again is there again.
            removedChats.remove(chat.chatId)
            gone.remove(chat.chatId)
            chats[chat.chatId] = newer(chat, than: chats[chat.chatId])
        }
        var byChat: [String: [WhatsAppMessage]] = [:]
        for m in c.messages where !removedMessageIds.contains(m.messageId) {
            removedMessages.remove(m.messageId)
            byChat[m.chatId, default: []].append(m)
        }
        for (chatId, list) in byChat {
            // Chats read here (or being read) keep their messages; the rest come when opened.
            if history[chatId] != nil { merge(list, into: chatId) }
            for m in list { settle(m) }
            if var chat = chats[chatId], let last = chat.lastMessage, let m = list.first(where: { $0.messageId == last.messageId }), m.version > last.version {
                chat.lastMessage = m
                chats[chatId] = chat
            }
            refreshHits(with: list)
        }
        if !removedChatIds.isEmpty { remove(chats: c.removedChatIds) }
        if !removedMessageIds.isEmpty { remove(messages: c.removedMessageIds) }
        changed()
    }

    /// A `whatsapp` event: a status as it is, typing as it is, or ids that changed (read
    /// through the changes feed: events carry no text).
    public func apply(_ e: WhatsAppEvent) {
        guard !absent, !suspended else { return }
        switch e.kindValue {
        case .status:
            if let s = e.status {
                let was = status == nil
                apply(status: s)
                if was { onAvailability(true) }
            }
        case .chat, .message:
            catchUp()
        case .removed:
            remove(chats: e.removedChatIds ?? [])
            remove(messages: e.removedMessageIds ?? [])
            changed()
        case .typing:
            guard let t = e.typing, WhatsAppRules.isChatId(t.chatId), chats[t.chatId] != nil else { return }
            if t.stateValue == .typing || t.stateValue == .recording {
                typing[t.chatId] = t
                expireTyping(t)
            } else {
                typing[t.chatId] = nil
            }
            changed()
        case .unknown:
            return
        }
    }

    private func expireTyping(_ t: WhatsAppTypingEvent) {
        let left = min(30, max(0, (Timestamp.parse(t.expiresAt) ?? now()).timeIntervalSince(now())))
        let gen = generation
        spawn {
            await self.wait(left + 0.05)
            guard gen == self.generation, self.typing[t.chatId] == t else { return }
            self.typing[t.chatId] = nil
            self.changed()
        }
    }

    /// The stream (re)connected: what it missed.
    public func streamConnected() {
        guard shown else { return }
        if cursor == nil { spawn { await self.refresh() } } else { catchUp() }
    }

    /// Link came to the front (true) or left it. In front again after a sign-out and a new
    /// enrollment too: the app's place, not the account's.
    public func setForeground(_ on: Bool) {
        foreground = on
        if !on, let open = openChatId { stopTyping(open) }
        if on, let open = openChatId { markRead(open) }
        considerSuggestions()
    }

    // MARK: Drafts and typing

    public func setDraft(_ text: String, for chatId: String) {
        drafts[chatId] = text.isEmpty ? nil : text
        changed()
        guard WhatsAppRules.isChatId(chatId) else { return }
        if text.isEmpty {
            stopTyping(chatId)
        } else {
            sendTyping(chatId)
        }
    }

    private func sendTyping(_ chatId: String) {
        guard connection.canSend, chats[chatId]?.canSend == true, let api = api() else { return }
        let t = now()
        if let last = typingSentAt[chatId], t.timeIntervalSince(last) < WhatsAppText.typingEvery { return }
        typingSentAt[chatId] = t
        spawn { try? await api.whatsappTyping(chatId, .typing) }
    }

    private func stopTyping(_ chatId: String) {
        guard typingSentAt.removeValue(forKey: chatId) != nil, let api = api() else { return }
        spawn { try? await api.whatsappTyping(chatId, .stopped) }
    }

    /// Moves a direct chat's draft out (to Texts): the caller appends it to that SMS draft.
    /// Nil for a chat that can't be texted (a group, no number, a number SMS refuses).
    public func takeDraftForText(_ chatId: String) -> (peer: String, text: String)? {
        guard let chat = chats[chatId], let peer = WhatsAppText.smsPeer(chat) else { return nil }
        let text = draft(chatId)
        drafts[chatId] = nil
        stopTyping(chatId)
        changed()
        return (peer, text)
    }

    // MARK: Sending

    /// Sends the chat's draft: only while connected, to a chat that can be sent to, once. The
    /// draft goes only once the send is kept in the outbox.
    @discardableResult
    public func send(chatId: String) -> WhatsAppSendStart {
        guard let chat = chats[chatId] else { return .unavailable(WhatsAppText.cantSendHere) }
        if let why = WhatsAppText.banner(connection) { return .unavailable(why) }
        guard chat.canSend else { return .unavailable(WhatsAppText.cantSendHere) }
        switch WhatsAppRules.checkText(draft(chatId)) {
        case .problem(let p): return .problem(WhatsAppText.textProblem(p))
        case .ok(let text):
            let started = start(chatId: chatId, to: nil, text: text)
            if case .started = started {
                drafts[chatId] = nil
                stopTyping(chatId)
                changed()
            }
            return started
        }
    }

    /// New message by number: only to a number Link said is on WhatsApp. An existing direct
    /// chat with that number takes it by its id; otherwise Link finds the chat by the number.
    @discardableResult
    public func send(to raw: String, text raw2: String) -> WhatsAppSendStart {
        guard let to = WhatsAppRules.normalizeNumber(raw) else { return .problem(WhatsAppText.invalidNumber) }
        if let why = WhatsAppText.banner(connection) { return .unavailable(why) }
        var existing: String?
        switch lookups[to] {
        case .onWhatsApp(let chatId)?:
            if let chatId, let chat = chats[chatId] {
                guard chat.kindValue == .direct, chat.phone == nil || chat.phone == to, chat.canSend else { return .unavailable(WhatsAppText.cantSendHere) }
                existing = chatId
            }
        case .notOnWhatsApp?:
            return .unavailable(WhatsAppText.notOnWhatsApp)
        case .checking?:
            return .unavailable(WhatsAppText.lookingUp)
        case .failed?, nil:
            lookUpNumber(raw)
            return .unavailable(WhatsAppText.checkFirst)
        }
        switch WhatsAppRules.checkText(raw2) {
        case .problem(let p): return .problem(WhatsAppText.textProblem(p))
        case .ok(let text):
            let started = start(chatId: existing, to: existing == nil ? to : nil, text: text)
            if case .started = started { drafts[WhatsAppText.newChatPrefix + to] = nil }
            return started
        }
    }

    /// Sends picked photos to a chat Link holds, each as its own message with its own key and
    /// caption, in order: only while connected, to a chat that can be sent to. Everything is
    /// checked before the first goes; the pictures stay in memory only.
    @discardableResult
    public func sendPhotos(chatId: String, _ drafts: [WhatsAppPhotoDraft]) -> WhatsAppSendStart {
        guard let chat = chats[chatId], !gone.contains(chatId) else { return .unavailable(WhatsAppText.cantSendHere) }
        if let why = WhatsAppText.banner(connection) { return .unavailable(why) }
        guard chat.canSend else { return .unavailable(WhatsAppText.cantSendHere) }
        guard !photosUnsupported else { return .unavailable(WhatsAppText.photosUnsupported) }
        guard !drafts.isEmpty, drafts.count <= WhatsAppPhotoRules.maxPicked else { return .problem(WhatsAppText.photoCantPrepare) }
        var ready: [(jpeg: Data, caption: String)] = []
        for d in drafts {
            guard WhatsAppPhotoRules.acceptable(d.jpeg) else {
                return .problem(d.jpeg.count > WhatsAppPhotoRules.maxBytes ? WhatsAppText.photoTooBig : WhatsAppText.photoCantPrepare)
            }
            switch WhatsAppPhotoRules.caption(d.caption) {
            case .problem(let p): return .problem(WhatsAppText.textProblem(p))
            case .ok(let caption): ready.append((d.jpeg, caption))
            }
        }
        var first: String?
        for r in ready {
            switch start(chatId: chatId, to: nil, text: r.caption, photo: r.jpeg) {
            case .started(let key):
                if first == nil { first = key }
            case let other:
                // The ones before it are on their way; this one and the rest aren't.
                return first == nil ? other : .problem(WhatsAppText.notKept)
            }
        }
        return first.map { .started(key: $0) } ?? .problem(WhatsAppText.notKept)
    }

    /// Keeps the send in the outbox, then sends it. Nothing goes unless the outbox holds it.
    private func start(chatId: String?, to: String?, text: String, photo: Data? = nil) -> WhatsAppSendStart {
        if !outboxReady { reloadOutbox() }
        guard outboxReady, let device = selfDeviceId() else {
            log("whatsapp send not started: the outbox can't be read")
            return .problem(WhatsAppText.notKept)
        }
        let p = WhatsAppPending(key: newKey(), chatId: chatId, to: to, text: text, startedAt: now(), account: account, deviceId: device, photo: photo != nil)
        guard WhatsAppText.validKey(p.key), !pending.contains(where: { $0.key == p.key }) else { return .problem(WhatsAppText.notKept) }
        do {
            try persist(pending + [p])
        } catch {
            log("whatsapp send not started: the outbox couldn't be written")
            return .problem(WhatsAppText.notKept)
        }
        if let photo { pendingPhotos[p.key] = photo }
        pending.append(p)
        changed()
        log("whatsapp send started key=\(p.key) chat=\(chatId ?? "new") chars=\(text.unicodeScalars.count)\(photo.map { " photo=\($0.count)B" } ?? "")")
        let session = sessionGeneration
        if photo != nil, let chatId {
            // Photos to one chat go in the order they were picked, one at a time.
            let before = photoChain[chatId]
            photoChain[chatId] = spawn {
                await before?.value
                await self.post(p.key, session: session)
            }
        } else {
            spawn { await self.post(p.key, session: session) }
        }
        return .started(key: p.key)
    }

    private func isPending(_ key: String) -> Bool { pending.contains { $0.key == key } }

    /// The one try of a send. No answer is never taken for a failure: the send is in doubt
    /// and only `GET /v1/whatsapp/sends/{key}` (Check now) says what became of it. Only an
    /// answer that proves nothing was sent (`WhatsAppText.provesNotSent`) makes it "Not sent".
    private func post(_ key: String, session: Int) async {
        guard let p = pending.first(where: { $0.key == key }) else { return }
        let gen = generation
        guard session == sessionGeneration, connection.canSend, p.deviceId == selfDeviceId(), p.account == account, let api = api() else {
            update(key) { $0.state = .unsure }
            return
        }
        do {
            let r: (message: WhatsAppMessage, acknowledged: Bool)
            if p.photo {
                guard let chatId = p.chatId, let jpeg = pendingPhotos[key] else {
                    // Never went out: its picture isn't here to send.
                    update(key) { $0.state = .notSent(WhatsAppText.photoNotKept) }
                    return
                }
                r = try await api.sendWhatsAppPhoto(SendWhatsAppPhotoRequest(chatId: chatId, text: p.text, jpeg: jpeg), idempotencyKey: key)
            } else {
                let request = p.chatId.map { SendWhatsAppRequest(chatId: $0, text: p.text) } ?? SendWhatsAppRequest(to: p.to ?? "", text: p.text)
                r = try await api.sendWhatsApp(request, idempotencyKey: key)
            }
            // Dropped meanwhile (sign-out, another account): not this session's to settle.
            guard session == sessionGeneration, isPending(key) else { return }
            resolve(key, with: r.message, sameStore: gen == generation)
            log("whatsapp send answered key=\(key) status=\(r.message.statusValue.rawValue)")
        } catch let e as APIError {
            guard session == sessionGeneration, isPending(key) else { return }
            if e.httpStatus == 401 {
                drop(key)
                onUnauthorized()
            } else if e.code == "device_disabled" {
                // Access can be revoked after the server dispatched the send.
                suspend()
            } else if WhatsAppText.provesNotSent(e) {
                var why = WhatsAppText.reason(e)
                if p.photo, e.httpStatus == 404, let chatId = p.chatId, chats[chatId] != nil {
                    // Link holds the chat but not the route: a server without photos.
                    photosUnsupported = true
                    why = WhatsAppText.photosUnsupported
                } else if p.photo, e.httpStatus == 413 {
                    why = WhatsAppText.photoTooBig
                }
                update(key) { $0.state = .notSent(why) }
                log("whatsapp send refused key=\(key) code=\(WhatsAppText.logCode(e))")
            } else {
                update(key) { $0.state = .unsure }
                log("whatsapp send unsure key=\(key) code=\(WhatsAppText.logCode(e))")
            }
            if ["whatsapp_paused", "whatsapp_cannot_send", "whatsapp_not_linked"].contains(e.code) { spawn { await self.reloadStatus() } }
            if e.code == "whatsapp_resync_required" { catchUp() }
        } catch is CancellationError {
            // The app ended the task (sign-out): what is left is in doubt.
            update(key) { $0.state = .unsure }
        } catch {
            guard session == sessionGeneration, isPending(key) else { return }
            update(key) { $0.state = .unsure }
            if error.isPinMismatch { suspend() }
            log("whatsapp send unsure key=\(key) (no answer)")
        }
    }

    /// A bubble's button: `id` is a message id or `pending:<key>`.
    public func perform(_ action: WhatsAppBubbleAction, on id: String) {
        if id.hasPrefix(WhatsAppText.pendingPrefix) {
            let key = String(id.dropFirst(WhatsAppText.pendingPrefix.count))
            guard let p = pending.first(where: { $0.key == key }) else { return }
            switch (action, p.state) {
            case (.checkNow, .unsure) where !p.expired:
                update(key) { $0.state = .checking; $0.note = nil }
                spawn { await self.lookUp(key) }
            case (.sendAgain, .notSent):
                sendAgain(p)
            case (.discard, .notSent):
                drop(key)
            case (.discard, .unsure) where p.expired:
                // Too old to ask about: off this phone, never sent again.
                drop(key)
            default:
                break
            }
            return
        }
        guard let chatId = (messages.first { $0.value[id] != nil })?.key, let m = messages[chatId]?[id] else { return }
        switch (action, m.statusValue) {
        case (.checkNow, .uncertain):
            guard !checking.contains(id), let api = api() else { return }
            checking.insert(id)
            notes[id] = nil
            changed()
            let gen = generation
            spawn {
                do {
                    let fresh = try await api.whatsappMessage(id)
                    guard gen == self.generation else { return }
                    self.checking.remove(id)
                    self.merge([fresh], into: chatId)
                    if fresh.statusValue == .uncertain { self.notes[id] = "Still not sure. Link checks again when WhatsApp answers." }
                    self.changed()
                } catch {
                    guard gen == self.generation else { return }
                    self.checking.remove(id)
                    self.notes[id] = WhatsAppText.unreachable
                    self.failed(error, what: "message status")
                }
            }
        default:
            break
        }
    }

    /// Send again after "Not sent": a new message with a new key, by the person's own tap,
    /// only while it can go, to the same chat or number. The old bubble goes only once the
    /// new send is kept.
    private func sendAgain(_ p: WhatsAppPending) {
        if let why = WhatsAppText.banner(connection) {
            update(p.key) { $0.note = why }
            return
        }
        if let chatId = p.chatId, let chat = chats[chatId], !chat.canSend {
            update(p.key) { $0.note = WhatsAppText.cantSendHere }
            return
        }
        if p.chatId == nil, let to = p.to {
            guard case .onWhatsApp? = lookups[to] else {
                lookUpNumber(to)
                update(p.key) { $0.note = WhatsAppText.checkFirst }
                return
            }
        }
        var photo: Data?
        if p.photo {
            guard let held = pendingPhotos[p.key], p.chatId != nil else {
                update(p.key) { $0.note = WhatsAppText.photoNotKept }
                return
            }
            guard !photosUnsupported else {
                update(p.key) { $0.note = WhatsAppText.photosUnsupported }
                return
            }
            photo = held
        }
        switch start(chatId: p.chatId, to: p.to, text: p.text, photo: photo) {
        case .started:
            drop(p.key)
        case .problem(let why), .unavailable(let why):
            update(p.key) { $0.note = why }
        }
    }

    /// Asks Link what became of a send in doubt. Never sends. `404 not_found` is taken as
    /// "never sent" only while Link's status (read, not just remembered) has WhatsApp linked to
    /// the very account and enrollment the send went from, within the key's time; anything
    /// else leaves it in doubt. Keys too old aren't asked about at all.
    private func lookUp(_ key: String) async {
        guard let p = pending.first(where: { $0.key == key }) else { return }
        let session = sessionGeneration
        guard !suspended, !absent, p.deviceId == selfDeviceId() else {
            update(key) { $0.state = .unsure }
            return
        }
        guard WhatsAppText.checkable(startedAt: p.startedAt, now: now()) else {
            markExpired(key)
            return
        }
        guard let api = api() else {
            update(key) { $0.state = .unsure; $0.note = WhatsAppText.unreachable }
            return
        }
        let gen = generation
        let fenceable = mayFence(p)
        do {
            let m = try await api.whatsappSend(key: key)
            guard session == sessionGeneration, isPending(key) else { return }
            resolve(key, with: m, sameStore: gen == generation)
        } catch let e as APIError {
            guard session == sessionGeneration, isPending(key) else { return }
            if e.httpStatus == 401 {
                onUnauthorized()
            } else if e.code == "device_disabled" {
                suspend()
            } else if e.httpStatus == 404, e.code == "not_found", fenceable, mayFence(p) {
                // An older server may answer every unknown path with not_found.
                // Confirm this server still has the same link after the lookup.
                await reloadStatus()
                guard session == sessionGeneration, mayFence(p) else {
                    update(key) { $0.state = .unsure }
                    return
                }
                update(key) { $0.state = .notSent(WhatsAppText.reason(APIError(httpStatus: 409, code: "whatsapp_send_abandoned"))); $0.note = nil }
                log("whatsapp send fenced key=\(key)")
            } else if e.code == "whatsapp_resync_required" {
                // Link no longer has its message (relinked, removed, expired): never proof.
                update(key) { $0.state = .unsure; $0.note = WhatsAppText.goneFromLink }
                catchUp()
            } else {
                update(key) { $0.state = .unsure; $0.note = "Still not sure. Try again in a moment." }
                log("whatsapp send still unsure key=\(key) code=\(WhatsAppText.logCode(e))")
                if e.code == "whatsapp_not_linked" { spawn { await self.reloadStatus() } }
            }
        } catch is CancellationError {
            update(key) { $0.state = .unsure }
        } catch {
            guard session == sessionGeneration, isPending(key) else { return }
            update(key) { $0.state = .unsure; $0.note = WhatsAppText.unreachable }
            if error.isPinMismatch { suspend() }
        }
    }

    /// A `404` for this send's key would be Link's fence: the status was read from this
    /// server and says linked, to the account the send went to, from this enrollment, and
    /// the key is still Link's to answer for.
    private func mayFence(_ p: WhatsAppPending) -> Bool {
        guard shown, !unreachable, let s = status, s.stateValue.linked else { return false }
        guard let sent = p.account, let current = s.account?.linkedAt, sent == current, account == current else { return false }
        guard let device = p.deviceId, device == selfDeviceId() else { return false }
        return WhatsAppText.checkable(startedAt: p.startedAt, now: now())
    }

    private func markExpired(_ key: String) {
        update(key) {
            $0.state = .unsure
            $0.expired = true
            $0.note = WhatsAppText.tooOldToCheck
        }
    }

    /// Sends in doubt are asked about again (never sent) on foreground and after a refresh;
    /// keys too old for Link are only marked so.
    func checkUnsure() {
        for p in pending where p.state == .unsure && !p.expired {
            guard WhatsAppText.checkable(startedAt: p.startedAt, now: now()) else {
                markExpired(p.key)
                continue
            }
            update(p.key) { $0.state = .checking }
            spawn { await self.lookUp(p.key) }
        }
    }

    /// Link answered a send: it leaves the outbox; its message joins what is held when the
    /// store is still the one it was sent to.
    private func resolve(_ key: String, with m: WhatsAppMessage, sameStore: Bool) {
        guard let p = pending.first(where: { $0.key == key }) else { return }
        if p.chatId == nil, let to = p.to, WhatsAppRules.isChatId(m.chatId) { startedChat = WhatsAppStartedChat(key: key, to: to, chatId: m.chatId) }
        let picture = pendingPhotos[key]
        pending.removeAll { $0.key == key }
        saveOutbox()
        settle(m)
        if sameStore, WhatsAppRules.isChatId(m.chatId), !removedChats.contains(m.chatId) {
            if history[m.chatId] != nil { merge([m], into: m.chatId) }
            // The picture this phone sent is the photo Link holds: no need to read it back.
            if let picture, m.hasPhoto, WhatsAppRules.isMessageId(m.messageId), !removedMessages.contains(m.messageId) { keepPhoto(picture, for: m.messageId) }
            if var chat = chats[m.chatId], chat.lastMessage.map({ $0.createdAt <= m.createdAt }) ?? true {
                chat.lastMessage = m
                chat.lastActivityAt = max(chat.lastActivityAt, m.createdAt)
                chats[m.chatId] = chat
            }
        }
        if !sameStore || chats[m.chatId] == nil { catchUp() }
        changed()
    }

    /// New message went to the chat `startedChat` named.
    public func startedChatShown() { startedChat = nil }

    private func settle(_ m: WhatsAppMessage) {
        if m.statusValue != .uncertain { notes[m.messageId] = nil }
    }

    private func drop(_ key: String) {
        pending.removeAll { $0.key == key }
        saveOutbox()
        changed()
    }

    private func update(_ key: String, _ change: (inout WhatsAppPending) -> Void) {
        guard let i = pending.firstIndex(where: { $0.key == key }) else { return }
        let before = pending[i]
        change(&pending[i])
        // The outbox holds sends not refused; only that changes what it holds.
        if Self.kept(before) != Self.kept(pending[i]) { saveOutbox() }
        changed()
    }

    private static func kept(_ p: WhatsAppPending) -> Bool {
        if case .notSent = p.state { false } else { true }
    }

    /// Writes `list` (sends not refused) with the entries of other enrollments kept as they
    /// were. Throws when the outbox can't hold it.
    private func persist(_ list: [WhatsAppPending]) throws {
        guard outboxReady, let device = selfDeviceId() else { throw WhatsAppOutboxError() }
        let mine = list.filter(Self.kept).map {
            WhatsAppOutboxEntry(
                key: $0.key, chatId: $0.chatId, to: $0.to, text: $0.text, startedAt: $0.startedAt, account: $0.account, deviceId: $0.deviceId ?? device,
                photo: $0.photo ? true : nil
            )
        }
        try outbox.save(outboxKept + mine)
    }

    /// After a change of what is pending. A failure leaves the file as it was: a settled send
    /// still in it is asked about once more at the next launch, which never sends.
    private func saveOutbox() {
        // A picture stays only while its send is pending.
        let keys = Set(pending.map(\.key))
        pendingPhotos = pendingPhotos.filter { keys.contains($0.key) }
        guard outboxReady else { return }
        do {
            try persist(pending)
        } catch {
            log("whatsapp outbox not written")
        }
    }

    /// At launch, after the first unlock and after an enrollment: sends that were on their
    /// way when Link stopped are in doubt, never sent again; they're asked about once the
    /// status is known. A file that can't be read now stays as it is, and nothing new is
    /// sent until it reads.
    public func reloadOutbox() {
        guard let device = selfDeviceId() else { return }
        switch outbox.load() {
        case .unreadable:
            outboxReady = false
            log("whatsapp outbox can't be read yet")
        case .entries(let all):
            let known = Set(pending.map(\.key))
            let t = now()
            var kept: [WhatsAppOutboxEntry] = []
            for e in all {
                guard e.deviceId == device, WhatsAppText.validKey(e.key) else {
                    kept.append(e)
                    continue
                }
                guard !known.contains(e.key) else { continue }
                // Sent with an earlier link: Link can't answer for it in this one.
                if let account, let sent = e.account, sent != account { continue }
                let expired = !WhatsAppText.checkable(startedAt: e.startedAt, now: t)
                pending.append(WhatsAppPending(
                    key: e.key, chatId: e.chatId, to: e.to, text: e.text, startedAt: e.startedAt, account: e.account, deviceId: device,
                    state: .unsure, note: expired ? WhatsAppText.tooOldToCheck : nil, expired: expired, photo: e.photo == true
                ))
            }
            outboxKept = kept
            outboxReady = true
            changed()
        }
    }

    // MARK: Search and lookup

    /// Search's words: Link searches its WhatsApp after a short pause; the query is in a body.
    public func setQuery(_ q: String) {
        guard q != query else { return }
        query = q
        runSearch()
    }

    private func runSearch() {
        searchGeneration += 1
        let gen = searchGeneration
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, canRead, let api = api() else {
            hits = []
            searching = false
            searchError = nil
            return
        }
        searching = true
        spawn {
            await self.wait(0.3)
            guard gen == self.searchGeneration else { return }
            do {
                let r = try await api.whatsappSearch(WhatsAppSearchRequest(query: trimmed))
                guard gen == self.searchGeneration else { return }
                self.hits = r.hits.filter { hit in
                    WhatsAppRules.isChatId(hit.chat.chatId) && !self.removedChats.contains(hit.chat.chatId)
                        && hit.message.map { !self.removedMessages.contains($0.messageId) && $0.revoked != true } ?? true
                }
                self.searching = false
                self.searchError = nil
            } catch {
                guard gen == self.searchGeneration else { return }
                self.hits = []
                self.searching = false
                self.searchError = WhatsAppText.unreachable
                self.failed(error, what: "search")
            }
        }
    }

    /// Search's rows, each in its WhatsApp lane: chats first — those whose number has a name
    /// in this phone's contacts that matches (worked out here, never sent to Link), then
    /// Link's — then the messages that matched, several per chat if need be.
    public func searchRows(names: ContactNames, calendar: SMSCalendar) -> [WhatsAppChatRow] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return [] }
        var seen = Set<String>()
        var rows: [WhatsAppChatRow] = []
        func add(_ hitChat: WhatsAppChat, _ message: WhatsAppMessage?) {
            guard !removedChats.contains(hitChat.chatId) else { return }
            if let message, removedMessages.contains(message.messageId) { return }
            var chat = newer(hitChat, than: chats[hitChat.chatId])
            if let message { chat.lastMessage = message }
            let id = chat.chatId + (message.map { ":" + $0.messageId } ?? "")
            guard seen.insert(id).inserted else { return }
            guard var row = WhatsAppText.rows([chat], pending: [], typing: [:], names: names, calendar: calendar).first else { return }
            row.id = id
            if message != nil { row.unread = 0 }
            row.match = q
            rows.append(row)
        }
        let local = chats.values.filter { chat in
            guard chat.kindValue == .direct, let phone = chat.phone, let name = names.match(phone)?.name else { return false }
            return ContactSearch.find(q, name: name, number: nil)
        }
        for chat in local.sorted(by: { $0.lastActivityAt > $1.lastActivityAt }) { add(chat, nil) }
        for hit in hits where hit.message == nil { add(hit.chat, nil) }
        for hit in hits { if let m = hit.message { add(hit.chat, m) } }
        return rows
    }

    /// Hits whose message the feed changed: the newer copy, or none once it's deleted or no
    /// longer has the words.
    private func refreshHits(with list: [WhatsAppMessage]) {
        guard !hits.isEmpty else { return }
        var byId: [String: WhatsAppMessage] = [:]
        for m in list where (byId[m.messageId]?.version ?? -1) < m.version { byId[m.messageId] = m }
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        hits = hits.compactMap { hit in
            guard let m = hit.message, let fresh = byId[m.messageId], fresh.version > m.version else { return hit }
            guard fresh.revoked != true, let text = fresh.text, q.isEmpty || text.range(of: q, options: [.caseInsensitive, .diacriticInsensitive]) != nil else {
                return nil
            }
            var h = hit
            h.message = fresh
            return h
        }
    }

    /// Is this number on WhatsApp: once per number, only when the person typed or picked it.
    public func lookUpNumber(_ raw: String) {
        guard let to = WhatsAppRules.normalizeNumber(raw) else { return }
        if let known = lookups[to], known != .failed(WhatsAppText.lookupFailed) { return }
        if let chat = directChat(forPeer: to) {
            lookups[to] = .onWhatsApp(chatId: chat.chatId)
            changed()
            return
        }
        guard connection.canSend, let api = api() else { return }
        lookups[to] = .checking
        changed()
        let session = sessionGeneration
        let gen = generation
        spawn {
            do {
                let r = try await api.whatsappLookup(to)
                guard session == self.sessionGeneration else { return }
                // Only a direct chat with this very number, from the store as it is now.
                var chatId: String?
                if let chat = r.chat, WhatsAppRules.isChatId(chat.chatId), chat.kindValue == .direct, chat.phone == nil || chat.phone == to,
                   gen == self.generation, !self.removedChats.contains(chat.chatId)
                {
                    self.chats[chat.chatId] = self.newer(chat, than: self.chats[chat.chatId])
                    chatId = chat.chatId
                }
                self.lookups[to] = r.onWhatsApp ? .onWhatsApp(chatId: chatId) : .notOnWhatsApp
                self.changed()
            } catch {
                guard session == self.sessionGeneration else { return }
                self.lookups[to] = .failed(WhatsAppText.lookupFailed)
                self.failed(error, what: "number lookup")
            }
        }
    }

    public func lookup(_ raw: String) -> WhatsAppLookup? { WhatsAppRules.normalizeNumber(raw).flatMap { lookups[$0] } }

    /// Sends by number to a person Link had no chat with, until Link answers them: New message
    /// and the number's own row in the lane show them (in doubt too), so none is out of sight.
    public func newSends(to raw: String) -> [WhatsAppPending] {
        guard let to = WhatsAppRules.normalizeNumber(raw) else { return [] }
        return pending.filter { $0.chatId == nil && $0.to == to }
    }

    // MARK: Managing the link

    /// The phone's own check before a change. Passed: true; it holds until the app leaves the
    /// screen or the phone locks.
    public func unlock() async -> Bool {
        if unlocked { return true }
        guard !checkingOwner, !resuming else { return false }
        checkingOwner = true
        lockMessage = nil
        let gen = accessGeneration
        let answer = await ownerCheck(WhatsAppText.checkReason)
        guard gen == accessGeneration else { return false }
        checkingOwner = false
        guard answer == .passed else {
            lockMessage = Self.checkMessage(answer)
            return false
        }
        unlocked = true
        return true
    }

    /// What a check that didn't pass says (nothing when the person cancelled it).
    static func checkMessage(_ answer: OwnerCheck) -> String? {
        PhonesRules.message(answer).map { $0 == PhonesRules.setScreenLock ? WhatsAppText.setScreenLock : $0 }
    }

    /// Access ends (background, the phone locks, the screen left, the session's end): the QR
    /// code and a pending confirmation go, the check comes again, and a change on its way no
    /// longer holds the screen.
    public func lock() {
        accessGeneration += 1
        linkGeneration += 1
        manageToken += 1
        unlocked = false
        checkingOwner = false
        linkCode = nil
        linking = false
        linkStartedAt = nil
        unlinkAsked = false
        busy = false
        // A Resume from Messages or a chat ends too: its check, if still up, does nothing.
        resumeRound += 1
        resuming = false
    }

    public func setPaused(_ paused: Bool) { change(WhatsAppSettingsPatch(paused: paused)) }

    public func setReadReceipts(_ on: Bool) { change(WhatsAppSettingsPatch(readReceipts: on)) }

    /// A settings change (Settings › WhatsApp): only while Link reports a link (paused included),
    /// after the check, for the same account it was asked for.
    private func change(_ patch: WhatsAppSettingsPatch) {
        guard !busy, !checkingOwner, !resuming, status?.stateValue.linked == true else { return }
        let session = sessionGeneration
        let access = accessGeneration
        let asked = account
        spawn {
            guard access == self.accessGeneration, await self.unlock(), session == self.sessionGeneration, !self.busy, self.account == asked,
                  self.status?.stateValue.linked == true, let api = self.api() else { return }
            let token = self.manageToken
            self.busy = true
            self.error = nil
            do {
                let s = try await api.whatsappSettings(patch)
                if session == self.sessionGeneration { self.apply(status: s) }
                guard token == self.manageToken else { return }
                self.busy = false
                if patch.paused == false { self.catchUp() }
            } catch {
                guard session == self.sessionGeneration else { return }
                self.failed(error, what: "settings")
                guard token == self.manageToken else { return }
                self.busy = false
                self.error = Self.manageError(error)
            }
        }
    }

    /// Resume from Messages or a chat: the phone's own check every time, for this one change
    /// only — it unlocks nothing, so Settings asks again — then `paused: false`. It acts only if,
    /// when the check answers, nothing ended access meanwhile (the background, the phone
    /// locking, the session's end, `endResume`, `lock`), `still()` holds (the lane or chat it
    /// was tapped on is still in front), and the same account is still paused. Why it didn't
    /// resume is `resumeNote`.
    public func resume(still: @escaping @MainActor () -> Bool = { true }) {
        guard status?.stateValue == .paused, !resuming, !busy, !checkingOwner, still() else { return }
        resumeRound += 1
        let round = resumeRound
        let session = sessionGeneration
        let access = accessGeneration
        let asked = account
        resuming = true
        resumeNote = nil
        spawn {
            let answer = await self.ownerCheck(WhatsAppText.checkReason)
            guard round == self.resumeRound, access == self.accessGeneration, session == self.sessionGeneration else { return }
            guard answer == .passed else {
                self.resuming = false
                self.resumeNote = Self.checkMessage(answer)
                return
            }
            guard still(), self.account == asked, self.status?.stateValue == .paused, !self.busy, let api = self.api() else {
                self.resuming = false
                return
            }
            self.log("whatsapp resume asked from messages")
            do {
                let s = try await api.whatsappSettings(WhatsAppSettingsPatch(paused: false))
                guard session == self.sessionGeneration else { return }
                self.apply(status: s)
                self.catchUp()
                guard round == self.resumeRound else { return }
                self.resuming = false
            } catch {
                guard session == self.sessionGeneration else { return }
                self.failed(error, what: "settings")
                guard round == self.resumeRound else { return }
                self.resuming = false
                self.resumeNote = Self.manageError(error)
            }
        }
    }

    /// The lane or chat a Resume was tapped on left the screen: a check or answer still on
    /// its way does nothing more there, and its line goes.
    public func endResume() {
        resumeRound += 1
        resuming = false
        resumeNote = nil
    }

    /// Link WhatsApp: after the check, the QR code, renewed shortly before it runs out while
    /// the screen shows it, for a few minutes at most.
    public func startLinking() {
        guard !linking, !checkingOwner, !resuming, canLink else { return }
        let session = sessionGeneration
        let access = accessGeneration
        let link = linkGeneration
        spawn {
            guard access == self.accessGeneration, link == self.linkGeneration, await self.unlock(),
                  session == self.sessionGeneration, link == self.linkGeneration, self.canLink else { return }
            self.linkGeneration += 1
            self.linking = true
            self.error = nil
            self.linkStartedAt = self.now()
            await self.renewCode(self.linkGeneration)
        }
    }

    private func renewCode(_ lg: Int) async {
        guard lg == linkGeneration, let api = api() else { return }
        do {
            let code = try await api.whatsappLink()
            guard lg == linkGeneration, unlocked else { return }
            linkCode = code
            let expires = Timestamp.parse(code.expiresAt) ?? now().addingTimeInterval(20)
            let left = max(1, expires.timeIntervalSince(now()) - 4)
            spawn {
                await self.wait(left)
                guard lg == self.linkGeneration, self.linking else { return }
                if let started = self.linkStartedAt, self.now().timeIntervalSince(started) > Self.linkFor {
                    self.cancelLinking()
                    self.error = "The code expired. Tap \(WhatsAppText.linkWhatsApp) to try again."
                    return
                }
                await self.reloadStatus()
                guard lg == self.linkGeneration else { return }
                guard !self.unreachable, self.status?.stateValue.canLink == true else {
                    self.cancelLinking()
                    self.error = WhatsAppText.unreachable
                    return
                }
                await self.renewCode(lg)
            }
        } catch {
            guard lg == linkGeneration else { return }
            linking = false
            linkCode = nil
            self.error = Self.manageError(error)
            failed(error, what: "link")
            if let e = error as? APIError, e.code == "whatsapp_already_linked" {
                // Refused while Link reports another account: Link holds that account's link
                // (contract 4.20, "a mismatch in storage needs operator review"), so linking
                // can't work until it changes. The screen's own words say so: no second line.
                if status?.stateValue == .accountMismatch {
                    mismatchHeld = true
                    self.error = nil
                    changed()
                }
                spawn { await self.reloadStatus() }
            }
        }
    }

    public func cancelLinking() {
        linkGeneration += 1
        linking = false
        linkCode = nil
        linkStartedAt = nil
    }

    /// Unlink this device: the check, then the confirmation.
    public func askUnlink() {
        guard !checkingOwner, !resuming, status?.stateValue.canUnlink == true else { return }
        let session = sessionGeneration
        let access = accessGeneration
        spawn {
            guard access == self.accessGeneration, await self.unlock(), session == self.sessionGeneration,
                  self.status?.stateValue.canUnlink == true else { return }
            self.unlinkAsked = true
        }
    }

    public func dismissUnlink() { unlinkAsked = false }

    /// Confirmed: Link logs its device out of WhatsApp and drops its whole store; so does
    /// this phone.
    public func confirmUnlink() {
        guard unlinkAsked, unlocked, !busy, status?.stateValue.canUnlink == true, let api = api() else { return }
        unlinkAsked = false
        busy = true
        error = nil
        let session = sessionGeneration
        let token = manageToken
        spawn {
            guard token == self.manageToken, session == self.sessionGeneration else { return }
            do {
                let r = try await api.whatsappUnlink()
                guard session == self.sessionGeneration else { return }
                self.endSession(keepOutbox: false)
                self.apply(status: r.status)
                self.toast = r.remoteRemoved ? WhatsAppText.unlinked : WhatsAppText.unlinkedCheckPrimary
                self.log("whatsapp unlinked (remote removed: \(r.remoteRemoved))")
            } catch {
                guard session == self.sessionGeneration else { return }
                self.failed(error, what: "unlink")
                guard token == self.manageToken else { return }
                self.busy = false
                self.error = Self.manageError(error)
            }
        }
    }

    public func toastShown() { toast = nil }
    public func clearError() { error = nil }

    static func manageError(_ error: Error) -> String {
        guard let e = error as? APIError else { return WhatsAppText.unreachable }
        switch e.code {
        case "home_lan_only": return PhonesRules.homeOnly
        case "rate_limited": return "Too many tries. Wait a few minutes, then try again."
        case "whatsapp_unavailable": return "WhatsApp isn’t running on Link right now. Try again later."
        case "whatsapp_already_linked": return "WhatsApp is already linked."
        case "whatsapp_not_linked": return "WhatsApp isn’t linked."
        default: return "Link couldn’t do that. Try again."
        }
    }

    // MARK: Holding

    private func newer(_ c: WhatsAppChat, than old: WhatsAppChat?) -> WhatsAppChat {
        guard let old, old.version > c.version else { return c }
        return old
    }

    private func merge(_ list: [WhatsAppMessage], into chatId: String) {
        var held = messages[chatId] ?? [:]
        for m in list where m.chatId == chatId && WhatsAppRules.isMessageId(m.messageId) && !removedMessages.contains(m.messageId) {
            if let old = held[m.messageId], old.version > m.version { continue }
            held[m.messageId] = m
            // Deleted, or Link no longer has its photo: what was read of it goes.
            if !m.hasPhoto { dropPhotos([m.messageId]) }
            settle(m)
            if m.statusValue != .uncertain { checking.remove(m.messageId) }
        }
        messages[chatId] = held
    }

    private func remove(chats ids: [String]) {
        for id in ids {
            dropPhotos(Array((messages[id] ?? [:]).keys))
            suggestions[id] = nil
            suggestionAsked[id] = nil
            chats[id] = nil
            messages[id] = nil
            history[id] = nil
            typing[id] = nil
            drafts[id] = nil
            readThrough[id] = nil
            if removedChats.count >= Self.maxRemoved { removedChats.removeAll() }
            removedChats.insert(id)
            gone.insert(id)
        }
        let gone = Set(ids)
        hits.removeAll { gone.contains($0.chat.chatId) }
        changed()
    }

    private func remove(messages ids: [String]) {
        let gone = Set(ids)
        if removedMessages.count + gone.count > Self.maxRemoved { removedMessages.removeAll() }
        removedMessages.formUnion(gone)
        dropPhotos(gone)
        for (chatId, held) in messages where held.keys.contains(where: gone.contains) {
            messages[chatId] = held.filter { !gone.contains($0.key) }
        }
        for (id, chat) in chats where chat.lastMessage.map({ gone.contains($0.messageId) }) == true {
            var c = chat
            c.lastMessage = nil
            chats[id] = c
        }
        hits.removeAll { $0.message.map { gone.contains($0.messageId) } == true }
        changed()
    }

    /// What was read of the store goes (a resync, a new store, the session's end): chats,
    /// messages, typing, search hits, the cursor and late answers about them. Drafts, sends,
    /// lookups and the chat on screen stay for the store read again.
    private func resetStore() {
        generation += 1
        // A catch-up on its way ends at its next answer (another generation).
        catchUpAgain = false
        chats = [:]
        chatsLoaded = false
        chatsLoading = false
        chatsNextBefore = nil
        messages = [:]
        history = [:]
        typing = [:]
        checking = []
        notes = [:]
        reading = []
        readThrough = [:]
        photos = [:]
        photoOrder = []
        suggestions = [:]
        suggestionAsked = [:]
        suggestionGeneration += 1
        removedChats = []
        removedMessages = []
        hits = []
        searching = false
        searchError = nil
        searchGeneration += 1
        searchStale = !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        cursor = nil
        epoch = nil
        changed()
    }

    /// Link's store is new (relinked, or started anew): its ids are new, so drafts, lookups and
    /// the chat on screen belong to nothing any more. The screen says the chat is gone.
    private func newStore() {
        log("whatsapp store is new; dropping what was read")
        resetStore()
        drafts = [:]
        lookups = [:]
        typingSentAt = [:]
        startedChat = nil
        if let open = openChatId { gone.insert(open) }
        openChatId = nil
    }

    /// The session ends (another account, unlink, the link lost, this phone disabled, a server
    /// without WhatsApp, sign-out): everything read, typed, searched and looked up goes, access
    /// ends and the screens are told (`session`). Sends in doubt stay only with `keepOutbox`.
    private func endSession(keepOutbox: Bool) {
        resetStore()
        sessionGeneration += 1
        session &+= 1
        drafts = [:]
        lookups = [:]
        typingSentAt = [:]
        openChatId = nil
        startedChat = nil
        gone = []
        lastEpoch = nil
        query = ""
        searchStale = false
        mismatchHeld = false
        resumeNote = nil
        if keepOutbox {
            // In-flight requests can no longer settle this session. A later
            // refresh can check the same key without ever sending again.
            for i in pending.indices where Self.kept(pending[i]) {
                pending[i].state = .unsure
            }
        } else {
            pending = []
            pendingPhotos = [:]
            photoChain = [:]
            // A file not readable yet (before the first unlock) stays: what it holds is of
            // an earlier link and is dropped once it reads.
            if outboxReady { outbox.clear() }
            outboxKept = []
            account = nil
        }
        lock()
        changed()
    }

    /// This phone may not use Link's answers now (disabled, or the server's key isn't the
    /// enrolled one): WhatsApp hides and nothing read stays. Sends in doubt stay, to be asked
    /// about once Link answers again.
    public func suspend() {
        guard !suspended || status != nil || !chats.isEmpty else { return }
        log("whatsapp hidden: this phone can't use Link's answers now")
        endSession(keepOutbox: true)
        suspended = true
        status = nil
        unreachable = false
        changed()
    }

    /// Sign-out: nothing of WhatsApp stays on the phone.
    public func clear() {
        endSession(keepOutbox: false)
        outbox.clear()
        for t in tasks.values { t.cancel() }
        tasks = [:]
        status = nil
        absent = false
        suspended = false
        unreachable = false
        busy = false
        error = nil
        toast = nil
        lockMessage = nil
        smartReplies = false
        repliesAskAgain = false
        photosUnsupported = false
        suggestionsUnsupported = false
        // The outbox is erased: nothing to read back.
        outboxReady = true
    }

    private func failed(_ error: Error, what: String) {
        if (error as? APIError)?.httpStatus == 401 {
            onUnauthorized()
            return
        }
        if let e = error as? APIError {
            log("whatsapp \(what) not read: \(WhatsAppText.logCode(e))")
            if e.code == "device_disabled" {
                suspend()
                return
            }
            if e.code == "whatsapp_not_linked" { spawn { await self.reloadStatus() } }
        } else if error.isPinMismatch {
            suspend()
            return
        } else if !(error is CancellationError) {
            log("whatsapp \(what) not read (no answer)")
        }
        changed()
    }

    // MARK: Tasks

    @discardableResult
    private func spawn(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            await work()
            self?.tasks[id] = nil
        }
        tasks[id] = task
        return task
    }

    /// Waits for every request started here (tests).
    public func settle() async {
        for _ in 0..<200 {
            for _ in 0..<20 { await Task.yield() }
            var waiting = Array(tasks.values)
            if let catchUpTask { waiting.append(catchUpTask) }
            if let statusTask { waiting.append(statusTask) }
            if waiting.isEmpty { return }
            for t in waiting { await t.value }
        }
    }
}
