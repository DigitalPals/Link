package nl.digitalpals.link.domain

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.RemoteParty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Made-up names and numbers only. */
class RecentsFoldingTest {
    @Serializable
    data class Case(val about: String, val entries: List<HistoryEntry>, val groups: List<List<String>>)

    @Serializable
    data class Vectors(val timeZone: String, val cases: List<Case>)

    private val vectors: Vectors by lazy {
        LinkJson.decodeFromString(Vectors.serializer(), RepoFiles.text("server/callsvc/contract/testdata/recents_folding.json"))
    }

    /** contract.FoldHistory's vectors: both apps fold the same calls into one row. */
    @Test
    fun foldMatchesTheSharedVectors() {
        assertTrue("expected the shared vectors", vectors.cases.size >= 20)
        val zone = ZoneId.of(vectors.timeZone)
        for (v in vectors.cases) {
            assertEquals(v.about, v.groups, RecentsRules.fold(v.entries, zone).map { g -> g.map { it.callId } })
        }
    }

    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)

    private fun missed(id: String, start: String, end: String, number: String = "+31612345678") =
        HistoryEntry(id, "inbound", "missed", "caller_cancelled", "cleared", null, RemoteParty(number, "allowed"), start, null, end)

    private val anna = ContactLookup { n -> if (ContactNumber.key(n) == "+31612345678") ContactMatch("Anna de Vries", "Mobile") else null }

    @Test
    fun aFoldedRowCountsItsCallsAndListsEach() {
        val entries = listOf(
            missed("a", "2026-12-10T20:04:00Z", "2026-12-10T20:04:24Z"),
            missed("b", "2026-12-10T19:58:00Z", "2026-12-10T19:58:30Z"),
            missed("c", "2026-12-10T18:00:00Z", "2026-12-10T18:00:10Z", number = "+31201234567"),
        )
        val rows = RecentsRules.sections(entries, null, null, zone, today, missedOnly = false, contacts = anna).flatMap { it.rows }
        assertEquals(2, rows.size)
        val folded = rows[0]
        assertEquals("Anna de Vries", folded.title)
        assertEquals(2, folded.count)
        assertEquals(listOf("a", "b"), folded.callIds)
        assertEquals(2, folded.calls.size)
        assertTrue(folded.calls[0], folded.calls[0].startsWith("21:04 · rang"))
        assertTrue(folded.contact)
        assertTrue(folded.unseen)
        assertEquals(1, rows[1].count)
        assertFalse(rows[1].contact)
    }

    @Test
    fun searchFiltersByNameOrNumberThenFolds() {
        val entries = listOf(
            missed("a", "2026-12-10T20:04:00Z", "2026-12-10T20:04:24Z"),
            missed("b", "2026-12-10T19:00:00Z", "2026-12-10T19:00:30Z", number = "+31201234567"),
            missed("c", "2026-12-10T18:58:00Z", "2026-12-10T18:58:30Z"),
        )
        fun ids(query: String) = RecentsRules.sections(entries, null, null, zone, today, false, anna, query).flatMap { it.rows }.map { it.callIds }
        // The call in between no longer shows, so Anna's two calls fold.
        assertEquals(listOf(listOf("a", "c")), ids("anna"))
        assertEquals(listOf(listOf("a", "c")), ids("vri"))
        assertEquals(listOf(listOf("b")), ids("020"))
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), ids(""))
        assertEquals(emptyList<List<String>>(), ids("bert"))
    }

    /** Suspected spam (contract 4.19): the label never changes what folds, and a folded row shows it when any call has it. */
    @Test
    fun theSpamLabelFoldsLikeAnyCallAndTheRowShowsIt() {
        val entries = listOf(
            missed("a", "2026-12-10T20:04:00Z", "2026-12-10T20:04:24Z"),
            missed("b", "2026-12-10T19:58:00Z", "2026-12-10T19:58:30Z").copy(suspectedSpam = true),
            missed("c", "2026-12-10T18:00:00Z", "2026-12-10T18:00:10Z", number = "+31201234567"),
        )
        val plain = entries.map { it.copy(suspectedSpam = null) }
        assertEquals(RecentsRules.fold(plain, zone).map { g -> g.map { it.callId } }, RecentsRules.fold(entries, zone).map { g -> g.map { it.callId } })
        val rows = RecentsRules.sections(entries, null, null, zone, today, missedOnly = false, contacts = anna).flatMap { it.rows }
        assertEquals(listOf("a", "b"), rows[0].callIds)
        assertTrue(rows[0].suspectedSpam)
        // The row's title stays the caller; the call list says which call had the label.
        assertEquals("Anna de Vries", rows[0].title)
        assertFalse(rows[0].calls[0], rows[0].calls[0].contains("suspected spam"))
        assertTrue(rows[0].calls[1], rows[0].calls[1].endsWith(" · suspected spam"))
        assertFalse(rows[1].suspectedSpam)
    }

    @Test
    fun theSpamFixtureShowsTheLabelOnEachRow() {
        val history = LinkJson.decodeFromString(nl.digitalpals.link.api.HistoryResponse.serializer(), RepoFiles.fixture("history_response_spam.json"))
        val rows = RecentsRules.sections(history.entries, null, null, zone, today, missedOnly = false, contacts = ContactLookup.NONE).flatMap { it.rows }
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.suspectedSpam })
        // Never in place of the number.
        assertEquals("06 1234 5678", rows[0].title)
        assertFalse(rows.any { it.title.contains("spam", ignoreCase = true) })
    }
}
