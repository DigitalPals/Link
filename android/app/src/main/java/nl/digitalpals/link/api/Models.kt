package nl.digitalpals.link.api

import kotlin.enums.enumEntries
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/**
 * Wire types of the call service device API v1 (docs/call-service-api.md,
 * server/callsvc/contract/api.go). Enumerations travel as strings and are read
 * through the typed accessors below, so a value added to the contract later
 * degrades to UNKNOWN instead of failing to decode ("apps ignore fields they
 * do not know").
 */
@OptIn(ExperimentalSerializationApi::class)
val LinkJson: Json = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

enum class Direction { INBOUND, OUTBOUND, UNKNOWN }
enum class CallState {
    RINGING, ANSWERING, PENDING, DIALING, CONNECTED, ENDED,

    /** The assistant has the call (contract 4.16): no phone rings. */
    ASSISTANT,

    /** The assistant puts the call through: the phones ring again, marked screened. */
    SCREENING,
    UNKNOWN,
}
enum class DeviceCallState {
    RINGING, DECLINED, ANSWERED, ANSWERED_ELSEWHERE, CLEARED, ORIGINATOR,

    /** The assistant has the call: this phone stopped ringing, or never rang (contract 4.16). */
    ASSISTANT,
    UNKNOWN,
}
enum class Presentation { ALLOWED, RESTRICTED, UNAVAILABLE, UNKNOWN }
enum class HistoryOutcome {
    ANSWERED, MISSED, DECLINED, COMPLETED, NOT_CONNECTED,

    /** The assistant answered and no phone took the call (the entry's `assistant` says what came of it). */
    ASSISTANT,
    UNKNOWN,
}
enum class SmsStatus { RECEIVED, SENT, UNCERTAIN, FAILED, UNKNOWN }
enum class SmsAvailability { READY, UNCONFIGURED, UNSUPPORTED, UNAVAILABLE, UNKNOWN }

enum class EndReason {
    COMPLETED, CALLER_CANCELLED, TIMEOUT, DECLINED, NO_DEVICES, LINE_BUSY, ANSWER_FAILED,
    CANCELLED, REMOTE_BUSY, REMOTE_UNAVAILABLE, SETUP_FAILED, SERVICE_RESTART,

    /** Inbound, while quiet hours applied: no phone rang and the caller went to voicemail (history: missed). */
    QUIET_HOURS,

    /** The call ended while the assistant had it (contract 4.16); in a call.ended push: the assistant answered. */
    ASSISTANT,

    /**
     * Without the assistant's part: the assistant was to answer and couldn't, so Link gave the
     * caller busy (history: missed). With it: the assistant stopped working after it answered.
     */
    ASSISTANT_FAILED,

    /** Only in call.ended pushes: another device won. */
    ANSWERED_ELSEWHERE,
    UNKNOWN,
}

internal inline fun <reified E : Enum<E>> wireEnum(value: String?, unknown: E): E =
    // enumEntries: the cached list, not a fresh copy of values() on every read.
    value?.let { v -> enumEntries<E>().firstOrNull { it.name.equals(v, ignoreCase = true) } } ?: unknown

@Serializable
data class RemoteParty(
    val number: String? = null,
    val presentation: String = "unavailable",
) {
    val presentationValue: Presentation get() = wireEnum(presentation, Presentation.UNKNOWN)

    /** The full number only when the caller allowed it. */
    val shownNumber: String? get() = number?.takeIf { presentationValue == Presentation.ALLOWED && it.isNotBlank() }
}

@Serializable
data class CallView(
    val callId: String,
    val version: Long,
    val direction: String,
    val state: String,
    val endReason: String? = null,
    val device: String,
    val remote: RemoteParty = RemoteParty(),
    val ownerDeviceId: String? = null,
    val createdAt: String,
    val ringExpiresAt: String? = null,
    val answeredAt: String? = null,
    val endedAt: String? = null,
    /** Set once the assistant answered the call (contract 4.16). */
    val assistant: CallAssistant? = null,
    /**
     * Whether the call is recorded for a transcript while connected (contract 4.14): from the
     * transcripts setting when the call was created, changed per call with
     * PUT /v1/calls/{call_id}/transcribe. Null from a server older than that: no per-call switch.
     */
    val transcribe: Boolean? = null,
    /**
     * Google Phone on the Pixel labelled the call as suspected spam (contract 4.19). Sent only
     * when true and only for inbound calls; once set it stays set. Null: no label.
     */
    val suspectedSpam: Boolean? = null,
    /**
     * Which ring of an inbound call this is (contract 4.2, Rings): 1 when it arrives, 2 for the
     * assistant's put-through. It keeps that number after the ring ends. Null on outbound calls
     * and from a server before rings.
     */
    val ring: Int? = null,
    /**
     * The call is connected, and Link still waits for the Pixel's audio (the Link Gateway route).
     * Sent only as true, and only to the phone on the call: the screens keep saying connecting
     * until a view without it. Null: no wait, as from an older server.
     */
    val audioPending: Boolean? = null,
) {
    val directionValue: Direction get() = wireEnum(direction, Direction.UNKNOWN)
    val stateValue: CallState get() = wireEnum(state, CallState.UNKNOWN)
    val deviceValue: DeviceCallState get() = wireEnum(device, DeviceCallState.UNKNOWN)
    val endReasonValue: EndReason? get() = endReason?.let { wireEnum(it, EndReason.UNKNOWN) }
}

@Serializable
data class JoinInstructions(val extension: String, val expiresAt: String)

@Serializable
data class AnswerResponse(val call: CallView, val join: JoinInstructions? = null)

@Serializable
data class DeclineResponse(val call: CallView)

/**
 * The body of POST /v1/calls/{call_id}/answer and /decline (contract 4.2, Rings): the ring the
 * person answered or declined. Null sends `{}`, as before rings.
 */
@Serializable
data class RingRequest(val ring: Int? = null)

/** One observation on this phone. No caller details or system error text. */
@Serializable
data class RingReport(
    val ring: Int,
    val source: String,
    val event: String,
    val receivedAtMs: Long,
    val elapsedMs: Long,
    val soundState: String? = null,
    val pushPriority: String? = null,
)

/**
 * The body of POST /v1/calls/{call_id}/quality: one connected SIP leg's audio at its end, sent once
 * and best effort. Whole numbers and fixed words only: no phone number, address, device or network
 * name. Loss and jitter are the call's peaks; the jitter buffer and round trip are the last values.
 */
@Serializable
data class CallQualityReport(
    /** [OPUS], [G722], [PCMA] or [UNKNOWN]. */
    val codec: String,
    /** How the leg ended: [NORMAL], [NETWORK], [AUDIO] or [UNKNOWN]. */
    val end: String,
    /** Received packets lost, the peak percentage. */
    val rxLossPct: Int,
    /** Sent packets Link reported lost, the peak percentage. */
    val txLossPct: Int,
    val rxJitterMs: Int,
    val txJitterMs: Int,
    val jitterBufferMs: Int,
    val rttMs: Int,
    val lostPackets: Int,
    val latePackets: Int,
    /** How often the call's sound moved to another output (speaker, Bluetooth, wired) while connected. */
    val routeChanges: Int,
    /** How often the phone's network changed (Wi-Fi to mobile data and back, another Wi-Fi) while connected. */
    val networkChanges: Int,
) {
    companion object {
        const val OPUS = "opus"
        const val G722 = "g722"
        const val PCMA = "pcma"
        const val UNKNOWN = "unknown"
        val CODECS: Set<String> = setOf(OPUS, G722, PCMA, UNKNOWN)

        /** Hung up by either side. */
        const val NORMAL = "normal"

        /** This phone lost its network, or its connection to Link broke. */
        const val NETWORK = "network"

        /** The network stayed, but the call's audio stopped or never ran. */
        const val AUDIO = "audio"
        val ENDS: Set<String> = setOf(NORMAL, NETWORK, AUDIO, UNKNOWN)

        const val MAX_PCT = 100
        const val MAX_MS = 60_000
        const val MAX_PACKETS = 9_999_999
        const val MAX_CHANGES = 9_999
    }
}

@Serializable
data class HangupResponse(val call: CallView)

@Serializable
data class PlaceCallRequest(val to: String)

@Serializable
data class PlaceCallResponse(val call: CallView, val join: JoinInstructions)

@Serializable
data class ActiveCallsResponse(val calls: List<CallView> = emptyList())

@Serializable
data class HelloEvent(
    val deviceId: String,
    val serverTime: String,
    val activeCalls: List<CallView> = emptyList(),
)

@Serializable
data class PushStatus(
    val registered: Boolean = false,
    /** iPhone only: an APNs alert token is registered (contract section 3). */
    val alertRegistered: Boolean = false,
    val provider: String? = null,
    val environment: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class DeviceView(
    val deviceId: String,
    val name: String,
    val platform: String,
    val enabled: Boolean,
    val appVersion: String,
    val createdAt: String,
    val lastSeenAt: String? = null,
    val push: PushStatus = PushStatus(),
    /**
     * Whether the server holds a push key for this device (contract section 5.1).
     * Null from a server that doesn't say, which never counts as “no key”.
     */
    val pushKeySet: Boolean? = null,
    val sipUsername: String,
    /**
     * Every address of the server this phone may use (contract 3.1): its home network
     * address and its Tailscale ones, as `https://host:port`. Only in GET
     * /v1/devices/self and the enrollment answer; empty from device lists and an older server.
     */
    val serverAddresses: List<String> = emptyList(),
)

@Serializable
data class PushRegistration(
    val provider: String,
    val token: String,
    val environment: String? = null,
    /** Sent with every registration, so the server's record of the version stays current (contract 1.4 / section 3). */
    val appVersion: String? = null,
    /**
     * True to get `whatsapp.received` pushes (contract 5.8). Null leaves the field out, as older
     * apps do: set it only after GET /v1/whatsapp/status answered 200, because an older server
     * refuses the unknown field.
     */
    val whatsappAlerts: Boolean? = null,
) {
    /** Never prints the token. */
    override fun toString(): String = "PushRegistration(provider=$provider, appVersion=$appVersion, whatsappAlerts=$whatsappAlerts)"
}

@Serializable
data class EnrollRequest(
    val code: String,
    val platform: String,
    val deviceName: String,
    val appVersion: String,
    val push: PushRegistration? = null,
)

/** GET /v1/pairing (unauthenticated, home LAN only): `setup`, `join` or `locked` ([nl.digitalpals.link.domain.LanPairing.Mode]). */
@Serializable
data class PairingStatus(val mode: String)

/**
 * POST /v1/pairing (unauthenticated, home LAN only): [mode] `setup` creates the PIN, `join`
 * enters it; answered like POST /v1/enroll. The PIN is a secret: never printed or logged.
 */
@Serializable
data class PairingRequest(
    val mode: String,
    val pin: String,
    val platform: String,
    val deviceName: String,
    val appVersion: String,
    val push: PushRegistration? = null,
) {
    override fun toString(): String = "PairingRequest(mode=$mode, platform=$platform, appVersion=$appVersion)"
}

/** PUT /v1/pairing (authenticated, home LAN only): the new PIN, and the current one when a PIN is set. Never printed. */
@Serializable
data class PairingPinRequest(val pin: String, val currentPin: String? = null) {
    override fun toString(): String = "PairingPinRequest(…)"
}

@Serializable
data class DeviceCredentials(
    val apiToken: String? = null,
    val sipPassword: String? = null,
    /** The per-device key that encrypts the caller in call.incoming pushes (contract section 5.1). */
    val pushKey: String? = null,
) {
    /** Never prints the secrets. */
    override fun toString(): String = "DeviceCredentials(…)"
}

@Serializable
data class SipAccount(
    val username: String,
    val realm: String,
    val port: Int,
    val transports: List<String> = listOf("tcp", "udp"),
)

@Serializable
data class EnrollResponse(
    val device: DeviceView,
    val credentials: DeviceCredentials,
    val sip: SipAccount,
)

/** [pushKey] is left out unless set: a server from before push keys refuses unknown fields. */
@Serializable
data class RotateRequest(val apiToken: Boolean, val sipPassword: Boolean, val pushKey: Boolean? = null)

@Serializable
data class RotateResponse(val credentials: DeviceCredentials)

@Serializable
data class HealthResponse(val status: String, val apiVersion: String)

@Serializable
data class ErrorBody(
    val code: String,
    val message: String = "",
    val field: String? = null,
    val retryAfterS: Int? = null,
)

@Serializable
data class ErrorResponse(val error: ErrorBody)

/** GET /v1/history (design README section 6). */
@Serializable
data class HandledBy(val deviceId: String, val name: String)

@Serializable
data class HistoryEntry(
    val callId: String,
    val direction: String,
    val outcome: String,
    val endReason: String? = null,
    val device: String? = null,
    val handledBy: HandledBy? = null,
    val remote: RemoteParty = RemoteParty(),
    val startedAt: String,
    val answeredAt: String? = null,
    val endedAt: String,
    /**
     * The call's transcript (contract 4.14): `pending`, `ready` or `failed` ([TranscriptState]);
     * absent when it has none. Only the state word: the text is read on its own and never cached.
     */
    val transcript: String? = null,
    /** Set when the assistant answered the call (contract 4.16): what came of it, and its message. */
    val assistant: HistoryAssistant? = null,
    /**
     * One line for the Recents row (contract 4.6): the first sentence of the ready transcript's
     * summary, at most 160 characters; only with `transcript: ready`. Private: never logged.
     */
    val summary: String? = null,
    /** The Pixel labelled the call as suspected spam (contract 4.19); also up to 60 s after it ended. Null: no label. */
    val suspectedSpam: Boolean? = null,
    val contentExpiresAt: String? = null,
) {
    val directionValue: Direction get() = wireEnum(direction, Direction.UNKNOWN)
    val outcomeValue: HistoryOutcome get() = wireEnum(outcome, HistoryOutcome.UNKNOWN)
    val deviceValue: DeviceCallState? get() = device?.let { wireEnum(it, DeviceCallState.UNKNOWN) }
    val endReasonValue: EndReason? get() = endReason?.let { wireEnum(it, EndReason.UNKNOWN) }
}

@Serializable
data class HistoryResponse(
    val entries: List<HistoryEntry> = emptyList(),
    val nextBefore: String? = null,
)

/** Shared SMS inbox & compose wire types (/v1/sms/...). */
@Serializable
data class SmsLimits(
    val maxChars: Int = 70,
    val encoding: String = "utf16_bmp",
    val allowEmoji: Boolean = false,
)

@Serializable
data class SmsMessage(
    val messageId: String,
    val direction: String,
    val status: String,
    val peer: String,
    val body: String,
    val sentBy: HandledBy? = null,
    val createdAt: String,
    val updatedAt: String,
    val sentAt: String? = null,
    val reconcileCheckedAt: String? = null,
    val failureReason: String? = null,
) {
    val directionValue: Direction get() = wireEnum(direction, Direction.UNKNOWN)
    val statusValue: SmsStatus get() = wireEnum(status, SmsStatus.UNKNOWN)
}

@Serializable
data class SmsMessagesResponse(
    val status: String,
    val limits: SmsLimits = SmsLimits(),
    val lastSyncedAt: String? = null,
    val messages: List<SmsMessage> = emptyList(),
    val nextBefore: String? = null,
) {
    val statusValue: SmsAvailability get() = wireEnum(status, SmsAvailability.UNKNOWN)
}

@Serializable
data class SmsCheckRequest(val idempotencyKey: String)

@Serializable
data class SendSmsRequest(val to: String, val body: String)

@Serializable
data class SmsMessageResponse(val message: SmsMessage)

@Serializable
data class SmsSyncResponse(
    val status: String,
    val newInbound: Int = 0,
    val reconciledSent: Int = 0,
    val reconciledFailed: Int = 0,
    val lastSyncedAt: String,
) {
    val statusValue: SmsAvailability get() = wireEnum(status, SmsAvailability.UNKNOWN)
}

/** Favourites (contract 4.8): an ordered list of numbers, the same for every phone. */
@Serializable
data class Favourite(val number: String) {
    override fun toString(): String = "Favourite(…)"
}

/** GET /v1/favourites and the 200 answer of PUT. [version] goes back with the next PUT. */
@Serializable
data class FavouritesResponse(
    val favourites: List<Favourite> = emptyList(),
    val version: Long,
)

/** PUT /v1/favourites: the whole ordered list and the version it was made from. */
@Serializable
data class FavouritesPutRequest(
    val favourites: List<Favourite>,
    val version: Long,
)

/** The `favourites` event: another phone (or this one) changed the list. */
@Serializable
data class FavouritesEvent(val version: Long)

/**
 * POST /v1/history/delete (contract 4.6): the call ids of the entries to delete,
 * 1 to [MAX_IDS]. A folded Recents row sends every call it folds.
 */
@Serializable
data class HistoryDeleteRequest(val callIds: List<String>) {
    companion object {
        const val MAX_IDS = 200
    }
}

/**
 * POST /v1/sms/delete (contract 4.7): exactly one of [messageIds] (1 to [MAX_IDS])
 * or [peer] (the whole conversation, also messages this phone hasn't loaded). The
 * peer goes in the body, never in a URL.
 */
@Serializable
data class SmsDeleteRequest(val messageIds: List<String>? = null, val peer: String? = null) {
    override fun toString(): String = "SmsDeleteRequest(ids=${messageIds?.size}, peer=${if (peer != null) "…" else null})"

    companion object {
        const val MAX_IDS = 500
    }
}

/** The `deleted` event (contract section 6): a phone deleted call history entries ([kind] `history`) or messages (`sms`). */
@Serializable
data class DeletedEvent(val kind: String, val ids: List<String> = emptyList())
