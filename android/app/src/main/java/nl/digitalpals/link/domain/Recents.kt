package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import nl.digitalpals.link.api.DeviceCallState
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryOutcome
import nl.digitalpals.link.api.Presentation

enum class RowIcon {
    IN, OUT, MISSED, OUT_MISSED, DECLINED,

    /** The assistant answered and no phone took the call (contract 4.16). */
    ASSISTANT,
}

/** One row of the Recents list (board 3), built only from /v1/history fields. */
data class RecentRow(
    val callId: String,
    val title: String,
    val subtitle: String,
    val detail: String,
    val icon: RowIcon,
    val missed: Boolean,
    val unseen: Boolean,
    /** E.164 (or 1233) to call back; null for withheld numbers. */
    val callBack: String?,
    val dayLabel: String,
    /** Under a contact's name: the number and its label (“06 1234 5678 · Mobile”), shown in the expanded row. */
    val numberLine: String? = null,
    /** Calls folded into this row ([RecentsRules.fold]): “Anna de Vries (2)”. */
    val count: Int = 1,
    /** Every call of a folded row, newest first: “21:04 · rang 24 s · the caller hung up”. */
    val calls: List<String> = emptyList(),
    /** The call ids folded into this row, newest first ([callId] is the first). */
    val callIds: List<String> = listOf(callId),
    /** The name is a contact's (the avatar shows initials, else a person glyph). */
    val contact: Boolean = false,
    /** The row's quiet transcript mark ([TranscriptRules.mark]): ready, transcribing, or none. */
    val transcript: TranscriptMark? = null,
    /** Each call's transcript state, in [callIds] order: null for a call without one. */
    val transcripts: List<String?> = listOf(null),
    /** Each call's assistant outcome ([nl.digitalpals.link.api.AssistantOutcome]), in [callIds] order: null when it didn't answer. */
    val assistant: List<String?> = listOf(null),
    /** The assistant took an urgent message on one of the row's calls. */
    val urgent: Boolean = false,
    /** What the caller told the assistant (its message's reason), newest call first: the row's violet summary. */
    val assistantReason: String? = null,
    /** The Pixel labelled one of the row's calls as suspected spam (contract 4.19): shown beside the title. */
    val suspectedSpam: Boolean = false,
) {
    /**
     * The call ids whose detail can open, newest first: a transcript in any state, or a call the
     * assistant answered (its message shows there).
     */
    val transcriptCallIds: List<String>
        get() = callIds.filterIndexed { i, _ -> transcripts.getOrNull(i) != null || assistant.getOrNull(i) != null }
}

data class RecentsSection(val label: String, val rows: List<RecentRow>)

object RecentsRules {
    private fun parseInstant(iso: String?): Instant? = Timestamps.parse(iso)

    /** An entry's times, read once for everything a list needs from them. */
    private class Times(e: HistoryEntry) {
        val started: Instant? = parseInstant(e.startedAt)
        val ended: Instant? = parseInstant(e.endedAt)
        val answered: Instant? = e.answeredAt?.let(::parseInstant)
    }

    /** Missed here: an inbound miss this phone didn't decline itself (design README section 6). */
    fun countsAsMissed(e: HistoryEntry): Boolean =
        e.outcomeValue == HistoryOutcome.MISSED && e.deviceValue != DeviceCallState.DECLINED

    fun unseen(e: HistoryEntry, seenUpTo: Instant?): Boolean {
        if (!countsAsMissed(e)) return false
        if (seenUpTo == null) return true
        val ended = parseInstant(e.endedAt) ?: return false
        return ended.isAfter(seenUpTo)
    }

    private fun unseen(e: HistoryEntry, t: Times, missed: Boolean, seenUpTo: Instant?): Boolean {
        if (!missed) return false
        if (seenUpTo == null) return true
        val ended = t.ended ?: return false
        return ended.isAfter(seenUpTo)
    }

    fun unseenCount(entries: List<HistoryEntry>, seenUpTo: Instant?): Int = entries.count { unseen(it, seenUpTo) }

    /**
     * Each row's summary line (contract 4.6, `summary`), by the row's call id: the newest of its
     * calls that has one. A row without one isn't in the map.
     */
    fun summaries(rows: List<RecentRow>, entries: List<HistoryEntry>): Map<String, String> {
        val byCall = HashMap<String, String>()
        for (e in entries) e.summary?.takeIf { it.isNotBlank() }?.let { byCall[e.callId] = it }
        if (byCall.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (r in rows) r.callIds.firstNotNullOfOrNull { byCall[it] }?.let { out[r.callId] = it }
        return out
    }

    fun row(
        e: HistoryEntry,
        selfDeviceId: String?,
        seenUpTo: Instant?,
        zone: ZoneId,
        today: LocalDate,
        contacts: ContactLookup = ContactLookup.NONE,
    ): RecentRow = row(e, Times(e), selfDeviceId, seenUpTo, zone, today, contacts, DayLabels(today))

    private fun row(
        e: HistoryEntry,
        t: Times,
        selfDeviceId: String?,
        seenUpTo: Instant?,
        zone: ZoneId,
        today: LocalDate,
        contacts: ContactLookup,
        labels: DayLabels,
    ): RecentRow {
        val started = t.started ?: Instant.EPOCH
        val ended = t.ended ?: started
        val answered = t.answered
        val time = Timestamps.hhmm(started, zone)
        val who = e.handledBy?.let { if (it.deviceId == selfDeviceId) "This phone" else it.name }
        val talk = answered?.let { duration(Duration.between(it, ended)) }
        val reason = e.endReasonValue
        val number = e.remote.shownNumber
        val outcome = e.outcomeValue
        val device = e.deviceValue
        val missed = outcome == HistoryOutcome.MISSED && device != DeviceCallState.DECLINED
        val assistant = e.assistant
        // A call the assistant put through and a phone took: said first.
        val putThrough = if (outcome == HistoryOutcome.ANSWERED && assistant != null) ReceptionistRules.outcome(assistant.outcome, null) else null

        val (icon, subtitle) = when (outcome) {
            HistoryOutcome.ANSWERED ->
                RowIcon.IN to listOfNotNull(putThrough, if (who == "This phone") "This phone" else who?.let { "Answered on $it" }, time, talk).joinToString(" · ")
            HistoryOutcome.MISSED ->
                if (device == DeviceCallState.DECLINED) RowIcon.DECLINED to "Declined on this phone · $time"
                else RowIcon.MISSED to listOfNotNull("Missed", time, missedSuffix(reason)).joinToString(" · ")
            HistoryOutcome.DECLINED -> RowIcon.DECLINED to "Declined · $time"
            HistoryOutcome.COMPLETED -> RowIcon.OUT to listOfNotNull(who ?: "Outgoing", time, talk).joinToString(" · ")
            HistoryOutcome.NOT_CONNECTED -> RowIcon.OUT_MISSED to listOfNotNull(who ?: "Outgoing", time, notConnected(reason)).joinToString(" · ")
            HistoryOutcome.ASSISTANT ->
                RowIcon.ASSISTANT to listOf(ReceptionistRules.outcome(assistant?.outcome.orEmpty(), assistant?.message), time).joinToString(" · ")
            HistoryOutcome.UNKNOWN -> (if (e.directionValue == Direction.OUTBOUND) RowIcon.OUT else RowIcon.IN) to time
        }
        val rang = duration(Duration.between(started, answered ?: ended))
        val day = Timestamps.epochDay(started, zone)
        val detail = when {
            // Quiet hours: no phone rang; the caller went to voicemail.
            missed && reason == EndReason.QUIET_HOURS -> "Didn't ring · quiet hours"
            // The assistant was to answer and couldn't (contract 4.16): phones may not have rung.
            // The subtitle says so once (“Missed · assistant couldn't answer”); this says when.
            missed && reason == EndReason.ASSISTANT_FAILED && assistant == null -> "${labels.full(day)}, $time"
            missed -> listOfNotNull("Rang $rang", CallRules.reasonText(reason)).joinToString(" · ")
            assistant != null && talk == null -> "${labels.full(day)}, $time · ${ReceptionistRules.callLine(assistant.outcome)}"
            assistant != null -> "${labels.full(day)}, $time · talked $talk · ${ReceptionistRules.callLine(assistant.outcome)}"
            talk != null -> "${labels.full(day)}, $time · talked $talk"
            else -> listOfNotNull("${labels.full(day)}, $time", CallRules.reasonText(reason)).joinToString(" · ")
        }
        val contact = number?.let(contacts::find)
        return RecentRow(
            callId = e.callId,
            title = contact?.name ?: titleFor(number, e.remote.presentationValue),
            subtitle = subtitle,
            detail = detail,
            icon = icon,
            missed = missed,
            unseen = unseen(e, t, missed, seenUpTo),
            callBack = number,
            dayLabel = labels.full(day),
            numberLine = if (contact != null && number != null) PhoneFormat.numberLine(number, contact.label) else null,
            calls = listOf(callLine(e, t, zone)),
            contact = contact != null,
            transcript = TranscriptRules.mark(e),
            transcripts = listOf(e.transcript),
            assistant = listOf(assistant?.outcome),
            urgent = ReceptionistRules.urgent(e),
            assistantReason = ReceptionistRules.reason(e),
            suspectedSpam = e.suspectedSpam == true,
        )
    }

    /** One call of a folded row: “21:04 · rang 24 s · the caller hung up”, “19:30 · talked 3 min”. */
    fun callLine(e: HistoryEntry, zone: ZoneId): String = callLine(e, Times(e), zone)

    private fun callLine(e: HistoryEntry, t: Times, zone: ZoneId): String {
        val started = t.started ?: Instant.EPOCH
        val ended = t.ended ?: started
        val time = Timestamps.hhmm(started, zone)
        val talk = t.answered?.let { duration(Duration.between(it, ended)) }
        val reason = CallRules.reasonText(e.endReasonValue)
        val rest = when {
            countsAsMissed(e) && e.endReasonValue == EndReason.QUIET_HOURS -> listOf("didn't ring", "quiet hours")
            countsAsMissed(e) && e.endReasonValue == EndReason.ASSISTANT_FAILED && e.assistant == null -> listOfNotNull(reason)
            countsAsMissed(e) -> listOfNotNull("rang " + duration(Duration.between(started, ended)), reason)
            e.assistant != null -> listOfNotNull(talk?.let { "talked $it" }, ReceptionistRules.callLine(e.assistant.outcome))
            talk != null -> listOf("talked $talk")
            else -> listOfNotNull(reason)
        }
        // A folded row's labelled call says which one it was (contract 4.19).
        val spam = if (e.suspectedSpam == true) listOf(ReceptionistRules.SUSPECTED_SPAM_LINE) else emptyList()
        return (listOf(time) + rest + spam).joinToString(" · ")
    }

    /**
     * FoldHistory (a port of the call service's contract.FoldHistory, tested against
     * server/callsvc/contract/testdata/recents_folding.json): consecutive entries fold
     * into one row when they share the remote number (never a withheld one), the
     * direction, the outcome, `device`, and the local calendar day of `started_at`.
     */
    fun fold(entries: List<HistoryEntry>, zone: ZoneId): List<List<HistoryEntry>> =
        foldIndices(entries, entries.map(::Times), zone).map { group -> group.map { entries[it] } }

    /** [fold] by position in [entries], with each entry's times read once ([times]). */
    private fun foldIndices(entries: List<HistoryEntry>, times: List<Times>, zone: ZoneId): List<IntArray> {
        val out = ArrayList<IntArray>()
        var groupStart = -1
        var firstNumber: String? = null
        var firstDay: Long? = null
        var count = 0
        fun close() {
            if (groupStart >= 0) out += IntArray(count) { groupStart + it }
        }
        for (i in entries.indices) {
            val e = entries[i]
            val day = times[i].started?.let { Timestamps.epochDay(it, zone) }
            if (groupStart >= 0) {
                val first = entries[groupStart]
                // The local day of started_at; two that don't read count as the same day (as before).
                if (firstNumber != null && firstNumber == number(e) &&
                    first.direction == e.direction && first.outcome == e.outcome && first.device == e.device &&
                    firstDay == day
                ) {
                    count++
                    continue
                }
                close()
            }
            groupStart = i
            firstNumber = number(e)
            firstDay = day
            count = 1
        }
        close()
        return out
    }

    /** The number entries fold on (contract historyFolds): shown, never withheld. */
    private fun number(e: HistoryEntry): String? =
        e.remote.number?.takeIf { e.remote.presentationValue == Presentation.ALLOWED && it.isNotEmpty() }

    /** One row for a folded group (newest first): the newest call's row, the count, unseen if any is. */
    fun foldedRow(
        group: List<HistoryEntry>,
        selfDeviceId: String?,
        seenUpTo: Instant?,
        zone: ZoneId,
        today: LocalDate,
        contacts: ContactLookup = ContactLookup.NONE,
    ): RecentRow = foldedRow(group, group.map(::Times), selfDeviceId, seenUpTo, zone, today, contacts, DayLabels(today))

    private fun foldedRow(
        group: List<HistoryEntry>,
        times: List<Times>,
        selfDeviceId: String?,
        seenUpTo: Instant?,
        zone: ZoneId,
        today: LocalDate,
        contacts: ContactLookup,
        labels: DayLabels,
    ): RecentRow {
        val base = row(group.first(), times.first(), selfDeviceId, seenUpTo, zone, today, contacts, labels)
        if (group.size == 1) return base
        return base.copy(
            count = group.size,
            unseen = group.indices.any { unseen(group[it], times[it], countsAsMissed(group[it]), seenUpTo) },
            calls = group.indices.map { callLine(group[it], times[it], zone) },
            callIds = group.map { it.callId },
            transcript = TranscriptRules.mark(group),
            transcripts = group.map { it.transcript },
            assistant = group.map { it.assistant?.outcome },
            urgent = group.any(ReceptionistRules::urgent),
            assistantReason = group.firstNotNullOfOrNull(ReceptionistRules::reason),
            // Folding ignores the label (contract.FoldHistory); the row shows it when any call has it.
            suspectedSpam = group.any { it.suspectedSpam == true },
        )
    }

    fun sections(
        entries: List<HistoryEntry>,
        selfDeviceId: String?,
        seenUpTo: Instant?,
        zone: ZoneId,
        today: LocalDate,
        missedOnly: Boolean,
        contacts: ContactLookup = ContactLookup.NONE,
        /** Search: only calls whose contact name or number matches (fold within what's left). */
        query: String = "",
    ): List<RecentsSection> {
        val q = if (query.isBlank()) null else ContactSearch.Query(query)
        val kept = entries.filter { (!missedOnly || countsAsMissed(it)) && (q == null || matches(it, q, contacts)) }
        val times = kept.map(::Times)
        val labels = DayLabels(today)
        val bySection = LinkedHashMap<String, MutableList<RecentRow>>()
        for (group in foldIndices(kept, times, zone)) {
            val row = foldedRow(group.map { kept[it] }, group.map { times[it] }, selfDeviceId, seenUpTo, zone, today, contacts, labels)
            bySection.getOrPut(row.dayLabel) { ArrayList() } += row
        }
        return bySection.map { (label, rows) -> RecentsSection(label, rows) }
    }

    /** Recents search: the contact's name ([ContactSearch.name]) or the number ([ContactSearch.number]). */
    fun matches(e: HistoryEntry, query: String, contacts: ContactLookup): Boolean = matches(e, ContactSearch.Query(query), contacts)

    private fun matches(e: HistoryEntry, q: ContactSearch.Query, contacts: ContactLookup): Boolean {
        val number = e.remote.shownNumber ?: return false
        if (q.number(ContactNumber.key(number))) return true
        val name = contacts.find(number)?.name ?: if (number == NumberRules.VOICEMAIL) PhoneFormat.VOICEMAIL_NAME else null
        return name != null && q.name(name)
    }

    /** [dayLabel] per epoch day, each worked out once in a list. */
    private class DayLabels(private val today: LocalDate) {
        private val full = HashMap<Long, String>()

        fun full(day: Long): String = full.getOrPut(day) { dayLabel(LocalDate.ofEpochDay(day), today) }
    }

    fun titleFor(number: String?, presentation: Presentation): String = when {
        number != null -> PhoneFormat.display(number)
        presentation == Presentation.RESTRICTED -> "Withheld number"
        else -> "Unknown number"
    }

    private fun missedSuffix(reason: EndReason?): String? = when (reason) {
        EndReason.NO_DEVICES -> "no phone reachable"
        EndReason.LINE_BUSY -> "line busy"
        EndReason.ANSWER_FAILED, EndReason.CANCELLED -> "answering didn't connect"
        EndReason.SERVICE_RESTART -> "server restarted"
        EndReason.QUIET_HOURS -> "quiet hours"
        EndReason.ASSISTANT_FAILED -> "assistant couldn't answer"
        else -> null
    }

    private fun notConnected(reason: EndReason?): String = when (reason) {
        EndReason.REMOTE_BUSY -> "busy"
        EndReason.TIMEOUT -> "no answer"
        EndReason.CANCELLED -> "cancelled"
        else -> "couldn't connect"
    }

    /** "45 s", "3 min", "1 h 05 min". */
    fun duration(d: Duration): String {
        val s = d.seconds.coerceAtLeast(0)
        if (s < 60) return "$s s"
        val mins = (s + 30) / 60
        return if (mins < 60) "$mins min" else "%d h %02d min".format(Locale.ENGLISH, mins / 60, mins % 60)
    }

    fun dayLabel(day: LocalDate, today: LocalDate): String = when {
        day == today -> "Today"
        day == today.minusDays(1) -> "Yesterday"
        day.isAfter(today.minusDays(7)) && !day.isAfter(today) -> day.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        day.year == today.year -> "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}"
        else -> "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${day.year}"
    }
}

/** The keypad's status chip (design README section 2). */
enum class LineStatus(val label: String) {
    READY("Mobile · ready"),
    OFFLINE("Offline"),
    PIN_MISMATCH("Server key changed"),
    PUSH_NOT_SET_UP("Push not set up"),
    PAUSED("Paused"),
    CHECKING("Checking…"),
    ;

    companion object {
        fun of(reachable: Boolean?, pushRegistered: Boolean?, disabled: Boolean, pinMismatch: Boolean = false): LineStatus = when {
            pinMismatch -> PIN_MISMATCH
            disabled -> PAUSED
            reachable == null -> CHECKING
            !reachable -> OFFLINE
            pushRegistered == false -> PUSH_NOT_SET_UP
            else -> READY
        }
    }
}
