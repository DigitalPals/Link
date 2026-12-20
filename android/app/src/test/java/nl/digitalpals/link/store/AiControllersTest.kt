package nl.digitalpals.link.store

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.AiStatus
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.domain.ConversationSearchRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The conversation search (POST /v1/history/search) and Link AI's status against fakes. */
@OptIn(ExperimentalCoroutinesApi::class)
class AiControllersTest {
    private fun entry(id: Int) = HistoryEntry(
        callId = "00000000-0000-4000-8000-%012d".format(id),
        direction = "inbound",
        outcome = "answered",
        startedAt = "2026-12-15T10:00:00Z",
        endedAt = "2026-12-15T10:02:00Z",
        transcript = "ready",
        summary = "Afspraak verzet naar donderdag.",
    )

    /** Link: answers each search from [pages] by its words and cursor, optionally held. */
    private class FakeSearch : HistorySearchBackend {
        val asked = mutableListOf<Pair<String, String?>>()
        val holds = HashMap<String, CompletableDeferred<Unit>>()
        var pages: (String, String?) -> HistoryResponse = { _, _ -> HistoryResponse() }
        val fail = ArrayDeque<Exception>()

        override suspend fun search(query: String, before: String?): HistoryResponse {
            asked += query to before
            holds[query]?.await()
            fail.removeFirstOrNull()?.let { throw it }
            return pages(query, before)
        }
    }

    @Test
    fun searchWaitsForAPauseAndSendsOnlyTheLastWords() = runTest {
        val link = FakeSearch()
        link.pages = { _, _ -> HistoryResponse(listOf(entry(1))) }
        val ctl = ConversationSearchController(backgroundScope, { link })
        ctl.onQuery("af")
        advanceTimeBy(100)
        ctl.onQuery("afs")
        advanceTimeBy(100)
        ctl.onQuery("  afspraak ")
        runCurrent()
        // Typing: nothing sent yet, the section says it is searching.
        assertTrue(link.asked.isEmpty())
        assertTrue(ctl.state.value.loading)
        assertEquals("afspraak", ctl.state.value.query)
        advanceTimeBy(ConversationSearchRules.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(listOf("afspraak" to null), link.asked)
        assertEquals(listOf(entry(1)), ctl.state.value.entries)
        assertFalse(ctl.state.value.loading)
        // The same words (trimmed) again: no new search.
        ctl.onQuery("afspraak")
        advanceTimeBy(ConversationSearchRules.DEBOUNCE_MS + 1)
        assertEquals(1, link.asked.size)
    }

    @Test
    fun aStaleAnswerNeverReplacesTheNewerWords() = runTest {
        val link = FakeSearch()
        link.pages = { q, _ -> HistoryResponse(listOf(entry(if (q == "old") 1 else 2))) }
        val held = CompletableDeferred<Unit>()
        link.holds["old"] = held
        val ctl = ConversationSearchController(backgroundScope, { link }, debounceMs = 10)
        ctl.onQuery("old")
        advanceTimeBy(11)
        runCurrent()
        assertEquals(listOf("old" to null), link.asked)
        // New words cancel the search on its way; its late answer is dropped.
        ctl.onQuery("new")
        held.complete(Unit)
        advanceTimeBy(11)
        runCurrent()
        assertEquals("new", ctl.state.value.query)
        assertEquals(listOf(entry(2)), ctl.state.value.entries)
    }

    @Test
    fun blankOrTooLongSendsNothing() = runTest {
        val link = FakeSearch()
        val ctl = ConversationSearchController(backgroundScope, { link }, debounceMs = 10)
        ctl.onQuery("   ")
        advanceTimeBy(20)
        assertNull(ctl.state.value.query)
        ctl.onQuery("x".repeat(ConversationSearchRules.MAX + 1))
        advanceTimeBy(20)
        assertTrue(ctl.state.value.tooLong)
        assertTrue(link.asked.isEmpty())
        // Exactly 120 is sent.
        ctl.onQuery("x".repeat(ConversationSearchRules.MAX))
        advanceTimeBy(20)
        runCurrent()
        assertEquals(1, link.asked.size)
    }

    @Test
    fun retryAfterEmptySearchPageUsesTheSameCursor() = runTest {
        val link = FakeSearch()
        link.pages = { _, before ->
            if (before == null) HistoryResponse(nextBefore = "c1") else HistoryResponse(listOf(entry(2)))
        }
        val ctl = ConversationSearchController(backgroundScope, { link }, debounceMs = 10)
        ctl.onQuery("afspraak")
        advanceTimeBy(11)
        assertTrue(ctl.state.value.hasMore)
        link.fail += IOException()
        ctl.more()
        runCurrent()
        assertTrue(ctl.state.value.failed)
        ctl.retry()
        runCurrent()
        assertEquals(listOf(null, "c1", "c1"), link.asked.map { it.second })
        assertEquals(listOf(entry(2)), ctl.state.value.entries)
        assertFalse(ctl.state.value.hasMore)
    }

    @Test
    fun morePagesWithTheOpaqueCursorAndKeepsEachCallOnce() = runTest {
        val link = FakeSearch()
        link.pages = { _, before ->
            if (before == null) HistoryResponse(listOf(entry(1), entry(2)), nextBefore = "c1") else HistoryResponse(listOf(entry(2), entry(3)))
        }
        val ctl = ConversationSearchController(backgroundScope, { link }, debounceMs = 10)
        ctl.onQuery("afspraak")
        advanceTimeBy(11)
        runCurrent()
        assertTrue(ctl.state.value.hasMore)
        ctl.more()
        runCurrent()
        assertEquals(listOf("afspraak" to null, "afspraak" to "c1"), link.asked)
        assertEquals(listOf(entry(1), entry(2), entry(3)), ctl.state.value.entries)
        assertFalse(ctl.state.value.hasMore)
        assertEquals(entry(3), ctl.entry(entry(3).callId))
    }

    @Test
    fun noAnswerOffersTryAgainAndAnOlderLinkHidesTheSection() = runTest {
        val link = FakeSearch()
        link.fail += IOException("down")
        link.pages = { _, _ -> HistoryResponse(listOf(entry(1))) }
        val ctl = ConversationSearchController(backgroundScope, { link }, debounceMs = 10)
        ctl.onQuery("afspraak")
        advanceTimeBy(11)
        runCurrent()
        assertTrue(ctl.state.value.failed)
        ctl.retry()
        runCurrent()
        assertFalse(ctl.state.value.failed)
        assertEquals(listOf(entry(1)), ctl.state.value.entries)

        link.fail += ApiException(404, "not_found")
        ctl.onQuery("bel")
        advanceTimeBy(11)
        runCurrent()
        assertTrue(ctl.state.value.notOffered)
        // From then on nothing is sent, also after the search closes.
        ctl.close()
        ctl.onQuery("terug")
        advanceTimeBy(11)
        assertEquals(3, link.asked.size)
        assertTrue(ctl.state.value.notOffered)
    }

    @Test
    fun closingDropsEverythingAndALateAnswer() = runTest {
        val link = FakeSearch()
        val held = CompletableDeferred<Unit>()
        link.holds["afspraak"] = held
        link.pages = { _, _ -> HistoryResponse(listOf(entry(1))) }
        val ctl = ConversationSearchController(backgroundScope, { link }, debounceMs = 10)
        ctl.onQuery("afspraak")
        advanceTimeBy(11)
        runCurrent()
        ctl.close()
        held.complete(Unit)
        runCurrent()
        assertEquals(ConversationSearchState(), ctl.state.value)
    }

    // ---- status ----------------------------------------------------------------------------------

    @Test
    fun statusReadsAndAnOlderLinkHidesIt() = runTest {
        val status = AiStatus("2026-12", 120, 10, listOf("budget_warning"))
        var answer: () -> AiStatus = { status }
        var unauthorized = 0
        val ctl = AiStatusController(backgroundScope, { AiStatusBackend { answer() } }) { unauthorized++ }
        ctl.refresh()
        runCurrent()
        assertEquals(status, ctl.state.value.status)
        // No answer keeps the last one.
        answer = { throw IOException("down") }
        ctl.refresh()
        runCurrent()
        assertEquals(status, ctl.state.value.status)
        assertTrue(ctl.state.value.unreachable)
        answer = { throw ApiException(404, "not_found") }
        ctl.refresh()
        runCurrent()
        assertTrue(ctl.state.value.notFound)
        assertNull(ctl.state.value.status)
        answer = { throw ApiException(401, "unauthorized") }
        ctl.refresh()
        runCurrent()
        assertEquals(1, unauthorized)
    }
}
