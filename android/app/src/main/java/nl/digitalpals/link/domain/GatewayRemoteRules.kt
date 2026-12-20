package nl.digitalpals.link.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.GatewayCallTiming
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.GatewayLogs
import nl.digitalpals.link.api.GatewayTiming
import nl.digitalpals.link.domain.StatusRules.Tone

/**
 * Link › Link Gateway's Remote control, Gateway logs and Call timing (contract 4.10): every
 * label, confirm, result line and refusal, from the Gateway's `commands`, a command's state and
 * outcome, and the timing figures. Pure and unit tested; the screens only lay these out.
 */
object GatewayRemoteRules {
    // ---- the grid ------------------------------------------------------------------------------

    /** One button of the grid. [confirm]: it briefly takes calls and texts down, so a sheet asks first. */
    data class Button(val kind: String, val label: String, val confirm: Boolean)

    const val TITLE = "Remote control"

    /**
     * The buttons for the kinds Link says the Pixel can run now ([supported], in its order).
     * `check_update` reads “Update to 0.13.5” when [published] (the Gateway release on Link) is
     * newer than [running] (the Pixel's version), else “Check for update”. Kinds this app doesn't
     * know are left out.
     */
    fun buttons(supported: List<String>, running: String?, published: String?): List<Button> {
        val order = listOf(GatewayCommand.TEST_CALL, GatewayCommand.TEST_TEXT, GatewayCommand.RESTART, GatewayCommand.RECONNECT, GatewayCommand.CHECK_UPDATE, GatewayCommand.SEND_LOGS)
        return order.filter { it in supported && (it != GatewayCommand.TEST_CALL || DialingProfile.current.hasVoicemailShortcut) }.map { kind ->
            Button(
                kind,
                when (kind) {
                    GatewayCommand.TEST_CALL -> "Test call"
                    GatewayCommand.TEST_TEXT -> "Test text"
                    GatewayCommand.RESTART -> "Restart Gateway"
                    GatewayCommand.RECONNECT -> "Reconnect network"
                    GatewayCommand.CHECK_UPDATE -> updateLabel(running, published)
                    else -> "Send logs"
                },
                confirm = kind == GatewayCommand.RESTART || kind == GatewayCommand.RECONNECT,
            )
        }
    }

    /** “Update to 0.13.5” when Link has a newer Gateway than the Pixel runs, else “Check for update”. */
    fun updateLabel(running: String?, published: String?): String =
        if (Versions.older(running, published)) "Update to $published" else "Check for update"

    /** While nothing can be sent: offline, or another command still open. Null when the grid works. */
    fun gridNote(supported: List<String>, open: Boolean): String? = when {
        open -> "One at a time: the buttons work again when this one is done."
        supported.isEmpty() -> "The Pixel is offline: it hears commands again once it reports to Link."
        else -> null
    }

    /** The confirm sheet before [kind]: Restart and Reconnect take calls and texts down for a moment. */
    data class Confirm(val title: String, val body: String, val action: String)

    fun confirm(kind: String): Confirm? = when (kind) {
        GatewayCommand.RESTART -> Confirm(
            "Restart the Gateway?",
            "The Pixel restarts its calls and texts. For a few seconds calls can't reach it and texts wait. It only does this while no call or text is under way.",
            "Restart",
        )
        GatewayCommand.RECONNECT -> Confirm(
            "Reconnect the network?",
            "The Gateway turns airplane mode on for about 3 seconds to reconnect to the mobile network. Calls and texts can't reach it meanwhile. It only does this while no call or text is under way.",
            "Reconnect",
        )
        else -> null
    }

    // ---- the last command ----------------------------------------------------------------------

    /** The line under the grid: what the last command is doing, or how it went. */
    data class Result(val text: String, val tone: Tone, val open: Boolean, val logs: Boolean = false)

    /** Null without a command since Link started or the pairing began. */
    fun result(c: GatewayCommand?): Result? {
        c ?: return null
        val name = commandName(c.kind)
        return when (c.state) {
            GatewayCommand.PENDING -> Result("$name: waiting for the Pixel to pick it up…", Tone.NONE, open = true)
            GatewayCommand.SENT -> Result(
                when (c.kind) {
                    GatewayCommand.TEST_CALL -> "Test call: calling voicemail through the Pixel…"
                    GatewayCommand.TEST_TEXT -> "Test text: waiting for it to come back…"
                    else -> "$name: the Pixel is on it…"
                },
                Tone.NONE,
                open = true,
            )
            GatewayCommand.EXPIRED -> Result("$name: the Pixel didn't pick it up within 2 minutes", Tone.WARN, open = false)
            else -> Result(
                finished(c),
                if (good(c.outcome)) Tone.GOOD else Tone.WARN,
                open = false,
                logs = c.kind == GatewayCommand.SEND_LOGS && c.outcome == GatewayCommand.OUTCOME_DONE,
            )
        }
    }

    /** How a finished command went, as one line (“Test call answered after 3.2 s”, “Restart done”). */
    private fun finished(c: GatewayCommand): String {
        val o = c.outcome
        if (o == GatewayCommand.OUTCOME_BUSY) return "The Pixel was busy with a call: try again"
        if (o == GatewayCommand.OUTCOME_NO_REPLY) return "${commandName(c.kind)}: the Pixel didn't say how it went"
        return when (c.kind) {
            GatewayCommand.TEST_CALL -> when (o) {
                GatewayCommand.OUTCOME_ANSWERED -> c.answerMs?.let { "Test call answered after ${seconds(it)}" } ?: "Test call answered"
                GatewayCommand.OUTCOME_NO_ANSWER -> "Test call: no answer within 30 s"
                else -> "Test call failed"
            }
            GatewayCommand.TEST_TEXT -> when (o) {
                GatewayCommand.OUTCOME_DELIVERED -> c.roundTripMs?.let { "Test text came back after ${seconds(it)}" } ?: "Test text came back"
                GatewayCommand.OUTCOME_NOT_RECEIVED -> "Test text sent, but it didn't come back within 3 minutes"
                else -> "Test text failed"
            }
            GatewayCommand.RESTART -> if (o == GatewayCommand.OUTCOME_DONE) "Restart done" else "Restart failed"
            GatewayCommand.RECONNECT -> when (o) {
                GatewayCommand.OUTCOME_DONE -> "Network reconnected"
                GatewayCommand.OUTCOME_NO_ROOT -> "Reconnect needs the Pixel's root helper"
                else -> "Reconnect failed"
            }
            GatewayCommand.CHECK_UPDATE -> when (o) {
                GatewayCommand.OUTCOME_UP_TO_DATE -> "The Gateway is up to date"
                GatewayCommand.OUTCOME_UPDATE_WAITING -> "Update downloaded: it installs once the Pixel is idle"
                GatewayCommand.OUTCOME_UPDATE_INSTALLING -> "Update installing on the Pixel"
                GatewayCommand.OUTCOME_UNSUPPORTED -> "This Gateway build can't update itself"
                else -> "Update check failed"
            }
            GatewayCommand.SEND_LOGS -> if (o == GatewayCommand.OUTCOME_DONE) "Logs received" else "The Pixel couldn't send its logs"
            else -> if (good(o)) "Done" else "Didn't work"
        }
    }

    /** contract.GatewayCommandOutcome.Good: the command did what it was asked. */
    fun good(outcome: String?): Boolean = outcome in GOOD

    private val GOOD = setOf(
        GatewayCommand.OUTCOME_DONE, GatewayCommand.OUTCOME_UP_TO_DATE, GatewayCommand.OUTCOME_UPDATE_WAITING,
        GatewayCommand.OUTCOME_UPDATE_INSTALLING, GatewayCommand.OUTCOME_ANSWERED, GatewayCommand.OUTCOME_DELIVERED,
    )

    /** An outcome in a few words, for the event log (“answered”, “the Pixel was busy”). */
    fun outcomeWord(outcome: String?): String = when (outcome) {
        GatewayCommand.OUTCOME_DONE -> "done"
        GatewayCommand.OUTCOME_BUSY -> "the Pixel was busy"
        GatewayCommand.OUTCOME_NO_ROOT -> "no root helper on the Pixel"
        GatewayCommand.OUTCOME_FAILED -> "failed"
        GatewayCommand.OUTCOME_UP_TO_DATE -> "up to date"
        GatewayCommand.OUTCOME_UPDATE_WAITING -> "an update waits to install"
        GatewayCommand.OUTCOME_UPDATE_INSTALLING -> "an update is installing"
        GatewayCommand.OUTCOME_UNSUPPORTED -> "not on this Gateway"
        GatewayCommand.OUTCOME_ANSWERED -> "answered"
        GatewayCommand.OUTCOME_NO_ANSWER -> "no answer"
        GatewayCommand.OUTCOME_DELIVERED -> "came back"
        GatewayCommand.OUTCOME_NOT_RECEIVED -> "didn't come back"
        GatewayCommand.OUTCOME_NO_REPLY -> "the Pixel didn't reply"
        null -> "the Pixel didn't pick it up"
        else -> "finished"
    }

    /** A command's name at the start of a line: “Test call”, “Restart”. */
    fun commandName(kind: String): String = when (kind) {
        GatewayCommand.TEST_CALL -> "Test call"
        GatewayCommand.TEST_TEXT -> "Test text"
        GatewayCommand.RESTART -> "Restart"
        GatewayCommand.RECONNECT -> "Reconnect"
        GatewayCommand.CHECK_UPDATE -> "Update check"
        GatewayCommand.SEND_LOGS -> "Send logs"
        else -> "Command"
    }

    // ---- refusals ------------------------------------------------------------------------------

    const val CANT_REACH = "Can't reach Link."

    /** What a refused POST /v1/gateway/commands says, for every code of contract 4.10. */
    fun refusal(e: Throwable): String {
        val api = e as? ApiException ?: return CANT_REACH
        return when (api.code) {
            "gateway_offline" -> "The Pixel is offline, so it can't hear commands now."
            "gateway_busy" -> "The Pixel is busy with a call or another command: try again in a moment."
            "gateway_calls_off" -> "Calls through the Pixel aren't ready, so a test call can't run."
            "gateway_sms_off" -> "Texts through the Pixel aren't ready, so a test text can't run."
            "gateway_command_unsupported" -> "This Pixel or this Link can't do that."
            "gateway_number_unknown" -> "Link isn't told the line's own number, so it can't send a test text."
            "gateway_not_paired" -> "The Gateway was removed on another phone."
            "gateway_unavailable" -> "Link runs no Gateway now."
            "rate_limited" -> "Too many tries. Wait a moment."
            else -> if (api.httpStatus == 404) "This Link server has no remote control." else "Link couldn't send that to the Pixel."
        }
    }

    /** After these refusals the page reads Link again: what the Pixel can do has changed. */
    fun rereads(e: Throwable): Boolean = (e as? ApiException)?.code in REREAD

    private val REREAD = setOf("gateway_offline", "gateway_busy", "gateway_calls_off", "gateway_sms_off", "gateway_command_unsupported", "gateway_not_paired")

    // ---- Call timing ---------------------------------------------------------------------------

    const val TIMING_TITLE = "Call timing"
    const val TIMING_NONE = "No recent calls through the Pixel"

    /** The Care row's line: “Two-way audio after 1.4 s · jitter 12 ms”. */
    fun timingLine(t: GatewayTiming?): String {
        t ?: return "How fast calls through the Pixel connect"
        val parts = listOfNotNull(
            t.medianAudioMs?.let { "Two-way audio after ${seconds(it)}" },
            t.medianJitterMs?.let { "jitter $it ms" },
        )
        return when {
            parts.isNotEmpty() -> parts.joinToString(" · ").replaceFirstChar { it.uppercaseChar() }
            t.calls.isEmpty() -> TIMING_NONE
            else -> "Not measured yet"
        }
    }

    /** The page's medians, as two big figures: “1.3 s” and “10 ms”, “–” when none. */
    data class Medians(val audio: String, val jitter: String)

    fun medians(t: GatewayTiming): Medians = Medians(t.medianAudioMs?.let(::seconds) ?: "–", t.medianJitterMs?.let { "$it ms" } ?: "–")

    /** One recent call: “Incoming · Today 03:12” and its figures. */
    data class CallRow(val title: String, val line: String, val inbound: Boolean, val gapsWarn: Boolean)

    fun callRows(t: GatewayTiming, now: Instant, zone: ZoneId): List<CallRow> {
        val today = LocalDate.ofInstant(now, zone)
        return t.calls.map { c -> callRow(c, zone, today) }
    }

    private fun callRow(c: GatewayCallTiming, zone: ZoneId, today: LocalDate): CallRow {
        val inbound = c.direction != Direction.OUTBOUND.name.lowercase()
        val at = Timestamps.parse(c.at)
        val parts = listOfNotNull(
            c.ringMs?.let { "rings after ${seconds(it)}" },
            c.audioMs?.let { "two-way audio after ${seconds(it)}" },
            c.jitterMs?.let { "jitter $it ms" },
            c.gaps?.let { gaps(it) },
        )
        return CallRow(
            title = listOfNotNull(if (inbound) "Incoming" else "Outgoing", at?.let { People.dayTime(it, zone, today) }).joinToString(" · "),
            line = parts.joinToString(" · ").replaceFirstChar { it.uppercaseChar() }.ifEmpty { "Not measured" },
            inbound = inbound,
            gapsWarn = (c.gaps ?: 0) > 0,
        )
    }

    /** “no gaps”, “1 gap”, “3 gaps”: audio gaps over 40 ms. */
    fun gaps(n: Long): String = when (n) {
        0L -> "no gaps"
        1L -> "1 gap"
        else -> "$n gaps"
    }

    /** What the figures mean, under the list. */
    const val TIMING_HOW =
        "Ringing time starts when the call reaches the Pixel. Two-way audio measures the wait after answering. " +
            "Jitter measures how unevenly audio arrives. Gaps are breaks over 40 ms. " +
            "Link keeps up to 20 summaries across restarts and clears them when you unpair the Pixel."

    /** “3.2 s”, “820 ms” under a second. */
    fun seconds(ms: Long): String = when {
        ms < 1_000 -> "$ms ms"
        else -> String.format(Locale.ENGLISH, "%.1f s", ms / 1000.0)
    }

    // ---- Gateway logs --------------------------------------------------------------------------

    const val LOGS_TITLE = "Gateway logs"
    const val VIEW_LOGS = "View logs"
    const val LOGS_NONE = "No logs yet"
    const val LOGS_NONE_BODY = "Tap Send logs under Remote control: the Pixel uploads its recent lines, and they show here until Link restarts."

    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ENGLISH)

    /** The head line: “Received today 03:33 · Gateway 0.15.0”. */
    fun logsHead(logs: GatewayLogs, now: Instant, zone: ZoneId): String {
        val today = LocalDate.ofInstant(now, zone)
        val at = Timestamps.parse(logs.receivedAt)?.let { People.dayTimeInline(it, zone, today) }
        return listOfNotNull(at?.let { "Received $it" }, logs.appVersion?.let { "Gateway $it" }, "${logs.lines.size} lines").joinToString(" · ")
    }

    /** A line's time by the Pixel's clock, “02:10:04”. */
    fun lineTime(at: String, zone: ZoneId): String = Timestamps.parse(at)?.let { CLOCK.format(it.atZone(zone)) } ?: ""
}
