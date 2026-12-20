package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * GET and PATCH /v1/settings (docs/server-settings.md, sections A and B): the settings
 * every phone shares, kept on Link. Five groups today, quiet hours, battery care,
 * transcripts, the receptionist and Link AI (AiModels.kt) (contract 4.12; its types are in AssistantModels.kt); later
 * features add groups, which this app ignores until it knows them. Modes stay strings, so
 * a newer server's value never breaks decoding.
 */

/**
 * Quiet hours: while [active], Link rings no phone and an incoming call goes to voicemail.
 * [from] and [until] are `HH:MM` wall-clock times in the answer's `time_zone`, kept when
 * the mode changes. [active] and [changesAt] are Link's own reading: the apps never work
 * them out themselves.
 */
@Serializable
data class QuietHours(
    val mode: String,
    val from: String,
    val until: String,
    /** Quiet hours apply now. */
    val active: Boolean = false,
    /** The next instant [active] changes (RFC 3339, UTC); only while [mode] is scheduled. */
    val changesAt: String? = null,
) {
    companion object {
        const val OFF = "off"
        const val ON = "on"
        const val SCHEDULED = "scheduled"

        /** contract: the modes, in the order the screen offers them. */
        val MODES = listOf(OFF, ON, SCHEDULED)
    }
}

/**
 * Battery care: while [enabled], the Pixel Gateway stops charging at [limitPercent] (60 to 95
 * in steps of 5) and starts again 5 points lower. The limit is kept while it is off.
 */
@Serializable
data class BatteryCare(
    val enabled: Boolean,
    val limitPercent: Int,
)

/**
 * Transcripts: while [enabled], Link records every call that connects, has it transcribed and
 * summarised at home, and deletes the audio afterwards (contract 4.12, 4.14). Off by default.
 */
@Serializable
data class Transcripts(val enabled: Boolean)

/** GET /v1/settings, and the 200 answer of PATCH. [version] goes back with the next PATCH. */
@Serializable
data class SettingsResponse(
    val version: Long,
    /** contract.SettingsTimeZone: the zone of every wall-clock time here (`Europe/Amsterdam`). */
    val timeZone: String,
    val quietHours: QuietHours,
    /** Absent from a server older than battery care: the app then hides its control. */
    val batteryCare: BatteryCare? = null,
    /** Absent from a server older than transcripts: the app then hides its switch. */
    val transcripts: Transcripts? = null,
    /** Absent from a server older than the receptionist: the app then hides its section. */
    val receptionist: Receptionist? = null,
    /** Absent from a server older than Link AI: the app then hides the AI page's controls. */
    val ai: AiSettings? = null,
)

/** The quiet hours fields a PATCH changes: only the ones set are sent (LinkJson leaves nulls out). */
@Serializable
data class QuietHoursPatch(
    val mode: String? = null,
    val from: String? = null,
    val until: String? = null,
)

/** The battery care fields a PATCH changes: only the ones set are sent. */
@Serializable
data class BatteryCarePatch(
    val enabled: Boolean? = null,
    val limitPercent: Int? = null,
)

/** The transcripts field a PATCH changes. */
@Serializable
data class TranscriptsPatch(val enabled: Boolean? = null)

/**
 * PATCH /v1/settings: the version the change was made from and only the fields this phone
 * changed, in one group, so two phones changing different fields don't undo each other. A
 * version that isn't Link's is `409 settings_changed`.
 */
@Serializable
data class SettingsPatchRequest(
    val version: Long,
    val quietHours: QuietHoursPatch? = null,
    val batteryCare: BatteryCarePatch? = null,
    val transcripts: TranscriptsPatch? = null,
    val receptionist: ReceptionistPatch? = null,
    val ai: AiSettingsPatch? = null,
)

/** The `settings` event: the settings changed (on any phone); reload unless this is the version shown. */
@Serializable
data class SettingsEvent(val version: Long)
