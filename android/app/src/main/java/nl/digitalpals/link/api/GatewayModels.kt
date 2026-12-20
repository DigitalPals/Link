package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * The Link Gateway endpoints (contract 4.10): GET, PATCH and DELETE
 * /v1/gateway, POST /v1/gateway/invitation and POST /v1/gateway/confirmation.
 * The Gateway is a Pixel that carries calls and texts over its own SIM; this
 * app pairs and controls it.
 * Enum-like values stay strings, so a newer server's value never breaks
 * decoding; compare them with the constants below.
 */

/** The owner's two switches, or (as [GatewayStatus.selected]) the routes Link sends through the Gateway. */
@Serializable
data class GatewaySwitches(val calls: Boolean, val sms: Boolean)

/** The Gateway's last fresh report: fixed states only. [ageS] is 0-29. */
@Serializable
data class GatewayReport(
    val selection: String,
    val network: String,
    val incomingSip: String,
    val audio: String,
    val sms: String,
    val ageS: Int,
)

/**
 * The Gateway waiting for the owner's confirmation ([GatewayStatus.CLAIMED]).
 * [code] is the 16 lowercase hex characters the Gateway shows on its own
 * screen: confirm only if both are the same. [name] is the Pixel's own name,
 * display only (at most 40 characters); absent from Gateway 0.9.
 */
@Serializable
data class GatewayClaim(val code: String, val name: String? = null)

/** GET /v1/gateway, and the answer to PATCH, DELETE and POST /v1/gateway/confirmation. */
@Serializable
data class GatewayStatus(
    val state: String,
    /** Set only while [state] is [INVITED] or [CLAIMED]: the deadline to claim and to confirm. */
    val invitationExpiresAt: String? = null,
    /** Set only while [state] is [CLAIMED]. */
    val claim: GatewayClaim? = null,
    val switches: GatewaySwitches,
    val selected: GatewaySwitches,
    val calls: String,
    val sms: String,
    val pixel: GatewayReport? = null,
    /**
     * When Link accepted the Gateway's last report (RFC 3339, whole seconds), for
     * [PAIRED] and [LEGACY_TRIAL] only; kept after [pixel] goes stale. Absent until
     * the first report after Link started.
     */
    val lastSeenAt: String? = null,
    /** The Link Gateway version in that report (“0.9.4”); absent from Gateway 0.9.3 and older. */
    val appVersion: String? = null,
    /** The Pixel's mobile reception, only with a fresh [pixel] report from a Gateway that sends it. */
    val radio: GatewayRadio? = null,
    /** Remote control, for [PAIRED] only; absent from a Link without it. */
    val commands: GatewayCommands? = null,
    /** The Pixel's own settings (This Pixel), for [PAIRED] only; absent from a Link without them. */
    val management: GatewayManagement? = null,
) {
    companion object {
        const val UNAVAILABLE = "unavailable"
        const val EMPTY = "empty"
        const val INVITED = "invited"
        const val CLAIMED = "claimed"
        const val PAIRED = "paired"
        const val LEGACY_TRIAL = "legacy_trial"

        /** Route states, for [calls] and [sms]. */
        const val ROUTE_OFF = "off"
        const val ROUTE_UNAVAILABLE = "unavailable"
        const val ROUTE_OFFLINE = "offline"
        const val ROUTE_NOT_READY = "not_ready"
        const val ROUTE_READY = "ready"

        /** [GatewayReport.selection]. */
        const val SIM_MATCHED = "matched"
        const val SIM_MISSING = "missing"
        const val SIM_CHANGED = "changed"
        const val SIM_UNVERIFIED = "unverified"

        /** The report's signals: [GatewayReport.network], `incomingSip`, `audio` and `sms`. */
        const val SIGNAL_READY = "ready"
        const val SIGNAL_UNKNOWN = "unknown"
        const val SIGNAL_UNAVAILABLE = "unavailable"
        const val SIGNAL_NEEDS_PERMISSION = "needs_permission"
        const val SIGNAL_NEEDS_UNLOCK = "needs_unlock"
    }
}

/**
 * POST /v1/gateway/invitation. [invitation] is the exact text the Pixel takes:
 * show it as a QR code of exactly its bytes for Link Gateway's own scanner
 * (InvitationQr) and as text in short groups to type, with no copy or share,
 * and never store or log it.
 */
@Serializable
data class GatewayInvitation(val invitation: String, val expiresAt: String) {
    override fun toString(): String = "GatewayInvitation(expiresAt=$expiresAt)"
}

/** PATCH /v1/gateway: the switches to change; a null one is left out and keeps its value. */
@Serializable
data class GatewaySwitchesRequest(val calls: Boolean? = null, val sms: Boolean? = null)

/**
 * POST /v1/gateway/confirmation (home LAN only): the [GatewayClaim.code] the
 * app showed for the claim it confirms. 409 `gateway_not_claimed` when no
 * claim with this code is waiting.
 */
@Serializable
data class GatewayConfirmation(val code: String)

/**
 * An answer with the time in its `Date` header, so the app can correct its own
 * clock: the invitation's countdown runs on Link's deadline, not the phone's.
 * [date] is null when the answer had no (readable) `Date`.
 */
data class Dated<out T>(val value: T, val date: java.time.Instant?)

/**
 * [GatewayStatus.commands]: remote control of the paired Gateway (POST /v1/gateway/commands).
 * [supported] lists the kinds a command would be accepted for now, busy aside; [last] is the
 * open or the last command, absent when none.
 */
@Serializable
data class GatewayCommands(val supported: List<String>, val last: GatewayCommand? = null)

/**
 * One remote command: [state] is pending, sent, done, failed or expired; [outcome] is set once
 * it is done or failed. [answerMs] comes with a test call that was answered, [roundTripMs] with a
 * test text that came back. Times are RFC 3339, whole seconds.
 */
@Serializable
data class GatewayCommand(
    val id: String,
    val kind: String,
    val state: String,
    val outcome: String? = null,
    val answerMs: Long? = null,
    val roundTripMs: Long? = null,
    val requestedAt: String,
    val finishedAt: String? = null,
) {
    /** Still on its way: the Pixel hasn't picked it up, or it (or Link's test) runs. */
    val open: Boolean get() = state == PENDING || state == SENT

    companion object {
        /** [kind], in the order [GatewayCommands.supported] uses (contract.AllGatewayCommandKinds). */
        const val RESTART = "restart"
        const val RECONNECT = "reconnect"
        const val CHECK_UPDATE = "check_update"
        const val SEND_LOGS = "send_logs"
        const val TEST_CALL = "test_call"
        const val TEST_TEXT = "test_text"
        val KINDS = listOf(RESTART, RECONNECT, CHECK_UPDATE, SEND_LOGS, TEST_CALL, TEST_TEXT)

        /** [state]. */
        const val PENDING = "pending"
        const val SENT = "sent"
        const val DONE = "done"
        const val FAILED = "failed"
        const val EXPIRED = "expired"
        val STATES = listOf(PENDING, SENT, DONE, FAILED, EXPIRED)

        /** [outcome] (contract.AllGatewayCommandOutcomes). */
        const val OUTCOME_DONE = "done"
        const val OUTCOME_BUSY = "busy"
        const val OUTCOME_NO_ROOT = "no_root"
        const val OUTCOME_FAILED = "failed"
        const val OUTCOME_UP_TO_DATE = "up_to_date"
        const val OUTCOME_UPDATE_WAITING = "update_waiting"
        const val OUTCOME_UPDATE_INSTALLING = "update_installing"
        const val OUTCOME_UNSUPPORTED = "unsupported"
        const val OUTCOME_ANSWERED = "answered"
        const val OUTCOME_NO_ANSWER = "no_answer"
        const val OUTCOME_DELIVERED = "delivered"
        const val OUTCOME_NOT_RECEIVED = "not_received"
        const val OUTCOME_NO_REPLY = "no_reply"
        val OUTCOMES = listOf(
            OUTCOME_DONE, OUTCOME_BUSY, OUTCOME_NO_ROOT, OUTCOME_FAILED, OUTCOME_UP_TO_DATE, OUTCOME_UPDATE_WAITING,
            OUTCOME_UPDATE_INSTALLING, OUTCOME_UNSUPPORTED, OUTCOME_ANSWERED, OUTCOME_NO_ANSWER, OUTCOME_DELIVERED,
            OUTCOME_NOT_RECEIVED, OUTCOME_NO_REPLY,
        )
    }
}

/** POST /v1/gateway/commands: one thing for the paired Gateway to do (`202` with the new [GatewayCommand]). */
@Serializable
data class GatewayCommandRequest(val kind: String)

/**
 * GET /v1/gateway/logs: the Pixel's latest diagnostic upload after `send_logs`. Each line is fixed
 * words of printable ASCII with no run of more than 7 digits: never a number, text or address.
 */
@Serializable
data class GatewayLogs(
    /** When Link took the upload (RFC 3339, whole seconds). */
    val receivedAt: String,
    /** The Gateway's version in the upload, when it sent one. */
    val appVersion: String? = null,
    /** Oldest first, 1 to 300. */
    val lines: List<GatewayLogLine> = emptyList(),
)

/** One diagnostic line: [at] by the Pixel's own clock. */
@Serializable
data class GatewayLogLine(val at: String, val text: String)

/** GET /v1/gateway/timing: the recent calls through the Pixel (up to 20, newest first) and their medians. */
@Serializable
data class GatewayTiming(
    val calls: List<GatewayCallTiming> = emptyList(),
    val medianAudioMs: Long? = null,
    val medianJitterMs: Long? = null,
)

/** One call through the Pixel; each figure is absent when it wasn't measured. */
@Serializable
data class GatewayCallTiming(
    /** When it ended (RFC 3339, whole seconds). */
    val at: String,
    /** `inbound` or `outbound`. */
    val direction: String,
    /** The call reaching the Pixel to it ringing on the phones. */
    val ringMs: Long? = null,
    /** The answer to two-way audio. */
    val audioMs: Long? = null,
    /** The Pixel's RTP jitter. */
    val jitterMs: Long? = null,
    /** Audio gaps over 40 ms. */
    val gaps: Long? = null,
)

/**
 * [GatewayStatus.management]: the owner's choices for the paired Pixel's own settings, saved on
 * Link for this pairing, and what the Pixel last said about them. [revision] names these choices:
 * a change sends it back ([GatewayManagementRequest]); Link answers `409 settings_changed` when
 * another phone changed them first. [report] comes only with a fresh Pixel report (its age is
 * [GatewayReport.ageS]).
 */
@Serializable
data class GatewayManagement(
    val revision: String,
    /** Silence this Pixel: Silent mode, notifications, system sounds and vibration; never call audio or alarms. */
    val silent: Boolean,
    /** Reduce screen wakes: a 15 s screen timeout and no ambient wakes; a call may still light the screen. */
    val screen: Boolean,
    /** Mute media on the Pixel's speaker. */
    val media: Boolean,
    val report: GatewayManagementReport? = null,
)

/**
 * The Pixel's last word on its settings: fixed states and counters only. [silent], [screen] and
 * [media] are each one of [STATES]; when [revision] isn't the choices' own, the Pixel hasn't seen
 * the latest change yet. [screenOnS] and [wakes] count since Link Gateway started observing.
 */
@Serializable
data class GatewayManagementReport(
    val revision: String,
    val silent: String,
    val screen: String,
    val media: String,
    /** The owner allowed Link to manage this Pixel, on the Pixel (Link Gateway › Recovery). */
    val consent: Boolean,
    /** The root helper runs. */
    val root: Boolean,
    /** Unlocked once since it started: texts need it. */
    val unlocked: Boolean,
    /** Link Gateway may read Google Phone's spam labels. */
    val spam: Boolean,
    /** Link Gateway's standby (a partial wake lock) is on. */
    val standby: Boolean,
    /** One of [DISPLAYS]. */
    val display: String,
    val screenOnS: Long,
    val wakes: Long,
    /** One of [POWERS]. */
    val power: String,
    /** The battery's temperature in tenths of a degree Celsius, when Android gave it. */
    val tempDeciC: Int? = null,
) {
    companion object {
        /** A setting's state on the Pixel. */
        const val OFF = "off"
        const val APPLIED = "applied"
        const val PENDING = "pending"

        /** Someone changed it on the Pixel since Link Gateway applied it. */
        const val CHANGED = "changed"

        /** This Pixel can't apply it now: no consent, no root, or not supported. */
        const val UNAVAILABLE = "unavailable"
        val STATES = listOf(OFF, APPLIED, PENDING, CHANGED, UNAVAILABLE)

        /** [display]. */
        const val DISPLAY_ON = "on"
        const val DISPLAY_OFF = "off"
        const val DISPLAY_DOZE = "doze"
        const val DISPLAY_UNKNOWN = "unknown"
        val DISPLAYS = listOf(DISPLAY_ON, DISPLAY_OFF, DISPLAY_DOZE, DISPLAY_UNKNOWN)

        /** [power]. */
        const val POWER_OK = "ok"
        const val POWER_HOT = "hot"
        const val POWER_UNPLUGGED = "unplugged"
        const val POWER_DRAINING = "draining"
        const val POWER_UNKNOWN = "unknown"
        val POWERS = listOf(POWER_OK, POWER_HOT, POWER_UNPLUGGED, POWER_DRAINING, POWER_UNKNOWN)
    }
}

/**
 * PATCH /v1/gateway for the Pixel's settings: `management` is the body's only key, never mixed
 * with the calls and texts switches.
 */
@Serializable
data class GatewayManagementRequest(val management: GatewayManagementChange)

/**
 * One change to [GatewayManagement], against its [revision]: the one setting that changes, all
 * three `false` to restore the Pixel's own settings, or [reapply] alone to apply the saved choices
 * once more. A null field is left out.
 */
@Serializable
data class GatewayManagementChange(
    val revision: String,
    val silent: Boolean? = null,
    val screen: Boolean? = null,
    val media: Boolean? = null,
    val reapply: Boolean? = null,
) {
    companion object {
        fun reapply(revision: String) = GatewayManagementChange(revision, reapply = true)

        fun restore(revision: String) = GatewayManagementChange(revision, silent = false, screen = false, media = false)
    }
}
