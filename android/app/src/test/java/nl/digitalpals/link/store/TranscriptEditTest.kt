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
import nl.digitalpals.link.api.TranscriptPatchRequest
import nl.digitalpals.link.api.TranscriptResponse
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.store.TranscriptView.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Corrections and Update summary against a fake PATCH /v1/calls/{call_id}/transcript (the contract's fixtures). */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptEditTest {
    private companion object {
        fun fixture(name: String) = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture(name))

        /** Ready, and editable: as Link sends it once corrections are on. */
        val EDITABLE = fixture("transcript_response_ready.json").copy(editable = true, summaryPending = false)

        /** Link's answer to the fixture's correction: the first line changed, a new summary on its way. */
        val EDITED = fixture("transcript_response_editing.json")
        val PATCH = LinkJson.decodeFromString(TranscriptPatchRequest.serializer(), RepoFiles.fixture("transcript_patch_request.json"))
        val ID = EDITABLE.callId
    }

    private class FakeLink : TranscriptBackend {
        val reads = ArrayDeque<Any>()
        val patches = ArrayDeque<Any>()
        var readCount = 0
        val sent = mutableListOf<TranscriptPatchRequest>()
        var hold: CompletableDeferred<Unit>? = null

        override suspend fun get(callId: String): TranscriptResponse {
            readCount++
            return when (val a = reads.removeFirstOrNull() ?: EDITABLE) {
                is Exception -> throw a
                else -> a as TranscriptResponse
            }
        }

        override suspend fun patch(callId: String, request: TranscriptPatchRequest): TranscriptResponse {
            sent += request
            hold?.await()
            return when (val a = patches.removeFirstOrNull() ?: EDITED) {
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

    private fun TestScope.opened(): Rig = Rig(this).also {
        it.ctl.open(ID)
        runCurrent()
    }

    @Test
    fun aCorrectionSendsTheFixturesRequestAndShowsLinksAnswer() = runTest {
        val r = opened()
        assertTrue(r.state.transcript!!.canEdit)
        r.ctl.startEdit(0)
        assertEquals(TranscriptEdit(0), r.state.edit)
        r.ctl.saveEdit("  ${PATCH.text}\n", remember = " ${PATCH.remember} ")
        assertTrue(r.state.edit!!.sending)
        runCurrent()
        // Exactly the contract's request: trimmed, against the text shown.
        assertEquals(listOf(PATCH), r.link.sent)
        assertNull(r.state.edit)
        assertEquals(EDITED, r.state.transcript)
        assertEquals(Phase.READY, r.state.phase)
        assertTrue(r.state.transcript!!.updatingSummary)
        assertEquals(TranscriptRules.EDITED, r.state.notice)
        r.ctl.noticeShown()
        assertNull(r.state.notice)
        // Never a text in the state's log line.
        assertFalse(PATCH.text!! in r.state.toString())
    }

    @Test
    fun withoutASpellingRememberIsLeftOut() = runTest {
        val r = opened()
        r.ctl.startEdit(2)
        r.ctl.saveEdit("Dat kan.\nPast dinsdag om 10 uur?")
        runCurrent()
        assertEquals(TranscriptPatchRequest.correct(2, EDITABLE.segments[2].text, "Dat kan. Past dinsdag om 10 uur?"), r.link.sent.single())
        assertNull(r.link.sent.single().remember)
    }

    @Test
    fun nothingChangedJustClosesAndBadInputStaysOpen() = runTest {
        val r = opened()
        r.ctl.startEdit(1)
        r.ctl.saveEdit(EDITABLE.segments[1].text)
        assertNull(r.state.edit)
        assertTrue(r.link.sent.isEmpty())
        // Empty words, or a sentence as the spelling: said in the editor, nothing sent.
        r.ctl.startEdit(1)
        r.ctl.saveEdit("   ")
        assertEquals(TranscriptRules.EDIT_EMPTY, r.state.edit!!.error)
        r.ctl.saveEdit("Goedemiddag, met Alex.", remember = "Goedemiddag met Alex ik wil mijn afspraak verzetten")
        assertTrue(r.state.edit!!.error!!.isNotEmpty())
        assertTrue(r.link.sent.isEmpty())
        r.ctl.cancelEdit()
        assertNull(r.state.edit)
    }

    @Test
    fun aReadOnlyTranscriptCantBeEdited() = runTest {
        val r = Rig(this)
        r.link.reads += EDITABLE.copy(editable = null)
        r.ctl.open(ID)
        runCurrent()
        r.ctl.startEdit(0)
        assertNull(r.state.edit)
        r.ctl.regenerate()
        runCurrent()
        assertTrue(r.link.sent.isEmpty())
        // Out of range on an editable one: nothing opens either.
        r.link.reads += EDITABLE
        r.ctl.retry()
        runCurrent()
        r.ctl.startEdit(EDITABLE.segments.size)
        assertNull(r.state.edit)
    }

    @Test
    fun changedOnAnotherPhoneReloadsAndSaysSo() = runTest {
        val r = opened()
        r.ctl.startEdit(0)
        r.link.patches += ApiException(409, TranscriptController.CHANGED)
        r.link.reads += EDITED
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        assertNull(r.state.edit)
        assertEquals(EDITED, r.state.transcript)
        assertEquals(TranscriptRules.CHANGED_ELSEWHERE, r.state.notice)
        assertEquals(2, r.link.readCount)
    }

    @Test
    fun aRefusalKeepsTheEditorOpenWithWhy() = runTest {
        val r = opened()
        r.ctl.startEdit(0)
        r.link.patches += IOException("no route")
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        assertEquals(TranscriptEdit(0, sending = false, error = TranscriptRules.CANT_REACH), r.state.edit)
        assertEquals(EDITABLE, r.state.transcript)
        r.link.patches += ApiException(422, "invalid_field", field = "text")
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        assertEquals(TranscriptRules.editRefusal("invalid_field"), r.state.edit!!.error)
        // Then it goes through.
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        assertNull(r.state.edit)
        assertEquals(3, r.link.sent.size)
    }

    @Test
    fun updateSummaryAsksForANewOneAndTheEventBringsIt() = runTest {
        val r = opened()
        r.link.hold = CompletableDeferred()
        r.ctl.regenerate()
        runCurrent()
        assertTrue(r.state.regenerating)
        // Asked twice: sent once.
        r.ctl.regenerate()
        // An event while it is on its way doesn't read over it.
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        runCurrent()
        assertEquals(1, r.link.readCount)
        r.link.reads += EDITED
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(listOf(TranscriptPatchRequest.regenerate()), r.link.sent)
        assertFalse(r.state.regenerating)
        assertTrue(r.state.transcript!!.updatingSummary)
        assertNull(r.state.notice)
        // A reconnect reads again while the summary is still being made.
        r.link.reads += EDITED
        r.ctl.onStreamHello()
        runCurrent()
        assertEquals(3, r.link.readCount)
        // Ready to ready: the `transcript` event brings the new summary.
        val done = EDITED.copy(summaryPending = false, summary = "Nieuwe samenvatting.")
        r.link.reads += done
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        runCurrent()
        assertEquals(done, r.state.transcript)
        assertFalse(r.state.transcript!!.updatingSummary)
        // Even a settled transcript can change on another phone while disconnected.
        r.link.reads += EDITED
        r.ctl.onStreamHello()
        runCurrent()
        assertEquals(5, r.link.readCount)
        assertEquals(EDITED, r.state.transcript)
    }

    @Test
    fun summaryCompletedBeforePatchResponseIsShown() = runTest {
        val r = opened()
        r.link.hold = CompletableDeferred()
        r.ctl.regenerate()
        runCurrent()
        val done = EDITED.copy(summaryPending = false, summary = "Nieuwe samenvatting.")
        r.link.reads += done
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(done, r.state.transcript)
        assertEquals(2, r.link.readCount)
    }

    @Test
    fun aFailedUpdateSaysSo() = runTest {
        val r = opened()
        r.link.patches += ApiException(503, "http_503")
        r.ctl.regenerate()
        runCurrent()
        assertFalse(r.state.regenerating)
        assertEquals(TranscriptRules.REGENERATE_FAILED, r.state.notice)
        assertEquals(EDITABLE, r.state.transcript)
    }

    @Test
    fun aReloadKeepsTheEditorUnlessItsLineChanged() = runTest {
        val r = opened()
        r.ctl.startEdit(1)
        // Another line changed elsewhere: the editor stays.
        r.link.reads += EDITED.copy(editable = true)
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        runCurrent()
        assertEquals(TranscriptEdit(1), r.state.edit)
        // Its own line changed: it closes and says so.
        r.ctl.cancelEdit()
        r.ctl.startEdit(0)
        r.link.reads += EDITED.copy(segments = EDITED.segments.mapIndexed { i, s -> if (i == 0) s.copy(text = "Iets anders.") else s })
        r.ctl.onEvent(TranscriptEvent(ID, TranscriptState.READY))
        runCurrent()
        assertNull(r.state.edit)
        assertEquals(TranscriptRules.CHANGED_ELSEWHERE, r.state.notice)
    }

    @Test
    fun a401SignsOutAndADeletedCallIsGone() = runTest {
        val r = opened()
        r.ctl.startEdit(0)
        r.link.patches += ApiException(401, "unauthorized")
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        assertEquals(1, r.signedOut)
        assertNull(r.state.edit)
        r.link.patches += ApiException(404, "not_found")
        r.ctl.regenerate()
        runCurrent()
        assertEquals(Phase.NOT_FOUND, r.state.phase)
        assertNull(r.state.transcript)
    }

    @Test
    fun deletingACallDropsAnEditOnItsWay() = runTest {
        val r = opened()
        r.link.hold = CompletableDeferred()
        r.ctl.startEdit(0)
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        r.ctl.onDeleted(listOf(ID))
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(Phase.NOT_FOUND, r.state.phase)
        assertNull(r.state.transcript)
    }

    @Test
    fun closingDropsAnAnswerOnItsWay() = runTest {
        val r = opened()
        r.link.hold = CompletableDeferred()
        r.ctl.startEdit(0)
        r.ctl.saveEdit(PATCH.text!!)
        runCurrent()
        r.ctl.close()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(TranscriptView(), r.state)
    }
}
