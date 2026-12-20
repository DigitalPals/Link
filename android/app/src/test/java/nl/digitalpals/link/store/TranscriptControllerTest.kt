package nl.digitalpals.link.store

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.TranscriptEvent
import nl.digitalpals.link.api.TranscriptResponse
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.store.TranscriptView.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The call's detail against a fake GET /v1/calls/{call_id}/transcript (contract 4.14). */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptControllerTest {
    private companion object {
        val READY = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_ready.json"))
        val ID = READY.callId
        val PENDING = READY.copy(state = TranscriptState.PENDING, language = null, summary = null, segments = emptyList())
    }

    private class FakeLink : TranscriptBackend {
        val answers = ArrayDeque<Any>()
        val asked = mutableListOf<String>()
        var hold: CompletableDeferred<Unit>? = null

        override suspend fun get(callId: String): TranscriptResponse {
            asked += callId
            hold?.await()
            return when (val a = answers.removeFirstOrNull() ?: READY) {
                is Exception -> throw a
                else -> a as TranscriptResponse
            }
        }
    }

    private class Rig(scope: TestScope) {
        val link = FakeLink()
        var signedOut = 0
        val ctl = TranscriptController(scope.backgroundScope, { link }) { signedOut++ }
        val state get() = ctl.state.value
    }

    @Test
    fun opensAndShowsTheTranscript() = runTest {
        val r = Rig(this)
        r.ctl.open(ID)
        assertEquals(Phase.LOADING, r.state.phase)
        runCurrent()
        assertEquals(Phase.READY, r.state.phase)
        assertEquals(READY, r.state.transcript)
        assertEquals(listOf(ID), r.link.asked)
        // Never the text in a log line.
        assertFalse(READY.summary!! in r.state.toString())
        // Closing drops it from memory.
        r.ctl.close()
        assertEquals(TranscriptView(), r.state)
    }

    @Test
    fun aPendingOneReloadsOnItsEventOnly() = runTest {
        val r = Rig(this)
        r.link.answers += PENDING
        r.ctl.open(ID)
        runCurrent()
        assertEquals(Phase.PENDING, r.state.phase)
        // Another call's event changes nothing here.
        r.ctl.onEvent(TranscriptEvent("0b7e1d2c-3f4a-4b5c-8d6e-7f8091a2b3c4", TranscriptState.READY))
        runCurrent()
        assertEquals(1, r.link.asked.size)
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        runCurrent()
        assertEquals(2, r.link.asked.size)
        assertEquals(Phase.READY, r.state.phase)
        assertFalse(r.state.refreshing)
        // Nothing open: events are ignored.
        r.ctl.close()
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        runCurrent()
        assertEquals(2, r.link.asked.size)
    }

    @Test
    fun aReconnectReadsAgainUntilItsDone() = runTest {
        val r = Rig(this)
        r.link.answers += PENDING
        r.ctl.open(ID)
        runCurrent()
        r.ctl.onStreamHello()
        runCurrent()
        assertEquals(2, r.link.asked.size)
        assertEquals(Phase.READY, r.state.phase)
        // Ready doesn't change any more: no read on a reconnect.
        r.ctl.onStreamHello()
        runCurrent()
        assertEquals(2, r.link.asked.size)
    }

    @Test
    fun failedAndNotFoundSaySo() = runTest {
        val r = Rig(this)
        r.link.answers += PENDING.copy(state = TranscriptState.FAILED)
        r.ctl.open(ID)
        runCurrent()
        assertEquals(Phase.FAILED, r.state.phase)
        r.link.answers += ApiException(404, "not_found")
        r.ctl.open("0b7e1d2c-3f4a-4b5c-8d6e-7f8091a2b3c4")
        runCurrent()
        assertEquals(Phase.NOT_FOUND, r.state.phase)
        assertNull(r.state.transcript)
        // A state a newer server adds: no transcript to show.
        r.link.answers += PENDING.copy(state = "archived")
        r.ctl.open(ID)
        runCurrent()
        assertEquals(Phase.FAILED, r.state.phase)
    }

    @Test
    fun withoutAnAnswerWhatShowsStays() = runTest {
        val r = Rig(this)
        r.link.answers += IOException("no route")
        r.ctl.open(ID)
        runCurrent()
        assertEquals(Phase.UNREACHABLE, r.state.phase)
        r.ctl.retry()
        runCurrent()
        assertEquals(Phase.READY, r.state.phase)
        // A reload without an answer keeps the transcript on screen.
        r.link.answers += IOException("no route")
        r.ctl.retry()
        runCurrent()
        assertEquals(Phase.READY, r.state.phase)
        assertEquals(READY, r.state.transcript)
        assertFalse(r.state.refreshing)
        // Paused on the server, with nothing shown yet.
        r.link.answers += ApiException(403, "device_disabled")
        r.ctl.open("0b7e1d2c-3f4a-4b5c-8d6e-7f8091a2b3c4")
        runCurrent()
        assertEquals(Phase.PAUSED, r.state.phase)
    }

    @Test
    fun aDeletedCallTakesItsTranscriptAlong() = runTest {
        val r = Rig(this)
        r.ctl.open(ID)
        runCurrent()
        r.ctl.onDeleted(listOf("0b7e1d2c-3f4a-4b5c-8d6e-7f8091a2b3c4"))
        assertEquals(Phase.READY, r.state.phase)
        r.ctl.onDeleted(listOf(ID))
        assertEquals(Phase.NOT_FOUND, r.state.phase)
        assertNull(r.state.transcript)
    }

    @Test
    fun aLateAnswerForAnotherCallIsDropped() = runTest {
        val r = Rig(this)
        r.link.hold = CompletableDeferred()
        r.ctl.open(ID)
        runCurrent()
        r.ctl.close()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(TranscriptView(), r.state)
    }

    @Test
    fun a401SignsOutAndSignOutClearsIt() = runTest {
        val r = Rig(this)
        r.ctl.open(ID)
        runCurrent()
        r.link.answers += ApiException(401, "unauthorized")
        r.ctl.retry()
        runCurrent()
        assertEquals(1, r.signedOut)
        r.ctl.clear()
        assertEquals(TranscriptView(), r.state)
        assertTrue(r.link.asked.all { it == ID })
    }
}
