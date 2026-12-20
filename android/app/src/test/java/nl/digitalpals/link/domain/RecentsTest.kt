package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.RemoteParty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)
    private val self = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"

    private fun entry(
        outcome: String,
        direction: String = "inbound",
        reason: String? = null,
        device: String? = null,
        handledBy: HandledBy? = null,
        number: String? = "+31201234567",
        presentation: String = "allowed",
        start: String = "2026-12-10T18:30:00Z",
        answered: String? = null,
        end: String = "2026-12-10T18:33:00Z",
    ) = HistoryEntry("id-$outcome", direction, outcome, reason, device, handledBy, RemoteParty(number, presentation), start, answered, end)

    @Test
    fun summariesComeFromTheHistory() {
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json")).entries
        val rows = RecentsRules.sections(history, self, null, zone, today, missedOnly = false).flatMap { it.rows }
        val summaries = RecentsRules.summaries(rows, history)
        val withSummary = history.filter { it.summary != null }
        assertEquals(1, withSummary.size)
        val row = rows.single { withSummary[0].callId in it.callIds }
        assertEquals("De garage bevestigt dat de auto morgen na twaalf uur klaar is.", summaries[row.callId])
        assertEquals(1, summaries.size)
        assertTrue(RecentsRules.summaries(rows, history.map { it.copy(summary = null) }).isEmpty())
    }

    @Test
    fun rowsReadLikeTheMockups() {
        val other = entry("answered", reason = "completed", device = "answered_elsewhere", handledBy = HandledBy("x", "iPhone Duo"),
            answered = "2026-12-10T18:30:10Z")
        val r1 = RecentsRules.row(other, self, null, zone, today)
        assertEquals("020 123 4567", r1.title)
        assertEquals("Answered on iPhone Duo · 19:30 · 3 min", r1.subtitle)
        assertEquals(RowIcon.IN, r1.icon)

        val mine = entry("completed", direction = "outbound", reason = "completed", device = "originator", handledBy = HandledBy(self, "Galaxy Z Fold8"),
            start = "2026-12-10T19:51:00Z", answered = "2026-12-10T19:51:20Z", end = "2026-12-10T20:03:20Z")
        assertEquals("This phone · 20:51 · 12 min", RecentsRules.row(mine, self, null, zone, today).subtitle)

        val missed = entry("missed", reason = "no_devices", start = "2026-12-10T07:02:00Z", end = "2026-12-10T07:02:00Z")
        val r3 = RecentsRules.row(missed, self, null, zone, today)
        assertEquals("Missed · 08:02 · no phone reachable", r3.subtitle)
        assertTrue(r3.missed)
        assertEquals(RowIcon.MISSED, r3.icon)

        // Quiet hours: no phone rang; the caller went to voicemail.
        val quiet = entry("missed", reason = "quiet_hours", device = "cleared", start = "2026-12-10T22:10:00Z", end = "2026-12-10T22:10:00Z")
        val rq = RecentsRules.row(quiet, self, null, zone, today)
        assertEquals("Missed · 23:10 · quiet hours", rq.subtitle)
        assertEquals("Didn't ring · quiet hours", rq.detail)
        assertEquals(listOf("23:10 · didn't ring · quiet hours"), rq.calls)
        assertTrue(rq.missed)
        assertEquals(RowIcon.MISSED, rq.icon)

        val declinedHere = entry("missed", reason = "caller_cancelled", device = "declined", start = "2026-12-10T16:45:00Z")
        val r4 = RecentsRules.row(declinedHere, self, null, zone, today)
        assertEquals("Declined on this phone · 17:45", r4.subtitle)
        assertFalse(r4.missed)

        val cancelled = entry("missed", reason = "caller_cancelled", device = "cleared",
            start = "2026-12-10T21:04:05Z", end = "2026-12-10T21:04:29Z")
        assertEquals("Rang 24 s · the caller hung up", RecentsRules.row(cancelled, self, null, zone, today).detail)

        val noAnswer = entry("not_connected", direction = "outbound", reason = "timeout", handledBy = HandledBy("x", "iPhone Duo"),
            start = "2026-12-10T08:12:00Z")
        assertEquals("iPhone Duo · 09:12 · no answer", RecentsRules.row(noAnswer, self, null, zone, today).subtitle)
    }

    @Test
    fun withheldAndUnknown() {
        assertEquals("Withheld number", RecentsRules.row(entry("missed", number = null, presentation = "restricted"), self, null, zone, today).title)
        assertEquals("Unknown number", RecentsRules.row(entry("missed", number = null, presentation = "unavailable"), self, null, zone, today).title)
        assertNull(RecentsRules.row(entry("missed", number = "+31201234567", presentation = "restricted"), self, null, zone, today).callBack)
    }

    @Test
    fun unseenMissedCalls() {
        val list = listOf(
            entry("missed", end = "2026-12-10T10:00:00Z"),
            entry("missed", end = "2026-12-10T12:00:00Z"),
            entry("missed", device = "declined", end = "2026-12-10T13:00:00Z"),
            entry("answered", end = "2026-12-10T14:00:00Z"),
        )
        assertEquals(2, RecentsRules.unseenCount(list, null))
        assertEquals(1, RecentsRules.unseenCount(list, Instant.parse("2026-12-10T11:00:00Z")))
        assertEquals(0, RecentsRules.unseenCount(list, Instant.parse("2026-12-10T12:00:00Z")))
    }

    @Test
    fun sectionsAndLabels() {
        val list = listOf(
            entry("answered", start = "2026-12-10T18:30:00Z"),
            entry("missed", start = "2026-12-09T18:30:00Z"),
            entry("completed", direction = "outbound", start = "2026-12-01T18:30:00Z"),
        )
        val sections = RecentsRules.sections(list, self, null, zone, today, missedOnly = false)
        assertEquals(listOf("Today", "Yesterday", "1 Dec"), sections.map { it.label })
        assertEquals(1, RecentsRules.sections(list, self, null, zone, today, missedOnly = true).sumOf { it.rows.size })
        assertEquals("Monday", RecentsRules.dayLabel(LocalDate.of(2026, 12, 7), today))
        assertEquals("1 Dec 2025", RecentsRules.dayLabel(LocalDate.of(2025, 12, 1), today))
        assertEquals("45 s", RecentsRules.duration(Duration.ofSeconds(45)))
        assertEquals("1 h 00 min", RecentsRules.duration(Duration.ofSeconds(3570)))
        assertEquals("1 h 00 min", RecentsRules.duration(Duration.ofSeconds(3599)))
        assertEquals("1 h 05 min", RecentsRules.duration(Duration.ofMinutes(65)))
    }

    /** Made-up address book entries. */
    private val book = ContactIndex.of(
        listOf(
            ContactPhone(1, "Huisarts", starred = false, number = "020 123 4567", label = "Work"),
            ContactPhone(2, "Anna de Vries", starred = true, number = "06 12345678", label = "Mobile"),
        ),
    )

    @Test
    fun contactsNameTheRowsAndKeepTheNumber() {
        val named = RecentsRules.row(entry("missed", reason = "no_devices"), self, null, zone, today, book)
        assertEquals("Huisarts", named.title)
        assertEquals("020 123 4567 · Work", named.numberLine)
        assertEquals("+31201234567", named.callBack)
        assertEquals("Missed · 19:30 · no phone reachable", named.subtitle)

        val unknown = RecentsRules.row(entry("missed", number = "+31687654321"), self, null, zone, today, book)
        assertEquals("06 8765 4321", unknown.title)
        assertNull(unknown.numberLine)

        val withheld = RecentsRules.row(entry("missed", number = null, presentation = "restricted"), self, null, zone, today, book)
        assertEquals("Withheld number", withheld.title)
        assertNull(withheld.numberLine)

        // Without the permission (or before the address book is read): numbers, as before.
        assertEquals("020 123 4567", RecentsRules.row(entry("missed"), self, null, zone, today).title)
        val sections = RecentsRules.sections(listOf(entry("missed")), self, null, zone, today, missedOnly = false, contacts = book)
        assertEquals("Huisarts", sections.single().rows.single().title)
    }

    @Test
    fun voicemailReadsVoicemail() {
        val out = entry("completed", direction = "outbound", reason = "completed", device = "originator", number = "1233",
            handledBy = HandledBy(self, "Galaxy Z Fold8"), answered = "2026-12-10T18:30:05Z")
        val row = RecentsRules.row(out, self, null, zone, today)
        assertEquals("Voicemail", row.title)
        assertEquals("1233", row.callBack)
        assertNull(row.numberLine)
    }

    @Test
    fun malformedTimestampsDoNotThrow() {
        val bad = entry("missed", start = "not-a-date", end = "also-bad")
        val row = RecentsRules.row(bad, self, Instant.parse("2026-12-10T00:00:00Z"), zone, today)
        assertFalse(row.unseen)
    }

    @Test
    fun fixtureRendersWithoutUnknowns() {
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json"))
        val rows = RecentsRules.sections(history.entries, self, null, zone, today, missedOnly = false).flatMap { it.rows }
        assertEquals(history.entries.size, rows.size)
        rows.forEach { assertTrue(it.subtitle, it.subtitle.isNotBlank()) }
    }

    @Test
    fun lineStatusChip() {
        assertEquals(LineStatus.READY, LineStatus.of(reachable = true, pushRegistered = true, disabled = false))
        assertEquals(LineStatus.OFFLINE, LineStatus.of(reachable = false, pushRegistered = true, disabled = false))
        assertEquals(LineStatus.PUSH_NOT_SET_UP, LineStatus.of(reachable = true, pushRegistered = false, disabled = false))
        assertEquals(LineStatus.PAUSED, LineStatus.of(reachable = true, pushRegistered = true, disabled = true))
        assertEquals(LineStatus.PIN_MISMATCH, LineStatus.of(reachable = false, pushRegistered = true, disabled = false, pinMismatch = true))
        assertEquals("Mobile · ready", LineStatus.READY.label)
    }
}
