package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.api.ActivityEvent
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.domain.StatusRules.Tone

/**
 * Link's activity log (contract 4.17) in plain sentences: the Link tab's Activity and the Event
 * log page. An event holds fixed words, phone names and versions only, so every sentence comes
 * from its kind and fields; no number or text exists to show. Pure and unit tested.
 */
object ActivityRules {
    /** What the row's icon shows. */
    enum class Icon { QUIET_HOURS, BATTERY, TRANSCRIPTS, ASSISTANT, PIXEL, CALLS, MISSED_CALL, TEXTS, UPDATE, LINE, SIGNAL, TEXTS_LINE, PHONE, SERVER, RESTART, BACKUP, REMOTE, OTHER }

    /** One row: the sentence, when, and its icon and colour. [id] is the event's (the newest one for a pair). */
    data class Row(val id: String, val text: String, val time: String, val icon: Icon, val tone: Tone = Tone.NONE)

    /** The Link tab shows this many. */
    const val TAB_ROWS = 3

    /** The Event log asks for this many at a time. */
    const val PAGE = 50

    const val TITLE = "Event log"
    const val EMPTY = "Nothing has happened yet"
    const val EMPTY_BODY = "Settings changes, the line, the Pixel, the phones, restarts and backups show here."
    const val OLDER = "Show older"
    const val NEEDS_NEWER = "The event log needs a newer Link server"

    /** `gateway_call_missed`: a call the Gateway couldn't take to Link rang out on the Pixel. */
    const val CALL_MISSED = "A call rang only on the Pixel"

    /** The Server page's Event log row. */
    const val ROW_LINE = "Settings, the line, the Pixel, phones and backups"

    /**
     * The rows for [events] (newest first, as Link sends them). A line issue that came back is
     * one row, at its return, with how long it lasted (“The Pixel had no service for 5 min”);
     * its `line_down` is then left out. [selfName] is this phone's name: its own changes read
     * “This phone …”.
     */
    fun rows(events: List<ActivityEvent>, selfName: String?, now: Instant, zone: ZoneId): List<Row> {
        val today = LocalDate.ofInstant(now, zone)
        val paired = HashSet<String>()
        val downFor = HashMap<String, Duration>()
        for ((i, e) in events.withIndex()) {
            if (e.kind != ActivityEvent.LINE_RESTORED || e.issue == null) continue
            // The nearest older down of the same issue, with no other return of it in between.
            for (j in i + 1 until events.size) {
                val o = events[j]
                if (o.issue != e.issue) continue
                if (o.kind == ActivityEvent.LINE_RESTORED) break
                if (o.kind == ActivityEvent.LINE_DOWN && o.id !in paired) {
                    val a = Timestamps.parse(o.at)
                    val b = Timestamps.parse(e.at)
                    if (a != null && b != null && !b.isBefore(a)) {
                        paired += o.id
                        downFor[e.id] = Duration.between(a, b)
                    }
                    break
                }
            }
        }
        return events.filter { it.id !in paired }.map { e ->
            val at = Timestamps.parse(e.at)
            Row(
                id = e.id,
                text = sentence(e, selfName, downFor[e.id]),
                time = at?.let { People.dayTime(it, zone, today) }.orEmpty(),
                icon = icon(e),
                tone = tone(e, downFor.containsKey(e.id)),
            )
        }
    }

    /** Who made a change: “This phone”, or the phone's name then; null when Link itself did. */
    fun who(by: String?, selfName: String?): String? {
        val b = by?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (selfName != null && b == selfName.trim()) "This phone" else b
    }

    /**
     * The sentence for [e]. A phone's change starts with the phone (“iPhone turned quiet hours
     * on”); Link's own events say what happened (“Gateway updated to 0.13.4”). [downFor]: how
     * long a returned line issue lasted, when its start is known.
     */
    fun sentence(e: ActivityEvent, selfName: String? = null, downFor: Duration? = null): String {
        val who = who(e.by, selfName)
        fun by(withWho: String, without: String) = if (who != null) "$who $withWho" else without
        val phone = e.phone?.trim()?.takeIf { it.isNotEmpty() } ?: "A phone"
        return when (e.kind) {
            ActivityEvent.QUIET_HOURS_ON -> by("turned quiet hours on", "Quiet hours turned on")
            ActivityEvent.QUIET_HOURS_OFF -> by("turned quiet hours off", "Quiet hours turned off")
            ActivityEvent.QUIET_HOURS_SCHEDULED -> by("scheduled quiet hours", "Quiet hours scheduled")
            ActivityEvent.QUIET_HOURS_CHANGED -> by("changed the quiet hours", "Quiet hours changed")
            ActivityEvent.BATTERY_CARE_ON -> by("turned the Pixel's battery care on", "Battery care turned on")
            ActivityEvent.BATTERY_CARE_OFF -> by("turned the Pixel's battery care off", "Battery care turned off")
            ActivityEvent.BATTERY_CARE_CHANGED -> by("changed the Pixel's charge limit", "Battery care changed")
            ActivityEvent.TRANSCRIPTS_ON -> by("turned transcripts on", "Transcripts turned on")
            ActivityEvent.TRANSCRIPTS_OFF -> by("turned transcripts off", "Transcripts turned off")
            ActivityEvent.RECEPTIONIST_ON -> by("turned the assistant on", "Assistant turned on")
            ActivityEvent.RECEPTIONIST_OFF -> by("turned the assistant off", "Assistant turned off")
            ActivityEvent.RECEPTIONIST_CHANGED -> by("changed the assistant's settings", "Assistant settings changed")
            ActivityEvent.GATEWAY_PAIRED -> "A Pixel was paired as the Gateway"
            ActivityEvent.GATEWAY_REMOVED -> "The Gateway was removed"
            ActivityEvent.GATEWAY_CALLS_ON -> "Calls through the Pixel turned on"
            ActivityEvent.GATEWAY_CALLS_OFF -> "Calls through the Pixel turned off"
            ActivityEvent.GATEWAY_SMS_ON -> "Texts through the Pixel turned on"
            ActivityEvent.GATEWAY_SMS_OFF -> "Texts through the Pixel turned off"
            ActivityEvent.GATEWAY_UPDATED -> e.version?.let { "Gateway updated to $it" } ?: "Gateway updated"
            ActivityEvent.GATEWAY_CALL_MISSED -> CALL_MISSED
            ActivityEvent.GATEWAY_WARNING -> "The Pixel reported a power or settings problem"
            ActivityEvent.GATEWAY_RECOVERED -> "The Pixel warning cleared"
            ActivityEvent.LINE_DOWN -> lineDown(e.issue)
            ActivityEvent.LINE_RESTORED -> lineRestored(e.issue, downFor)
            ActivityEvent.PHONE_ADDED -> by("added $phone", "$phone was added")
            ActivityEvent.PHONE_REMOVED -> by("removed $phone", "$phone was removed")
            ActivityEvent.PHONE_DISABLED -> by("paused $phone", "$phone was paused")
            ActivityEvent.PHONE_ENABLED -> by("turned $phone back on", "$phone was turned back on")
            ActivityEvent.PHONE_RENAMED -> by("renamed a phone to $phone", "A phone was renamed to $phone")
            ActivityEvent.SERVER_STARTED -> e.version?.let { "Link server $it started" } ?: "Link server started"
            ActivityEvent.SERVER_RESTART -> when (e.target) {
                RestartTarget.ASTERISK -> by("restarted Asterisk", "Asterisk restarted")
                else -> by("restarted the call service", "Call service restarted")
            }
            ActivityEvent.BACKUP_OK -> "Backup made"
            ActivityEvent.BACKUP_FAILED -> "Backup failed"
            ActivityEvent.GATEWAY_COMMAND -> command(e.command, e.outcome, who)
            else -> by("changed something on Link", "Something changed on Link")
        }
    }

    private fun lineDown(issue: String?): String = when (issue) {
        LineAlerts.TRUNK_UNREGISTERED -> "The Pixel lost its connection to Link for calls"
        LineAlerts.ASTERISK_UNREACHABLE -> "Link lost its phone system"
        LineAlerts.SMS_UNAVAILABLE -> "Texts stopped working"
        LineAlerts.GATEWAY_NO_SERVICE -> "The Pixel lost mobile service"
        else -> "The line went down"
    }

    private fun lineRestored(issue: String?, downFor: Duration?): String {
        val d = downFor?.let { RecentsRules.duration(it) }
        return when (issue) {
            LineAlerts.TRUNK_UNREGISTERED -> d?.let { "The line was down for $it" } ?: "The line is connected again"
            LineAlerts.ASTERISK_UNREACHABLE -> d?.let { "Link was without its phone system for $it" } ?: "Link reaches its phone system again"
            LineAlerts.SMS_UNAVAILABLE -> d?.let { "Texts didn't work for $it" } ?: "Texts work again"
            LineAlerts.GATEWAY_NO_SERVICE -> d?.let { "The Pixel had no service for $it" } ?: "The Pixel has service again"
            else -> d?.let { "The line was down for $it" } ?: "The line works again"
        }
    }

    /** `gateway_command`: what was asked and how it went (“Test call: answered”, “iPhone asked for a Gateway restart: done”). */
    private fun command(kind: String?, outcome: String?, who: String?): String {
        val (asked, title) = when (kind) {
            GatewayCommand.RESTART -> "a Gateway restart" to "Gateway restart"
            GatewayCommand.RECONNECT -> "a network reconnect" to "Network reconnect"
            GatewayCommand.CHECK_UPDATE -> "an update check" to "Update check"
            GatewayCommand.SEND_LOGS -> "the Pixel's logs" to "Logs from the Pixel"
            GatewayCommand.TEST_CALL -> "a test call" to "Test call"
            GatewayCommand.TEST_TEXT -> "a test text" to "Test text"
            else -> "a command on the Pixel" to "Command on the Pixel"
        }
        val how = GatewayRemoteRules.outcomeWord(outcome)
        return if (who != null) "$who asked for $asked: $how" else "$title: $how"
    }

    fun icon(e: ActivityEvent): Icon = when (e.kind) {
        ActivityEvent.QUIET_HOURS_ON, ActivityEvent.QUIET_HOURS_OFF, ActivityEvent.QUIET_HOURS_SCHEDULED, ActivityEvent.QUIET_HOURS_CHANGED -> Icon.QUIET_HOURS
        ActivityEvent.BATTERY_CARE_ON, ActivityEvent.BATTERY_CARE_OFF, ActivityEvent.BATTERY_CARE_CHANGED -> Icon.BATTERY
        ActivityEvent.TRANSCRIPTS_ON, ActivityEvent.TRANSCRIPTS_OFF -> Icon.TRANSCRIPTS
        ActivityEvent.RECEPTIONIST_ON, ActivityEvent.RECEPTIONIST_OFF, ActivityEvent.RECEPTIONIST_CHANGED -> Icon.ASSISTANT
        ActivityEvent.GATEWAY_PAIRED, ActivityEvent.GATEWAY_REMOVED, ActivityEvent.GATEWAY_WARNING, ActivityEvent.GATEWAY_RECOVERED -> Icon.PIXEL
        ActivityEvent.GATEWAY_CALLS_ON, ActivityEvent.GATEWAY_CALLS_OFF -> Icon.CALLS
        ActivityEvent.GATEWAY_SMS_ON, ActivityEvent.GATEWAY_SMS_OFF -> Icon.TEXTS
        ActivityEvent.GATEWAY_UPDATED -> Icon.UPDATE
        ActivityEvent.GATEWAY_CALL_MISSED -> Icon.MISSED_CALL
        ActivityEvent.LINE_DOWN, ActivityEvent.LINE_RESTORED -> when (e.issue) {
            LineAlerts.GATEWAY_NO_SERVICE -> Icon.SIGNAL
            LineAlerts.SMS_UNAVAILABLE -> Icon.TEXTS_LINE
            else -> Icon.LINE
        }
        ActivityEvent.PHONE_ADDED, ActivityEvent.PHONE_REMOVED, ActivityEvent.PHONE_DISABLED, ActivityEvent.PHONE_ENABLED, ActivityEvent.PHONE_RENAMED -> Icon.PHONE
        ActivityEvent.SERVER_STARTED -> Icon.SERVER
        ActivityEvent.SERVER_RESTART -> Icon.RESTART
        ActivityEvent.BACKUP_OK, ActivityEvent.BACKUP_FAILED -> Icon.BACKUP
        ActivityEvent.GATEWAY_COMMAND -> Icon.REMOTE
        else -> Icon.OTHER
    }

    /** Red for what went wrong and isn't back yet; amber for a command that didn't work or a call that rang only on the Pixel. */
    fun tone(e: ActivityEvent, cameBack: Boolean = false): Tone = when (e.kind) {
        ActivityEvent.GATEWAY_CALL_MISSED, ActivityEvent.GATEWAY_WARNING -> Tone.WARN
        ActivityEvent.GATEWAY_RECOVERED -> Tone.GOOD
        ActivityEvent.LINE_DOWN -> Tone.BAD
        ActivityEvent.BACKUP_FAILED -> Tone.BAD
        ActivityEvent.LINE_RESTORED -> if (cameBack) Tone.NONE else Tone.GOOD
        ActivityEvent.GATEWAY_COMMAND -> if (GatewayRemoteRules.good(e.outcome)) Tone.NONE else Tone.WARN
        else -> Tone.NONE
    }
}
