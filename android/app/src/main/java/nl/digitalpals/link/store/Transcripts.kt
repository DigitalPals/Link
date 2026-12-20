package nl.digitalpals.link.store

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.TranscriptEvent
import nl.digitalpals.link.api.TranscriptPatchRequest
import nl.digitalpals.link.api.TranscriptResponse
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.domain.VocabularyRules

/** `GET` and `PATCH /v1/calls/{call_id}/transcript` (contract 4.14), behind an interface for tests. */
fun interface TranscriptBackend {
    suspend fun get(callId: String): TranscriptResponse

    /** A correction, or the summary made again; an older Link has no PATCH. */
    suspend fun patch(callId: String, request: TranscriptPatchRequest): TranscriptResponse = throw ApiException(404, "not_found")
}

class ApiTranscriptBackend(private val api: LinkApi) : TranscriptBackend {
    override suspend fun get(callId: String) = api.transcript(callId)

    override suspend fun patch(callId: String, request: TranscriptPatchRequest) = api.patchTranscript(callId, request)
}

/** The correction being made to one segment: its place, and how sending it goes. */
data class TranscriptEdit(
    val index: Int,
    val sending: Boolean = false,
    /** Why the last Save didn't go through; the editor stays open with the words as typed. */
    val error: String? = null,
)

/** What the call's detail shows. */
data class TranscriptView(
    /** The call whose detail is open; null while none is. */
    val callId: String? = null,
    val phase: Phase = Phase.CLOSED,
    /** Link's last answer for [callId]; kept on a failed reload, dropped when the detail closes. */
    val transcript: TranscriptResponse? = null,
    /** A read is on its way while something already shows. */
    val refreshing: Boolean = false,
    /** The segment the editor is open for; null while none is. */
    val edit: TranscriptEdit? = null,
    /** Update summary was tapped and Link hasn't answered yet. */
    val regenerating: Boolean = false,
    /** A one-off line for the detail (changed on another phone, not saved); cleared once shown. */
    val notice: String? = null,
) {
    enum class Phase {
        CLOSED,

        /** The first read is on its way. */
        LOADING,
        READY,
        PENDING,
        FAILED,

        /** `404`: no transcript, a deleted call, or an older server. */
        NOT_FOUND,

        /** No answer, and nothing to show yet. */
        UNREACHABLE,

        /** `403 device_disabled`. */
        PAUSED,
    }

    /** Never the transcript: it is private. */
    override fun toString(): String = "TranscriptView($callId, $phase, refreshing=$refreshing, edit=${edit?.index})"
}

/**
 * The open call's transcript (docs/transcripts.md, “In the apps”). Read when the detail opens,
 * again on the `transcript` event for that call and when the event stream reconnects (an event
 * may have been missed). Held in memory only while the detail shows, never written to disk, and
 * never logged: logs carry the call id, the state and error codes. Runs on the main thread (the
 * app's scope).
 */
class TranscriptController(
    private val scope: CoroutineScope,
    private val backend: () -> TranscriptBackend?,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(TranscriptView())
    val state: StateFlow<TranscriptView> = _state

    private var job: Job? = null
    private var patchJob: Job? = null
    private var reloadAfterPatch = false

    /** The detail of [callId] opens (or shows again): read it. */
    fun open(callId: String) {
        val s = _state.value
        if (s.callId != callId) {
            job?.cancel()
            patchJob?.cancel()
            _state.value = TranscriptView(callId = callId, phase = TranscriptView.Phase.LOADING)
        }
        load(callId)
    }

    /** The detail closed: its text goes from memory. */
    fun close() {
        job?.cancel()
        job = null
        patchJob?.cancel()
        patchJob = null
        _state.value = TranscriptView()
    }

    /** The detail's Try again. */
    fun retry() {
        _state.value.callId?.let(::load)
    }

    /**
     * A `transcript` event: the open call's transcript changed, its state or (ready to ready) its
     * text or summary after a correction on any phone. A fast worker or another phone may
     * already have changed the transcript again by the time our PATCH response arrives.
     */
    fun onEvent(event: TranscriptEvent) {
        val open = _state.value.callId ?: return
        if (event.callId == open) refreshFromStream(open)
    }

    private fun refreshFromStream(callId: String) {
        if (patchJob?.isActive == true) reloadAfterPatch = true else load(callId)
    }

    /** The event stream (re)connected: an event may have been missed while it was down. */
    fun onStreamHello() {
        val s = _state.value
        val open = s.callId ?: return
        val settled = s.phase == TranscriptView.Phase.FAILED ||
            (s.phase == TranscriptView.Phase.READY && s.transcript?.canEdit != true && s.transcript?.updatingSummary != true)
        if (!settled) refreshFromStream(open)
    }

    // ---- corrections (docs/transcripts.md, “Corrections”) ------------------------------------

    /** Edit on segment [index]: opens the editor when Link lets this transcript change. */
    fun startEdit(index: Int) {
        val s = _state.value
        val t = s.transcript ?: return
        if (!t.canEdit || index !in t.segments.indices || s.edit?.sending == true) return
        _state.value = s.copy(edit = TranscriptEdit(index), notice = null)
    }

    /** The editor's Cancel (or Back): nothing is sent; one on its way still lands. */
    fun cancelEdit() {
        _state.update { if (it.edit?.sending == true) it else it.copy(edit = null) }
    }

    /**
     * The editor's Save: [text] for the open segment, made against the text this phone shows,
     * with [remember] (a spelling, never a sentence) when the owner asked for one. Nothing changed and
     * nothing to remember: the editor just closes.
     */
    fun saveEdit(text: String, remember: String? = null) {
        val s = _state.value
        val callId = s.callId ?: return
        val edit = s.edit ?: return
        if (edit.sending) return
        val segment = s.transcript?.segments?.getOrNull(edit.index) ?: return
        val corrected = text.lineSequence().joinToString(" ").trim()
        if (corrected.isEmpty()) {
            _state.value = s.copy(edit = edit.copy(error = TranscriptRules.EDIT_EMPTY))
            return
        }
        val spelling = remember?.let {
            when (val c = VocabularyRules.checkSpelling(it)) {
                is VocabularyRules.Check.Ok -> c.term
                is VocabularyRules.Check.Bad -> {
                    _state.value = s.copy(edit = edit.copy(error = c.why))
                    return
                }
            }
        }
        if (corrected == segment.text && spelling == null) {
            _state.value = s.copy(edit = null)
            return
        }
        send(callId, TranscriptPatchRequest.correct(edit.index, segment.text, corrected, spelling)) { TranscriptRules.editRefusal(it.code) }
    }

    /** Update summary: Link makes the summary again from the transcript as it now reads. */
    fun regenerate() {
        val s = _state.value
        val callId = s.callId ?: return
        if (s.transcript?.canEdit != true || s.regenerating || patchJob?.isActive == true) return
        send(callId, TranscriptPatchRequest.regenerate(), refusal = { TranscriptRules.REGENERATE_FAILED })
    }

    /** The detail showed [TranscriptView.notice]. */
    fun noticeShown() {
        _state.update { it.copy(notice = null) }
    }

    /**
     * Sends one PATCH: the answer replaces what shows. `409 transcript_changed` reloads (another
     * phone corrected it first) and says so; other refusals keep the editor open with [refusal]'s
     * words, or (no editor) show them as the notice.
     */
    private fun send(callId: String, request: TranscriptPatchRequest, refusal: (ApiException) -> String) {
        val b = backend() ?: return
        val regenerate = request.regenerate == true
        job?.cancel()
        _state.update { it.copy(edit = it.edit?.copy(sending = true, error = null), regenerating = regenerate, refreshing = false, notice = null) }
        reloadAfterPatch = false
        patchJob = scope.launch {
            try {
                val t = b.patch(callId, request)
                if (_state.value.callId != callId) return@launch
                _state.value = TranscriptView(callId, phaseOf(t.state), t, notice = if (regenerate) null else TranscriptRules.EDITED)
                if (reloadAfterPatch) load(callId)
                Log.i(TAG, "transcript of call=$callId: ${if (regenerate) "summary asked" else "corrected"}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "transcript change of call=$callId: ${e.httpStatus} ${e.code}")
                if (_state.value.callId != callId) return@launch
                when {
                    e.httpStatus == 401 -> {
                        _state.update { it.copy(edit = null, regenerating = false) }
                        onUnauthorized()
                    }
                    e.httpStatus == 404 -> _state.value = TranscriptView(callId, TranscriptView.Phase.NOT_FOUND)
                    e.httpStatus == 409 && e.code == CHANGED -> {
                        _state.update { it.copy(edit = null, regenerating = false, notice = TranscriptRules.CHANGED_ELSEWHERE) }
                        patchJob = null
                        load(callId)
                    }
                    else -> refused(refusal(e))
                }
            } catch (e: Exception) {
                if (_state.value.callId == callId) refused(TranscriptRules.CANT_REACH)
            }
        }
    }

    /** Not taken: an open editor shows [why] and keeps the words; else the detail's notice does. */
    private fun refused(why: String) {
        _state.update { s ->
            val edit = s.edit
            if (edit != null) s.copy(edit = edit.copy(sending = false, error = why), regenerating = false) else s.copy(regenerating = false, notice = why)
        }
    }

    /** Calls deleted (here or on another phone): an open one's transcript is gone with it. */
    fun onDeleted(callIds: Collection<String>) {
        val open = _state.value.callId ?: return
        if (open in callIds) {
            job?.cancel()
            patchJob?.cancel()
            _state.value = TranscriptView(callId = open, phase = TranscriptView.Phase.NOT_FOUND)
        }
    }

    /** Sign-out: everything goes. */
    fun clear() = close()

    private fun load(callId: String) {
        val b = backend() ?: return
        job?.cancel()
        _state.update { if (it.callId == callId && it.phase != TranscriptView.Phase.LOADING) it.copy(refreshing = true) else it }
        job = scope.launch {
            val next = try {
                val t = b.get(callId)
                TranscriptView(callId, phaseOf(t.state), t)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "transcript of call=$callId: ${e.httpStatus} ${e.code}")
                when {
                    e.httpStatus == 401 -> {
                        onUnauthorized()
                        return@launch
                    }
                    e.httpStatus == 404 -> TranscriptView(callId, TranscriptView.Phase.NOT_FOUND)
                    e.code == "device_disabled" -> unanswered(callId, TranscriptView.Phase.PAUSED)
                    else -> unanswered(callId, TranscriptView.Phase.UNREACHABLE)
                }
            } catch (e: Exception) {
                unanswered(callId, TranscriptView.Phase.UNREACHABLE)
            }
            if (_state.value.callId != callId) return@launch
            _state.value = keepEditing(_state.value, next)
            Log.i(TAG, "transcript of call=$callId: ${next.phase}")
        }
    }

    /**
     * A fresh read while the editor is open: it stays open when its segment still reads the same;
     * if another phone changed it, it closes and says so. A notice not yet shown stays.
     */
    private fun keepEditing(was: TranscriptView, next: TranscriptView): TranscriptView {
        val edit = was.edit ?: return next.copy(notice = next.notice ?: was.notice)
        if (next.transcript == null) return next
        val before = was.transcript?.segments?.getOrNull(edit.index)?.text
        val after = next.transcript.segments.getOrNull(edit.index)?.text
        return if (next.transcript.canEdit && before == after) {
            next.copy(edit = edit, notice = was.notice)
        } else {
            next.copy(notice = TranscriptRules.CHANGED_ELSEWHERE)
        }
    }

    /** No answer: what already shows stays; with nothing shown, [phase]. */
    private fun unanswered(callId: String, phase: TranscriptView.Phase): TranscriptView {
        val s = _state.value
        val shown = s.callId == callId && s.transcript != null
        return if (shown) s.copy(refreshing = false) else TranscriptView(callId, phase)
    }

    internal companion object {
        const val TAG = "LinkTranscripts"

        /** `409`: the segment no longer reads as this phone showed it. */
        const val CHANGED = "transcript_changed"

        fun phaseOf(state: String): TranscriptView.Phase = when (state) {
            TranscriptState.READY -> TranscriptView.Phase.READY
            TranscriptState.PENDING -> TranscriptView.Phase.PENDING
            // Failed, and a state a newer server adds: no transcript to show.
            else -> TranscriptView.Phase.FAILED
        }
    }
}
