package nl.digitalpals.link.domain

import java.time.ZoneId
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch

/**
 * Quiet hours (docs/server-settings.md, section A): the merge and checks of a PATCH, a
 * port of contract.MergeQuietHours tested against the `patch_cases` of
 * server/callsvc/contract/testdata/settings_rules.json, and every word the app shows
 * about them. Whether they apply now ([QuietHours.active]) and when that changes
 * ([QuietHours.changesAt]) are Link's answers: the app never works them out.
 */
object QuietHoursRules {
    /** The stored quiet hours group, without Link's read-only fields. */
    data class Group(val mode: String, val from: String, val until: String)

    /** Why a change can't be made. */
    enum class Problem { NOTHING, MODE, TIME, SAME }

    sealed interface Merge {
        /** The group after the change. */
        data class Ok(val group: Group) : Merge

        /** `422 invalid_field` on [field]. */
        data class Invalid(val field: String, val problem: Problem) : Merge
    }

    const val FIELD = "quiet_hours"
    const val FIELD_MODE = "quiet_hours.mode"
    const val FIELD_FROM = "quiet_hours.from"
    const val FIELD_UNTIL = "quiet_hours.until"

    /** contract.SettingsTimeZone: every wall-clock time of the settings is in it. */
    val DEFAULT_ZONE: ZoneId = ZoneId.of("Europe/Amsterdam")

    /** Exactly two digits, a colon and two digits, 00:00 to 23:59. */
    private val TIME = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")

    fun validTime(s: String): Boolean = TIME.matches(s)

    fun group(q: QuietHours): Group = Group(q.mode, q.from, q.until)

    /**
     * [patch] merged into [stored] and checked, in the call service's order: an absent or
     * empty patch, the mode, from, until, then a merged from equal to until.
     */
    fun merge(stored: Group, patch: QuietHoursPatch?): Merge {
        if (patch == null || (patch.mode == null && patch.from == null && patch.until == null)) {
            return Merge.Invalid(FIELD, Problem.NOTHING)
        }
        if (patch.mode != null && patch.mode !in QuietHours.MODES) return Merge.Invalid(FIELD_MODE, Problem.MODE)
        if (patch.from != null && !validTime(patch.from)) return Merge.Invalid(FIELD_FROM, Problem.TIME)
        if (patch.until != null && !validTime(patch.until)) return Merge.Invalid(FIELD_UNTIL, Problem.TIME)
        val merged = Group(patch.mode ?: stored.mode, patch.from ?: stored.from, patch.until ?: stored.until)
        if (merged.from == merged.until) return Merge.Invalid(FIELD_UNTIL, Problem.SAME)
        return Merge.Ok(merged)
    }

    /** What the screen says when a change can't be made. */
    fun refusal(problem: Problem): String = when (problem) {
        Problem.SAME -> SAME_TIMES
        Problem.TIME -> "That time can't be used."
        Problem.MODE -> "Link doesn't know that choice. Update the app."
        Problem.NOTHING -> "Nothing changed."
    }

    /**
     * Link's `422 invalid_field` for [field], worded for [stored] with [patch]: the checks
     * run again here, so “Start and end can't be the same.” shows when that is the reason.
     */
    fun refusal(field: String?, stored: Group?, patch: QuietHoursPatch): String {
        val local = stored?.let { merge(it, patch) as? Merge.Invalid }
        if (local != null && local.field == field) return refusal(local.problem)
        return when (field) {
            FIELD_FROM, FIELD_UNTIL -> refusal(Problem.TIME)
            FIELD_MODE -> refusal(Problem.MODE)
            else -> NOT_TAKEN
        }
    }

    /** The zone of the settings' times: the answer's own, else contract.SettingsTimeZone. */
    fun zone(timeZone: String?): ZoneId =
        timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: DEFAULT_ZONE

    /** The mode's name: “Off”, “On”, “Scheduled”. */
    fun modeLabel(mode: String): String = when (mode) {
        QuietHours.ON -> "On"
        QuietHours.SCHEDULED -> "Scheduled"
        else -> "Off"
    }

    /** Under each choice. */
    fun modeHint(mode: String): String = when (mode) {
        QuietHours.ON -> "Until you turn it off"
        QuietHours.SCHEDULED -> "Every day, at the hours below"
        else -> "Your phones ring as usual"
    }

    /** “22:30–07:00” (an en dash). */
    fun range(from: String, until: String): String = "$from–$until"

    /** Settings › Ringing: “Off”, “On” or “22:30–07:00”. */
    fun summary(q: QuietHours): String = when (q.mode) {
        QuietHours.ON -> "On"
        QuietHours.SCHEDULED -> range(q.from, q.until)
        QuietHours.OFF -> "Off"
        else -> if (q.active) "On" else "Off"
    }

    /**
     * The screen's status: “On now”, “On until 07:00”, “Starts at 22:30”, or none when off.
     * The time is [QuietHours.changesAt] in [zone] (the settings' zone, not the phone's);
     * without it, the schedule's own end or start.
     */
    fun statusLine(q: QuietHours, zone: ZoneId): String? = when (q.mode) {
        QuietHours.ON -> ON_NOW
        QuietHours.SCHEDULED -> {
            val at = Timestamps.parse(q.changesAt)?.let { Timestamps.hhmm(it, zone) }
            if (q.active) "On until ${at ?: q.until}" else "Starts at ${at ?: q.from}"
        }
        QuietHours.OFF -> null
        else -> if (q.active) ON_NOW else null
    }

    /** “22:30” as hour and minute, for the time picker. */
    fun parts(time: String): Pair<Int, Int>? {
        if (!validTime(time)) return null
        return time.substring(0, 2).toInt() to time.substring(3, 5).toInt()
    }

    /** Hour and minute as `HH:MM`. */
    fun time(hour: Int, minute: Int): String {
        require(hour in 0..23 && minute in 0..59) { "not a time" }
        return String(charArrayOf('0' + hour / 10, '0' + hour % 10, ':', '0' + minute / 10, '0' + minute % 10))
    }

    const val TITLE = "Quiet hours"
    const val ON_NOW = "On now"
    const val FOOTNOTE = "Only Favourites can ring through if you allow it. Other calls go to the assistant or voicemail. " +
        "The assistant's messages wait in Recents without a notification. Texts still arrive."
    const val SAME_TIMES = "Start and end can't be the same."
    const val CHANGED_ELSEWHERE = "Changed on another phone. Try again."
    const val NOT_TAKEN = "Link didn't take the change. Try again."
    const val CANT_REACH = "Can't reach Link. Try again."
    const val PAUSED = "This phone is paused on the server."
}
