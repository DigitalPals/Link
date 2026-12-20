package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * Wire types of WhatsApp on Link (docs/call-service-api.md 4.20,
 * server/callsvc/contract/whatsapp.go; fixtures whatsapp_*.json). Enumerations
 * travel as strings and are read through the typed accessors, so a value added
 * later degrades safely: an unknown state reads as UNAVAILABLE, an unknown kind
 * as OTHER and an unknown status as UNCERTAIN (never as delivered or failed).
 * Optional fields are null when absent, so a value encodes back to exactly the
 * fixture. No toString here prints a text, a name, a number or a QR code.
 */

/** Link's linked device (contract.WhatsAppState). */
enum class WhatsAppState {
    UNAVAILABLE, UNLINKED, LINKING, ACCOUNT_MISMATCH, LOGGED_OUT, CONNECTING, CONNECTED, DISCONNECTED, BLOCKED, PAUSED;

    /** Link holds a session: connecting, connected, disconnected, blocked or paused. */
    val linked: Boolean get() = this in LINKED

    /** A phone at home may ask for a QR code. */
    val canLink: Boolean get() = this == UNLINKED || this == LINKING || this == ACCOUNT_MISMATCH || this == LOGGED_OUT

    /** Unlink acts: linked, or what is left of a session WhatsApp removed. */
    val canUnlink: Boolean get() = linked || this == LOGGED_OUT

    /** Only linked accounts can read history, including while paused. */
    val canRead: Boolean get() = linked

    private companion object {
        val LINKED = setOf(CONNECTING, CONNECTED, DISCONNECTED, BLOCKED, PAUSED)
    }
}

enum class WhatsAppChatKind { DIRECT, GROUP, UNKNOWN }

/**
 * Link shows text, photos the server holds (`photo_available`, fetched on demand into memory) and a
 * placeholder for everything else.
 */
enum class WhatsAppMessageKind { TEXT, PHOTO, VIDEO, VOICE, AUDIO, DOCUMENT, STICKER, LOCATION, CONTACT, POLL, OTHER }

/** Outbound moves only forward; failed means never sent, uncertain means it may have arrived. */
enum class WhatsAppMessageStatus {
    RECEIVED, QUEUED, SENDING, SENT, DELIVERED, READ, FAILED, UNCERTAIN;

    /** WhatsApp's server accepted it: one tick or more. */
    val acknowledged: Boolean get() = this == SENT || this == DELIVERED || this == READ
}

enum class WhatsAppFailure { PAUSED, UNLINKED, OFFLINE_TOO_LONG, REJECTED, UNKNOWN }
enum class WhatsAppOrigin { LINK, PRIMARY, LINKED_DEVICE, UNKNOWN }
enum class WhatsAppTypingState { TYPING, RECORDING, STOPPED, UNKNOWN }
enum class WhatsAppEventKind { STATUS, CHAT, MESSAGE, REMOVED, TYPING, UNKNOWN }

@Serializable
data class WhatsAppLimits(val maxTextChars: Int = 1000)

@Serializable
data class WhatsAppAccount(
    /** As the server redacts it (+31*******78); the full number never reaches the app. */
    val numberRedacted: String,
    val linkedAt: String,
    /** How the primary lists Link under Linked devices ("Link server"). */
    val shownAs: String? = null,
)

/** GET /v1/whatsapp/status, the answer to PATCH /v1/whatsapp/settings, and a status event. */
@Serializable
data class WhatsAppStatus(
    val state: String,
    val readReceipts: Boolean,
    /** Connected and still catching up: never say "up to date" while true. */
    val syncing: Boolean? = null,
    val account: WhatsAppAccount? = null,
    val lastConnectedAt: String? = null,
    /** Link holds no messages from before this: older ones are only on the primary. */
    val historySince: String? = null,
    val unreadChats: Int,
    /** The WhatsApp badge (muted chats left out), apart from the SMS badge. */
    val unreadMessages: Int,
    val limits: WhatsAppLimits = WhatsAppLimits(),
) {
    val stateValue: WhatsAppState get() = wireEnum(state, WhatsAppState.UNAVAILABLE)
}

/** PATCH /v1/whatsapp/settings: at least one field. */
@Serializable
data class WhatsAppSettingsPatch(val paused: Boolean? = null, val readReceipts: Boolean? = null)

/** The 200 answer to POST /v1/whatsapp/link: draw [code] as a QR code; ask again before [expiresAt]. */
@Serializable
data class WhatsAppLinkCode(val code: String, val expiresAt: String) {
    /** Never prints the code. */
    override fun toString(): String = "WhatsAppLinkCode(expiresAt=$expiresAt)"
}

/** POST /v1/whatsapp/unlink, sent only after the person confirmed. */
@Serializable
data class WhatsAppUnlinkRequest(val confirm: String = CONFIRMATION) {
    companion object {
        const val CONFIRMATION = "unlink"
    }
}

@Serializable
data class WhatsAppUnlinkResponse(
    val status: WhatsAppStatus,
    /** False: ask the person to remove Link under Linked devices on the primary too. */
    val remoteRemoved: Boolean,
)

/** Who wrote an inbound group message. */
@Serializable
data class WhatsAppSender(val name: String? = null, val phone: String? = null) {
    override fun toString(): String = "WhatsAppSender(name=${name != null}, phone=${phone != null})"
}

@Serializable
data class WhatsAppMessage(
    val messageId: String,
    val chatId: String,
    /** Of two copies keep the higher. */
    val version: Long,
    val direction: String,
    val kind: String,
    /** A text or a caption; null for media without one and for a revoked message. */
    val text: String? = null,
    val truncated: Boolean? = null,
    val durationS: Int? = null,
    val sender: WhatsAppSender? = null,
    val status: String,
    val failure: String? = null,
    val origin: String? = null,
    val sentBy: HandledBy? = null,
    val createdAt: String,
    val sentAt: String? = null,
    val editedAt: String? = null,
    val revoked: Boolean? = null,
    val createdSeq: Long? = null,
    /**
     * A photo the Link server holds and serves at GET /v1/whatsapp/messages/{id}/photo. Absent on
     * an older server (and for any other kind): the placeholder points to the Fold, as before.
     */
    val photoAvailable: Boolean? = null,
) {
    val directionValue: Direction get() = wireEnum(direction, Direction.UNKNOWN)
    val kindValue: WhatsAppMessageKind get() = wireEnum(kind, WhatsAppMessageKind.OTHER)
    val statusValue: WhatsAppMessageStatus get() = wireEnum(status, WhatsAppMessageStatus.UNCERTAIN)
    val failureValue: WhatsAppFailure? get() = failure?.let { wireEnum(it, WhatsAppFailure.UNKNOWN) }
    val originValue: WhatsAppOrigin? get() = origin?.let { wireEnum(it, WhatsAppOrigin.UNKNOWN) }

    /** Never prints the text or the sender. */
    override fun toString(): String =
        "WhatsAppMessage(id=$messageId, chat=$chatId, version=$version, direction=$direction, kind=$kind, status=$status, failure=$failure, origin=$origin, text=${text?.length}, photo=$photoAvailable)"
}

@Serializable
data class WhatsAppChat(
    val chatId: String,
    val version: Long,
    val kind: String,
    /** WhatsApp's name; null when unknown: use the phone's own contact for [phone], or the number. */
    val name: String? = null,
    /** A direct chat's number (E.164), for matching the phone's contacts. */
    val phone: String? = null,
    val members: Int? = null,
    val unread: Int,
    val muted: Boolean? = null,
    /** No composer unless true. */
    val canSend: Boolean,
    val lastActivityAt: String,
    val lastMessage: WhatsAppMessage? = null,
) {
    val kindValue: WhatsAppChatKind get() = wireEnum(kind, WhatsAppChatKind.UNKNOWN)

    /** Never prints the name or the number. */
    override fun toString(): String =
        "WhatsAppChat(id=$chatId, version=$version, kind=$kind, unread=$unread, canSend=$canSend, last=${lastMessage?.messageId})"
}

/** GET /v1/whatsapp/chats: follow the changes feed from [cursor]. */
@Serializable
data class WhatsAppChatsResponse(
    val chats: List<WhatsAppChat> = emptyList(),
    val nextBefore: String? = null,
    val cursor: String,
)

/** GET /v1/whatsapp/chats/{chat_id} and the answer to POST .../read. */
@Serializable
data class WhatsAppChatResponse(val chat: WhatsAppChat)

/** GET /v1/whatsapp/chats/{chat_id}/messages: [historyBefore] can fetch earlier messages from the Fold. */
@Serializable
data class WhatsAppMessagesResponse(
    val chat: WhatsAppChat,
    val messages: List<WhatsAppMessage> = emptyList(),
    val nextBefore: String? = null,
    val cursor: String,
    val historyBefore: String? = null,
)

/** One message: GET .../messages/{id}, GET .../sends/{key} and the answer to POST /v1/whatsapp/messages. */
@Serializable
data class WhatsAppMessageResponse(val message: WhatsAppMessage)

/**
 * POST /v1/whatsapp/messages with an Idempotency-Key kept with the message until its outcome
 * is known. Exactly one of [chatId] and [to].
 */
@Serializable
data class SendWhatsAppRequest(val chatId: String? = null, val to: String? = null, val text: String) {
    /** Never prints the number or the text. */
    override fun toString(): String = "SendWhatsAppRequest(chat=$chatId, to=${to != null}, text=${text.length})"
}

/**
 * POST /v1/whatsapp/photos with an Idempotency-Key, as a text's send: one JPEG (at most 2 MiB,
 * 2048 px on its longest edge as Link sends it) and its caption, or "" for none. Answered,
 * refused and looked up exactly like [SendWhatsAppRequest].
 */
@Serializable
data class SendWhatsAppPhotoRequest(val chatId: String, val text: String, val jpeg: String) {
    /** Never prints the caption or the picture. */
    override fun toString(): String = "SendWhatsAppPhotoRequest(chat=$chatId, text=${text.length}, jpeg=${jpeg.length})"
}

/** GET /v1/whatsapp/messages/{message_id}/photo: the JPEG, base64. Kept in memory only. */
@Serializable
data class WhatsAppPhoto(val jpeg: String) {
    override fun toString(): String = "WhatsAppPhoto(jpeg=${jpeg.length})"
}

/**
 * POST /v1/whatsapp/chats/{chat_id}/suggestions: replies to this one inbound text. [provider] names
 * who the person agreed to send the chat to: the server refuses a request without `openai`, so an
 * older app whose consent named Google Gemini can't send texts to OpenAI.
 */
@Serializable
data class WhatsAppSuggestionsRequest(val messageId: String, val provider: String = PROVIDER) {
    companion object {
        const val PROVIDER = "openai"
    }
}

/** Zero to three short replies OpenAI wrote for the message; [] when it has none. */
@Serializable
data class WhatsAppSuggestions(val replies: List<String> = emptyList()) {
    override fun toString(): String = "WhatsAppSuggestions(replies=${replies.size})"
}

/** POST /v1/whatsapp/chats/{chat_id}/read. */
@Serializable
data class WhatsAppReadRequest(val through: String, val throughSeq: Long? = null)

/** PUT /v1/whatsapp/chats/{chat_id}/typing: `typing` or `stopped`. */
@Serializable
data class WhatsAppTypingRequest(val state: String) {
    companion object {
        const val TYPING = "typing"
        const val STOPPED = "stopped"
    }
}

/** Someone typing in a chat; stop showing it at [expiresAt] without a newer one. */
@Serializable
data class WhatsAppTypingEvent(
    val chatId: String,
    val state: String,
    val senderName: String? = null,
    val expiresAt: String,
) {
    val stateValue: WhatsAppTypingState get() = wireEnum(state, WhatsAppTypingState.UNKNOWN)

    override fun toString(): String = "WhatsAppTypingEvent(chat=$chatId, state=$state, expiresAt=$expiresAt)"
}

/** POST /v1/whatsapp/search: the query in the body, never in a URL. */
@Serializable
data class WhatsAppSearchRequest(val query: String, val before: String? = null) {
    override fun toString(): String = "WhatsAppSearchRequest(query=${query.length}, before=${before != null})"
}

/** A chat whose name or number matched (no message), or a message whose text matched. */
@Serializable
data class WhatsAppSearchHit(val chat: WhatsAppChat, val message: WhatsAppMessage? = null)

@Serializable
data class WhatsAppSearchResponse(val hits: List<WhatsAppSearchHit> = emptyList(), val nextBefore: String? = null)

/** POST /v1/whatsapp/lookup: one number the person typed or picked. */
@Serializable
data class WhatsAppLookupRequest(val to: String) {
    override fun toString(): String = "WhatsAppLookupRequest(…)"
}

@Serializable
data class WhatsAppLookupResponse(val onWhatsapp: Boolean, val chat: WhatsAppChat? = null)

/** GET /v1/whatsapp/changes: apply by version, drop removed ids, save [cursor], again while [more]. */
@Serializable
data class WhatsAppChanges(
    val chats: List<WhatsAppChat> = emptyList(),
    val messages: List<WhatsAppMessage> = emptyList(),
    val removedChatIds: List<String> = emptyList(),
    val removedMessageIds: List<String> = emptyList(),
    val cursor: String,
    val more: Boolean,
)

/** The data of the `whatsapp` event: exactly the field [kind] names. Not replayed. */
@Serializable
data class WhatsAppEvent(
    val kind: String,
    val status: WhatsAppStatus? = null,
    val chatId: String? = null,
    val messageId: String? = null,
    val removedChatIds: List<String>? = null,
    val removedMessageIds: List<String>? = null,
    val typing: WhatsAppTypingEvent? = null,
) {
    val kindValue: WhatsAppEventKind get() = wireEnum(kind, WhatsAppEventKind.UNKNOWN)

    companion object {
        /** The SSE event name (contract EventWhatsApp). */
        const val EVENT = "whatsapp"
    }
}

/**
 * The `whatsapp` event of the stream, or null for any other event or one that doesn't decode.
 * Apart from [decodeLinkEvent], so no existing `when` over [LinkEvent] changes; an event of a
 * kind this app doesn't know decodes with [WhatsAppEventKind.UNKNOWN] and is ignored.
 */
fun decodeWhatsAppEvent(e: SseEvent): WhatsAppEvent? =
    if (e.event != WhatsAppEvent.EVENT) null else runCatching { LinkJson.decodeFromString(WhatsAppEvent.serializer(), e.data) }.getOrNull()
