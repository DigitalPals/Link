package nl.digitalpals.link.store

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.Vocabulary
import nl.digitalpals.link.domain.VocabularyRules
import nl.digitalpals.link.store.VocabularyView.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The personal vocabulary against a fake GET and PUT /v1/vocabulary (the contract's fixtures). */
@OptIn(ExperimentalCoroutinesApi::class)
class VocabularyControllerTest {
    private companion object {
        val REQUEST = LinkJson.decodeFromString(Vocabulary.serializer(), RepoFiles.fixture("vocabulary_request.json"))
        val RESPONSE = LinkJson.decodeFromString(Vocabulary.serializer(), RepoFiles.fixture("vocabulary_response.json"))
        val EMPTY = Vocabulary(REQUEST.version, emptyList())
    }

    private class FakeLink : VocabularyBackend {
        val reads = ArrayDeque<Any>()
        val puts = ArrayDeque<Any>()
        val sent = mutableListOf<Vocabulary>()
        var readCount = 0

        override suspend fun get(): Vocabulary {
            readCount++
            return when (val a = reads.removeFirstOrNull() ?: EMPTY) {
                is Exception -> throw a
                else -> a as Vocabulary
            }
        }

        override suspend fun put(request: Vocabulary): Vocabulary {
            sent += request
            return when (val a = puts.removeFirstOrNull() ?: Vocabulary(request.version + 1, request.terms)) {
                is Exception -> throw a
                else -> a as Vocabulary
            }
        }
    }

    private class Rig(scope: TestScope) {
        val link = FakeLink()
        var signedOut = 0
        val ctl = VocabularyController(scope.backgroundScope, { link }) { signedOut++ }
        val state get() = ctl.state.value
    }

    @Test
    fun addSendsTheWholeListAtItsVersion() = runTest {
        val r = Rig(this)
        r.ctl.open()
        assertEquals(Phase.LOADING, r.state.phase)
        runCurrent()
        assertEquals(Phase.READY, r.state.phase)
        assertTrue(r.state.canChange)
        r.ctl.add("  De Linden ")
        assertTrue(r.state.sending)
        assertFalse(r.state.canChange)
        runCurrent()
        // The contract's request, and its answer.
        assertEquals(listOf(REQUEST), r.link.sent)
        assertEquals(RESPONSE, r.state.vocabulary)
        assertEquals(VocabularyRules.added("De Linden"), r.state.notice)
        assertFalse("De Linden" in r.state.toString())
        r.ctl.noticeShown()
        assertNull(r.state.notice)
        // Already there (any case): nothing is sent.
        r.ctl.add("de linden")
        assertEquals(1, r.link.sent.size)
        // Remove.
        r.ctl.remove("De Linden")
        runCurrent()
        assertEquals(Vocabulary(RESPONSE.version, emptyList()), r.link.sent.last())
        assertEquals(VocabularyRules.removed("De Linden"), r.state.notice)
    }

    @Test
    fun badTermsAreRefusedHere() = runTest {
        val r = Rig(this)
        r.ctl.open()
        runCurrent()
        r.ctl.add("x".repeat(81))
        assertEquals(VocabularyRules.TOO_LONG, r.state.error)
        r.ctl.clearError()
        r.link.reads += Vocabulary(3, List(VocabularyRules.MAX_TERMS) { "Naam $it" })
        r.ctl.open()
        runCurrent()
        r.ctl.add("Nog een")
        assertEquals(VocabularyRules.FULL, r.state.error)
        assertTrue(r.link.sent.isEmpty())
    }

    @Test
    fun changedOnAnotherPhoneIsMergedOnce() = runTest {
        val r = Rig(this)
        r.ctl.open()
        runCurrent()
        // The other phone added a name first: read again, the same add on its list.
        r.link.puts += ApiException(409, VocabularyController.CHANGED)
        r.link.reads += Vocabulary(4, listOf("Ouderkerk"))
        r.ctl.add("De Linden")
        runCurrent()
        assertEquals(listOf(Vocabulary(0, listOf("De Linden")), Vocabulary(4, listOf("Ouderkerk", "De Linden"))), r.link.sent)
        assertEquals(Vocabulary(5, listOf("Ouderkerk", "De Linden")), r.state.vocabulary)
        assertNull(r.state.error)
        // Twice in a row: it says so and shows the list as it is now.
        r.link.puts += ApiException(409, VocabularyController.CHANGED)
        r.link.puts += ApiException(409, VocabularyController.CHANGED)
        r.link.reads += Vocabulary(6, listOf("Ouderkerk", "De Linden"))
        r.link.reads += Vocabulary(7, listOf("Ouderkerk", "De Linden", "Bram"))
        r.ctl.remove("Ouderkerk")
        runCurrent()
        assertEquals(VocabularyRules.CHANGED, r.state.error)
        assertEquals(listOf("Ouderkerk", "De Linden", "Bram"), r.state.terms)
        assertFalse(r.state.sending)
    }

    @Test
    fun onlyAtHomeAnOlderLinkAndOutOfReach() = runTest {
        val r = Rig(this)
        r.link.reads += ApiException(403, VocabularyController.HOME_ONLY)
        r.ctl.open()
        runCurrent()
        assertEquals(Phase.AWAY, r.state.phase)
        assertFalse(r.state.canChange)
        r.link.reads += ApiException(404, "not_found")
        r.ctl.open()
        runCurrent()
        assertEquals(Phase.NOT_OFFERED, r.state.phase)
        r.link.reads += IOException("no route")
        r.ctl.open()
        runCurrent()
        assertEquals(Phase.UNREACHABLE, r.state.phase)
        // Read once: a later failed read keeps the list; away from home it goes.
        r.ctl.open()
        runCurrent()
        r.link.reads += IOException("no route")
        r.ctl.open()
        runCurrent()
        assertEquals(Phase.READY, r.state.phase)
        r.link.puts += ApiException(403, VocabularyController.HOME_ONLY)
        r.ctl.add("Bram")
        runCurrent()
        assertEquals(VocabularyRules.HOME_ONLY, r.state.error)
        r.link.reads += ApiException(403, VocabularyController.HOME_ONLY)
        r.ctl.open()
        runCurrent()
        assertEquals(Phase.AWAY, r.state.phase)
        assertTrue(r.state.terms.isEmpty())
    }

    @Test
    fun a401SignsOutAndClearForgets() = runTest {
        val r = Rig(this)
        r.link.reads += RESPONSE
        r.ctl.open()
        runCurrent()
        r.link.puts += ApiException(401, "unauthorized")
        r.ctl.add("Bram")
        runCurrent()
        assertEquals(1, r.signedOut)
        r.ctl.clear()
        assertEquals(VocabularyView(), r.state)
    }
}
