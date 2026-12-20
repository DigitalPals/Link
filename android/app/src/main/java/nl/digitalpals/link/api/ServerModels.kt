package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * The server page (contract 4.17): GET /v1/activity, GET /v1/releases, GET /v1/backups and
 * POST /v1/server/restart. Fixed words, phone names and version numbers only: never a phone
 * number, a text or a token. Kinds, targets and outcomes stay strings, so a newer server's
 * value never breaks decoding; compare them with the constants below.
 */

/**
 * One entry of Link's activity log, newest first. [id] is opaque and only grows: the app passes
 * the last one back as `before` for older events. Only the fields of the [kind] are present.
 */
@Serializable
data class ActivityEvent(
    val id: String,
    /** RFC 3339 UTC, whole seconds. */
    val at: String,
    val kind: String,
    /** The phone that made the change, by its name then; absent when Link, the Gateway or the admin socket did. */
    val by: String? = null,
    /** The phone a `phone_*` event is about (its new name for `phone_renamed`). */
    val phone: String? = null,
    /** The line issue of `line_down` and `line_restored` (LineAlerts.ISSUES). */
    val issue: String? = null,
    /** The call service's version (`server_started`) or the new Link Gateway version (`gateway_updated`). */
    val version: String? = null,
    /** The Link Gateway version before `gateway_updated`. */
    val previousVersion: String? = null,
    /** What `server_restart` restarts: [RestartTarget]. */
    val target: String? = null,
    /** A backup's outcome ([Backup.OK], [Backup.FAILED]), or a Gateway command's (`GatewayCommand.OUTCOME_*`). */
    val outcome: String? = null,
    /** `gateway_command`: the command's kind ([GatewayCommand.KINDS]). */
    val command: String? = null,
) {
    /** Only fixed words and names: safe in a log. */
    override fun toString(): String = "ActivityEvent($id, $kind)"

    companion object {
        const val QUIET_HOURS_ON = "quiet_hours_on"
        const val QUIET_HOURS_OFF = "quiet_hours_off"
        const val QUIET_HOURS_SCHEDULED = "quiet_hours_scheduled"
        const val QUIET_HOURS_CHANGED = "quiet_hours_changed"
        const val BATTERY_CARE_ON = "battery_care_on"
        const val BATTERY_CARE_OFF = "battery_care_off"
        const val BATTERY_CARE_CHANGED = "battery_care_changed"
        const val TRANSCRIPTS_ON = "transcripts_on"
        const val TRANSCRIPTS_OFF = "transcripts_off"
        const val RECEPTIONIST_ON = "receptionist_on"
        const val RECEPTIONIST_OFF = "receptionist_off"
        const val RECEPTIONIST_CHANGED = "receptionist_changed"
        const val GATEWAY_PAIRED = "gateway_paired"
        const val GATEWAY_REMOVED = "gateway_removed"
        const val GATEWAY_CALLS_ON = "gateway_calls_on"
        const val GATEWAY_CALLS_OFF = "gateway_calls_off"
        const val GATEWAY_SMS_ON = "gateway_sms_on"
        const val GATEWAY_SMS_OFF = "gateway_sms_off"
        const val GATEWAY_UPDATED = "gateway_updated"

        /** A Gateway command finished (`command`, `outcome`, and `by` when a phone asked). */
        const val GATEWAY_COMMAND = "gateway_command"

        /** A call rang only on the Pixel and never reached Link (the `call_missed` Gateway notice). */
        const val GATEWAY_CALL_MISSED = "gateway_call_missed"
        const val GATEWAY_WARNING = "gateway_warning"
        const val GATEWAY_RECOVERED = "gateway_recovered"
        const val LINE_DOWN = "line_down"
        const val LINE_RESTORED = "line_restored"
        const val PHONE_ADDED = "phone_added"
        const val PHONE_REMOVED = "phone_removed"
        const val PHONE_DISABLED = "phone_disabled"
        const val PHONE_ENABLED = "phone_enabled"
        const val PHONE_RENAMED = "phone_renamed"
        const val SERVER_STARTED = "server_started"
        const val SERVER_RESTART = "server_restart"
        const val BACKUP_OK = "backup_ok"
        const val BACKUP_FAILED = "backup_failed"

        /** contract.AllActivityKinds, in its order. */
        val KINDS: List<String> = listOf(
            QUIET_HOURS_ON, QUIET_HOURS_OFF, QUIET_HOURS_SCHEDULED, QUIET_HOURS_CHANGED,
            BATTERY_CARE_ON, BATTERY_CARE_OFF, BATTERY_CARE_CHANGED,
            TRANSCRIPTS_ON, TRANSCRIPTS_OFF,
            RECEPTIONIST_ON, RECEPTIONIST_OFF, RECEPTIONIST_CHANGED,
            GATEWAY_PAIRED, GATEWAY_REMOVED, GATEWAY_CALLS_ON, GATEWAY_CALLS_OFF,
            GATEWAY_SMS_ON, GATEWAY_SMS_OFF, GATEWAY_UPDATED, GATEWAY_COMMAND, GATEWAY_CALL_MISSED, GATEWAY_WARNING, GATEWAY_RECOVERED,
            LINE_DOWN, LINE_RESTORED,
            PHONE_ADDED, PHONE_REMOVED, PHONE_DISABLED, PHONE_ENABLED, PHONE_RENAMED,
            SERVER_STARTED, SERVER_RESTART,
            BACKUP_OK, BACKUP_FAILED,
        )
    }
}

/** GET /v1/activity: newest first; [more] says older events follow. */
@Serializable
data class ActivityResponse(val events: List<ActivityEvent> = emptyList(), val more: Boolean = false)

/** A published release of an app: the Link app's (contract 4.9) or the Link Gateway's. */
@Serializable
data class Release(
    val versionName: String,
    val versionCode: Int,
    val publishedAt: String,
    val sizeBytes: Long,
)

/** GET /v1/releases: what is published; each null while none is. The running versions are in GET /v1/status. */
@Serializable
data class ReleasesResponse(val android: Release? = null, val gateway: Release? = null)

/** One backup of the container, as Proxmox's hook told Link: when it ended, how, and its size and length when known. */
@Serializable
data class Backup(
    val at: String,
    val outcome: String,
    val sizeBytes: Long? = null,
    val durationS: Int? = null,
) {
    companion object {
        const val OK = "ok"
        const val FAILED = "failed"
    }
}

/** GET /v1/backups: [last] is the newest that succeeded (kept after it leaves [recent]); [recent] the newest 10, newest first. */
@Serializable
data class BackupsResponse(val last: Backup? = null, val recent: List<Backup> = emptyList())

/** What POST /v1/server/restart restarts. */
object RestartTarget {
    const val CALLSVC = "callsvc"
    const val ASTERISK = "asterisk"

    val ALL = listOf(CALLSVC, ASTERISK)
}

/** POST /v1/server/restart. */
@Serializable
data class RestartRequest(val target: String)

/** The 202 answer: what restarts, and when Link accepted it. */
@Serializable
data class RestartResponse(val target: String, val at: String)
