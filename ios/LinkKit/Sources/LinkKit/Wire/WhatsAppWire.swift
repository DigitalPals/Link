import Foundation

// Wire types of WhatsApp on Link (docs/call-service-api.md 4.20, server/callsvc/contract/whatsapp.go;
// fixtures whatsapp_*.json). Enumerations travel as strings and are read through the typed
// accessors, so a value added later degrades safely: an unknown state reads as `.unavailable`,
// an unknown kind as `.other` and an unknown status as `.uncertain` (never as delivered or
// failed). Optional fields are nil when absent, so a value encodes back to exactly the fixture.
// No description prints a text, a name, a number or a QR code: they are shown, never logged.

/// Link's linked device (contract.WhatsAppState).
public enum WhatsAppState: String, Sendable, CaseIterable {
    case unavailable, unlinked, linking
    case accountMismatch = "account_mismatch"
    case loggedOut = "logged_out"
    case connecting, connected, disconnected, blocked, paused

    /// Link holds a session: connecting, connected, disconnected, blocked or paused.
    public var linked: Bool { [.connecting, .connected, .disconnected, .blocked, .paused].contains(self) }
    /// A phone at home may ask for a QR code.
    public var canLink: Bool { [.unlinked, .linking, .accountMismatch, .loggedOut].contains(self) }
    /// Unlink acts: linked, or what is left of a session WhatsApp removed.
    public var canUnlink: Bool { linked || self == .loggedOut }
    /// Only linked accounts can read history, including while paused.
    public var canRead: Bool { linked }
}

public enum WhatsAppChatKind: String, Sendable, CaseIterable { case direct, group, unknown }

/// Link shows text, photos Link holds (`photo_available`, fetched one at a time and kept in
/// memory only) and a placeholder for everything else.
public enum WhatsAppMessageKind: String, Sendable, CaseIterable {
    case text, photo, video, voice, audio, document, sticker, location, contact, poll, other
}

/// Outbound moves only forward; failed means never sent, uncertain means it may have arrived.
public enum WhatsAppMessageStatus: String, Sendable, CaseIterable {
    case received, queued, sending, sent, delivered, read, failed, uncertain

    /// WhatsApp's server accepted it: one tick or more.
    public var acknowledged: Bool { self == .sent || self == .delivered || self == .read }
}

public enum WhatsAppFailure: String, Sendable, CaseIterable {
    case paused, unlinked
    case offlineTooLong = "offline_too_long"
    case rejected, unknown
}

public enum WhatsAppOrigin: String, Sendable, CaseIterable {
    case link, primary
    case linkedDevice = "linked_device"
    case unknown
}

public enum WhatsAppTypingState: String, Sendable, CaseIterable { case typing, recording, stopped, unknown }

public enum WhatsAppEventKind: String, Sendable, CaseIterable { case status, chat, message, removed, typing, unknown }

public struct WhatsAppLimits: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case maxTextChars = "max_text_chars"
    }

    public var maxTextChars: Int

    public init(maxTextChars: Int = WhatsAppRules.maxTextChars) {
        self.maxTextChars = maxTextChars
    }
}

public struct WhatsAppAccount: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case numberRedacted = "number_redacted"
        case linkedAt = "linked_at"
        case shownAs = "shown_as"
    }

    /// As the server redacts it (+31*******78); the full number never reaches the app.
    public var numberRedacted: String
    public var linkedAt: String
    /// How the primary lists Link under Linked devices ("Link server").
    public var shownAs: String?

    public init(numberRedacted: String, linkedAt: String, shownAs: String? = nil) {
        self.numberRedacted = numberRedacted
        self.linkedAt = linkedAt
        self.shownAs = shownAs
    }
}

/// `GET /v1/whatsapp/status`, the answer to `PATCH /v1/whatsapp/settings`, and a status event.
public struct WhatsAppStatus: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case state
        case readReceipts = "read_receipts"
        case syncing, account
        case lastConnectedAt = "last_connected_at"
        case historySince = "history_since"
        case unreadChats = "unread_chats"
        case unreadMessages = "unread_messages"
        case limits
    }

    public var state: String
    public var readReceipts: Bool
    /// Connected and still catching up: never say "up to date" while true.
    public var syncing: Bool?
    public var account: WhatsAppAccount?
    public var lastConnectedAt: String?
    /// Link holds no messages from before this: older ones are only on the primary.
    public var historySince: String?
    public var unreadChats: Int
    /// The WhatsApp badge (muted chats left out), apart from the SMS badge.
    public var unreadMessages: Int
    public var limits: WhatsAppLimits

    public init(
        state: String, readReceipts: Bool, syncing: Bool? = nil, account: WhatsAppAccount? = nil, lastConnectedAt: String? = nil,
        historySince: String? = nil, unreadChats: Int = 0, unreadMessages: Int = 0, limits: WhatsAppLimits = WhatsAppLimits()
    ) {
        self.state = state
        self.readReceipts = readReceipts
        self.syncing = syncing
        self.account = account
        self.lastConnectedAt = lastConnectedAt
        self.historySince = historySince
        self.unreadChats = unreadChats
        self.unreadMessages = unreadMessages
        self.limits = limits
    }

    public var stateValue: WhatsAppState { wire(state, WhatsAppState.unavailable) }
}

/// `PATCH /v1/whatsapp/settings`: at least one field.
public struct WhatsAppSettingsPatch: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case paused
        case readReceipts = "read_receipts"
    }

    public var paused: Bool?
    public var readReceipts: Bool?

    public init(paused: Bool? = nil, readReceipts: Bool? = nil) {
        self.paused = paused
        self.readReceipts = readReceipts
    }
}

/// The 200 answer to `POST /v1/whatsapp/link`: draw `code` as a QR code; ask again before
/// `expiresAt`.
public struct WhatsAppLinkCode: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case code
        case expiresAt = "expires_at"
    }

    public var code: String
    public var expiresAt: String

    public init(code: String, expiresAt: String) {
        self.code = code
        self.expiresAt = expiresAt
    }
}

extension WhatsAppLinkCode: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the code, even in a debugger or a stray `print`.
    public var description: String { "WhatsAppLinkCode(expiresAt: \(expiresAt))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["expiresAt": expiresAt]) }
}

/// `POST /v1/whatsapp/unlink`, sent only after the person confirmed.
public struct WhatsAppUnlinkRequest: Codable, Sendable, Equatable {
    public static let confirmation = "unlink"

    public var confirm: String

    public init(confirm: String = WhatsAppUnlinkRequest.confirmation) {
        self.confirm = confirm
    }
}

public struct WhatsAppUnlinkResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case status
        case remoteRemoved = "remote_removed"
    }

    public var status: WhatsAppStatus
    /// False: ask the person to remove Link under Linked devices on the primary too.
    public var remoteRemoved: Bool

    public init(status: WhatsAppStatus, remoteRemoved: Bool) {
        self.status = status
        self.remoteRemoved = remoteRemoved
    }
}

/// Who wrote an inbound group message.
public struct WhatsAppSender: Codable, Sendable, Equatable {
    public var name: String?
    public var phone: String?

    public init(name: String? = nil, phone: String? = nil) {
        self.name = name
        self.phone = phone
    }
}

extension WhatsAppSender: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "WhatsAppSender(name: \(name != nil), phone: \(phone != nil))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["name": name != nil, "phone": phone != nil]) }
}

public struct WhatsAppMessage: Codable, Sendable, Equatable, Identifiable {
    enum CodingKeys: String, CodingKey {
        case messageId = "message_id"
        case chatId = "chat_id"
        case version, direction, kind, text, truncated
        case createdSeq = "created_seq"
        case durationS = "duration_s"
        case sender, status, failure, origin
        case sentBy = "sent_by"
        case createdAt = "created_at"
        case sentAt = "sent_at"
        case editedAt = "edited_at"
        case revoked
        case photoAvailable = "photo_available"
    }

    public var messageId: String
    public var chatId: String
    /// Of two copies keep the higher.
    public var version: Int64
    public var direction: String
    public var kind: String
    /// A text or a caption; nil for media without one and for a revoked message.
    public var text: String?
    public var truncated: Bool?
    public var durationS: Int?
    public var sender: WhatsAppSender?
    public var status: String
    public var failure: String?
    public var origin: String?
    public var sentBy: HandledBy?
    public var createdAt: String
    public var sentAt: String?
    public var editedAt: String?
    public var revoked: Bool?
    public var createdSeq: Int64?
    /// Link can fetch this photo (`GET /v1/whatsapp/messages/{id}/photo`). Absent from an
    /// older server, for placeholders, view-once photos and deleted messages: then the photo
    /// is only on the Fold.
    public var photoAvailable: Bool?

    var readOrder: (Date, Int64, String) {
        (Timestamp.parse(createdAt) ?? .distantPast, createdSeq ?? 0, messageId)
    }

    public init(
        messageId: String, chatId: String, version: Int64, direction: String, kind: String, text: String? = nil, truncated: Bool? = nil,
        durationS: Int? = nil, sender: WhatsAppSender? = nil, status: String, failure: String? = nil, origin: String? = nil,
        sentBy: HandledBy? = nil, createdAt: String, sentAt: String? = nil, editedAt: String? = nil, revoked: Bool? = nil,
        photoAvailable: Bool? = nil
    ) {
        self.messageId = messageId
        self.chatId = chatId
        self.version = version
        self.direction = direction
        self.kind = kind
        self.text = text
        self.truncated = truncated
        self.durationS = durationS
        self.sender = sender
        self.status = status
        self.failure = failure
        self.origin = origin
        self.sentBy = sentBy
        self.createdAt = createdAt
        self.sentAt = sentAt
        self.editedAt = editedAt
        self.revoked = revoked
        self.photoAvailable = photoAvailable
    }

    public var id: String { messageId }
    /// A photo this phone may fetch and show: Link holds it and it wasn't deleted.
    public var hasPhoto: Bool { kindValue == .photo && photoAvailable == true && revoked != true }
    public var directionValue: Direction { wire(direction, Direction.unknown) }
    public var kindValue: WhatsAppMessageKind { wire(kind, WhatsAppMessageKind.other) }
    public var statusValue: WhatsAppMessageStatus { wire(status, WhatsAppMessageStatus.uncertain) }
    public var failureValue: WhatsAppFailure? { failure.map { wire($0, WhatsAppFailure.unknown) } }
    public var originValue: WhatsAppOrigin? { origin.map { wire($0, WhatsAppOrigin.unknown) } }
}

extension WhatsAppMessage: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the text or the sender.
    public var description: String {
        "WhatsAppMessage(\(messageId), chat: \(chatId), version: \(version), \(direction), \(kind), \(status), failure: \(failure ?? "none"), text: \(text?.count ?? 0))"
    }

    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: ["messageId": messageId, "chatId": chatId, "version": version, "kind": kind, "status": status])
    }
}

public struct WhatsAppChat: Codable, Sendable, Equatable, Identifiable {
    enum CodingKeys: String, CodingKey {
        case chatId = "chat_id"
        case version, kind, name, phone, members, unread, muted
        case canSend = "can_send"
        case lastActivityAt = "last_activity_at"
        case lastMessage = "last_message"
    }

    public var chatId: String
    public var version: Int64
    public var kind: String
    /// WhatsApp's name; nil when unknown: use the phone's own contact for `phone`, or the number.
    public var name: String?
    /// A direct chat's number (E.164), for matching the phone's contacts.
    public var phone: String?
    public var members: Int?
    public var unread: Int
    public var muted: Bool?
    /// No composer unless true.
    public var canSend: Bool
    public var lastActivityAt: String
    public var lastMessage: WhatsAppMessage?

    public init(
        chatId: String, version: Int64, kind: String, name: String? = nil, phone: String? = nil, members: Int? = nil, unread: Int = 0,
        muted: Bool? = nil, canSend: Bool, lastActivityAt: String, lastMessage: WhatsAppMessage? = nil
    ) {
        self.chatId = chatId
        self.version = version
        self.kind = kind
        self.name = name
        self.phone = phone
        self.members = members
        self.unread = unread
        self.muted = muted
        self.canSend = canSend
        self.lastActivityAt = lastActivityAt
        self.lastMessage = lastMessage
    }

    public var id: String { chatId }
    public var kindValue: WhatsAppChatKind { wire(kind, WhatsAppChatKind.unknown) }
}

extension WhatsAppChat: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the name or the number.
    public var description: String {
        "WhatsAppChat(\(chatId), version: \(version), \(kind), unread: \(unread), canSend: \(canSend), last: \(lastMessage?.messageId ?? "none"))"
    }

    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["chatId": chatId, "version": version, "kind": kind, "unread": unread]) }
}

/// `GET /v1/whatsapp/chats`: follow the changes feed from `cursor`.
public struct WhatsAppChatsResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case chats
        case nextBefore = "next_before"
        case cursor
    }

    public var chats: [WhatsAppChat]
    public var nextBefore: String?
    public var cursor: String

    public init(chats: [WhatsAppChat], nextBefore: String? = nil, cursor: String) {
        self.chats = chats
        self.nextBefore = nextBefore
        self.cursor = cursor
    }
}

/// `GET /v1/whatsapp/chats/{chat_id}` and the answer to `POST .../read`.
public struct WhatsAppChatResponse: Codable, Sendable, Equatable {
    public var chat: WhatsAppChat

    public init(chat: WhatsAppChat) {
        self.chat = chat
    }
}

/// `GET /v1/whatsapp/chats/{chat_id}/messages`: `historyBefore` can fetch older messages from the Fold.
public struct WhatsAppMessagesResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case chat, messages
        case nextBefore = "next_before"
        case historyBefore = "history_before"
        case cursor
    }

    public var chat: WhatsAppChat
    public var messages: [WhatsAppMessage]
    public var nextBefore: String?
    public var historyBefore: String?
    public var cursor: String

    public init(chat: WhatsAppChat, messages: [WhatsAppMessage], nextBefore: String? = nil, historyBefore: String? = nil, cursor: String) {
        self.chat = chat
        self.messages = messages
        self.nextBefore = nextBefore
        self.historyBefore = historyBefore
        self.cursor = cursor
    }
}

/// One message: `GET .../messages/{id}`, `GET .../sends/{key}` and the answer to
/// `POST /v1/whatsapp/messages`.
public struct WhatsAppMessageResponse: Codable, Sendable, Equatable {
    public var message: WhatsAppMessage

    public init(message: WhatsAppMessage) {
        self.message = message
    }
}

/// `POST /v1/whatsapp/messages` with an `Idempotency-Key` kept with the message until its
/// outcome is known. Exactly one of `chatId` and `to`.
public struct SendWhatsAppRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case chatId = "chat_id"
        case to, text
    }

    public var chatId: String?
    public var to: String?
    public var text: String

    public init(chatId: String, text: String) {
        self.chatId = chatId
        self.text = text
    }

    public init(to: String, text: String) {
        self.to = to
        self.text = text
    }
}

extension SendWhatsAppRequest: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the number or the text.
    public var description: String { "SendWhatsAppRequest(chat: \(chatId ?? "none"), to: \(to != nil), text: \(text.count))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["chatId": chatId ?? "none", "to": to != nil]) }
}

/// `GET /v1/whatsapp/messages/{message_id}/photo`: the photo as a base64 JPEG (at most 2 MiB,
/// 4096 px a side and 12 megapixels). Held in memory only, never in a log.
public struct WhatsAppPhoto: Codable, Sendable, Equatable {
    /// Base64 (standard alphabet, padded), as JSON carries `[]byte`.
    public var jpeg: String

    public init(jpeg: String) {
        self.jpeg = jpeg
    }

    public init(jpeg data: Data) {
        jpeg = data.base64EncodedString()
    }
}

extension WhatsAppPhoto: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the picture.
    public var description: String { "WhatsAppPhoto(\(jpeg.count) base64 chars)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["jpeg": jpeg.count]) }
}

/// `POST /v1/whatsapp/photos` with its own `Idempotency-Key`: one photo to a chat Link holds,
/// with a caption or an empty `text`. Answered, looked up (`GET .../sends/{key}`) and kept in
/// doubt exactly as a text.
public struct SendWhatsAppPhotoRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case chatId = "chat_id"
        case text, jpeg
    }

    public var chatId: String
    /// The caption, or "" for none.
    public var text: String
    public var jpeg: String

    public init(chatId: String, text: String, jpeg: Data) {
        self.chatId = chatId
        self.text = text
        self.jpeg = jpeg.base64EncodedString()
    }
}

extension SendWhatsAppPhotoRequest: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the caption or the picture.
    public var description: String { "SendWhatsAppPhotoRequest(chat: \(chatId), text: \(text.count), jpeg: \(jpeg.count))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["chatId": chatId]) }
}

/// `POST /v1/whatsapp/chats/{chat_id}/suggestions`: the newest inbound text the replies are
/// for, and the company the person agreed to send the chat's texts to. Link reads the chat
/// itself; the phone sends no text. Link refuses a request without `provider: "openai"`, so an
/// older app, whose consent named Google Gemini, sends nothing to OpenAI.
public struct WhatsAppSuggestionsRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case messageId = "message_id"
        case provider
    }

    /// The only provider this app asks people to agree to.
    public static let openAI = "openai"

    public var messageId: String
    public var provider: String

    public init(messageId: String, provider: String = WhatsAppSuggestionsRequest.openAI) {
        self.messageId = messageId
        self.provider = provider
    }
}

/// Zero to three short replies; `[]` when nothing fits. They only ever fill the draft.
public struct WhatsAppSuggestions: Codable, Sendable, Equatable {
    public var replies: [String]

    public init(replies: [String]) {
        self.replies = replies
    }
}

extension WhatsAppSuggestions: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "WhatsAppSuggestions(\(replies.count))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["replies": replies.count]) }
}

/// `POST /v1/whatsapp/chats/{chat_id}/read`.
public struct WhatsAppReadRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case through
        case throughSeq = "through_seq"
    }
    public var through: String
    public var throughSeq: Int64?

    public init(through: String, throughSeq: Int64? = nil) {
        self.through = through
        self.throughSeq = throughSeq
    }
}

/// `PUT /v1/whatsapp/chats/{chat_id}/typing`: `typing` or `stopped`.
public struct WhatsAppTypingRequest: Codable, Sendable, Equatable {
    public static let typing = WhatsAppTypingRequest(state: "typing")
    public static let stopped = WhatsAppTypingRequest(state: "stopped")

    public var state: String

    public init(state: String) {
        self.state = state
    }
}

/// Someone typing in a chat; stop showing it at `expiresAt` without a newer one.
public struct WhatsAppTypingEvent: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case chatId = "chat_id"
        case state
        case senderName = "sender_name"
        case expiresAt = "expires_at"
    }

    public var chatId: String
    public var state: String
    public var senderName: String?
    public var expiresAt: String

    public init(chatId: String, state: String, senderName: String? = nil, expiresAt: String) {
        self.chatId = chatId
        self.state = state
        self.senderName = senderName
        self.expiresAt = expiresAt
    }

    public var stateValue: WhatsAppTypingState { wire(state, WhatsAppTypingState.unknown) }
}

extension WhatsAppTypingEvent: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "WhatsAppTypingEvent(\(chatId), \(state), expiresAt: \(expiresAt))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["chatId": chatId, "state": state]) }
}

/// `POST /v1/whatsapp/search`: the query in the body, never in a URL.
public struct WhatsAppSearchRequest: Codable, Sendable, Equatable {
    public var query: String
    public var before: String?

    public init(query: String, before: String? = nil) {
        self.query = query
        self.before = before
    }
}

extension WhatsAppSearchRequest: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "WhatsAppSearchRequest(query: \(query.count), before: \(before != nil))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["query": query.count]) }
}

/// A chat whose name or number matched (no message), or a message whose text matched.
public struct WhatsAppSearchHit: Codable, Sendable, Equatable {
    public var chat: WhatsAppChat
    public var message: WhatsAppMessage?

    public init(chat: WhatsAppChat, message: WhatsAppMessage? = nil) {
        self.chat = chat
        self.message = message
    }
}

public struct WhatsAppSearchResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case hits
        case nextBefore = "next_before"
    }

    public var hits: [WhatsAppSearchHit]
    public var nextBefore: String?

    public init(hits: [WhatsAppSearchHit], nextBefore: String? = nil) {
        self.hits = hits
        self.nextBefore = nextBefore
    }
}

/// `POST /v1/whatsapp/lookup`: one number the person typed or picked.
public struct WhatsAppLookupRequest: Codable, Sendable, Equatable {
    public var to: String

    public init(to: String) {
        self.to = to
    }
}

extension WhatsAppLookupRequest: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "WhatsAppLookupRequest(…)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: [:]) }
}

public struct WhatsAppLookupResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case onWhatsApp = "on_whatsapp"
        case chat
    }

    public var onWhatsApp: Bool
    public var chat: WhatsAppChat?

    public init(onWhatsApp: Bool, chat: WhatsAppChat? = nil) {
        self.onWhatsApp = onWhatsApp
        self.chat = chat
    }
}

/// `GET /v1/whatsapp/changes`: apply by version, drop removed ids, save `cursor`, again while
/// `more`.
public struct WhatsAppChanges: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case chats, messages
        case removedChatIds = "removed_chat_ids"
        case removedMessageIds = "removed_message_ids"
        case cursor, more
    }

    public var chats: [WhatsAppChat]
    public var messages: [WhatsAppMessage]
    public var removedChatIds: [String]
    public var removedMessageIds: [String]
    public var cursor: String
    public var more: Bool

    public init(
        chats: [WhatsAppChat] = [], messages: [WhatsAppMessage] = [], removedChatIds: [String] = [], removedMessageIds: [String] = [],
        cursor: String, more: Bool = false
    ) {
        self.chats = chats
        self.messages = messages
        self.removedChatIds = removedChatIds
        self.removedMessageIds = removedMessageIds
        self.cursor = cursor
        self.more = more
    }
}

/// The data of the `whatsapp` event: exactly the field `kind` names. Not replayed.
public struct WhatsAppEvent: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case kind, status
        case chatId = "chat_id"
        case messageId = "message_id"
        case removedChatIds = "removed_chat_ids"
        case removedMessageIds = "removed_message_ids"
        case typing
    }

    /// The SSE event name (contract EventWhatsApp).
    public static let event = "whatsapp"

    public var kind: String
    public var status: WhatsAppStatus?
    public var chatId: String?
    public var messageId: String?
    public var removedChatIds: [String]?
    public var removedMessageIds: [String]?
    public var typing: WhatsAppTypingEvent?

    public init(
        kind: String, status: WhatsAppStatus? = nil, chatId: String? = nil, messageId: String? = nil,
        removedChatIds: [String]? = nil, removedMessageIds: [String]? = nil, typing: WhatsAppTypingEvent? = nil
    ) {
        self.kind = kind
        self.status = status
        self.chatId = chatId
        self.messageId = messageId
        self.removedChatIds = removedChatIds
        self.removedMessageIds = removedMessageIds
        self.typing = typing
    }

    public var kindValue: WhatsAppEventKind { wire(kind, WhatsAppEventKind.unknown) }

    /// The `whatsapp` event of the stream, or nil for any other event or one that doesn't
    /// decode. Apart from `LinkEvent.decode`, so no existing `switch` over `LinkEvent` changes;
    /// an event of a kind this app doesn't know decodes with `.unknown` and is ignored.
    public static func decode(_ e: SSEEvent) -> WhatsAppEvent? {
        guard e.event == event else { return nil }
        return try? LinkJSON.decode(WhatsAppEvent.self, from: Data(e.data.utf8))
    }
}
