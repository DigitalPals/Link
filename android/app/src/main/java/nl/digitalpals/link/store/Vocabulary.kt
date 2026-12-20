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
import nl.digitalpals.link.api.Vocabulary
import nl.digitalpals.link.domain.VocabularyRules

/** `GET` and `PUT /v1/vocabulary` (docs/transcripts.md, “Vocabulary”), behind an interface for tests. */
interface VocabularyBackend {
    suspend fun get(): Vocabulary

    suspend fun put(request: Vocabulary): Vocabulary
}

class ApiVocabularyBackend(private val api: LinkApi) : VocabularyBackend {
    override suspend fun get() = api.vocabulary()

    override suspend fun put(request: Vocabulary) = api.putVocabulary(request)
}

/** What the Vocabulary page and the transcript's offer show. */
data class VocabularyView(
    val phase: Phase = Phase.CLOSED,
    /** Link's last answer; kept on a failed read. */
    val vocabulary: Vocabulary? = null,
    /** A change is on its way. */
    val sending: Boolean = false,
    /** Why the last change didn't go through. */
    val error: String? = null,
    /** A one-off line after a change (“Added”, “Removed”); cleared once shown. */
    val notice: String? = null,
) {
    enum class Phase {
        CLOSED,
        LOADING,
        READY,

        /** `403 home_lan_only`: the list is seen and changed only at home. */
        AWAY,

        /** `404`: a Link older than the vocabulary. */
        NOT_OFFERED,
        UNREACHABLE,
    }

    val terms: List<String> get() = vocabulary?.terms.orEmpty()

    /** Adds and removes are possible now. */
    val canChange: Boolean get() = phase == Phase.READY && vocabulary != null && !sending

    /** Never the terms: names are private. */
    override fun toString(): String = "VocabularyView($phase, ${terms.size} terms, sending=$sending, error=${error != null})"
}

/**
 * The personal vocabulary (docs/transcripts.md, “Vocabulary”): read when its page opens or the
 * transcript's offer needs it, changed one add or remove at a time. Each change sends the whole
 * list at the version it was read; on `409 vocabulary_changed` it reads again and makes the same
 * change once more. Held in memory only, never logged: logs carry counts and error codes. Runs
 * on the main thread (the app's scope).
 */
class VocabularyController(
    private val scope: CoroutineScope,
    private val backend: () -> VocabularyBackend?,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(VocabularyView())
    val state: StateFlow<VocabularyView> = _state

    private var job: Job? = null

    /** The page (or the transcript's offer) shows: read the list. */
    fun open() {
        if (_state.value.sending) return
        val b = backend() ?: return
        job?.cancel()
        _state.update { if (it.vocabulary == null) it.copy(phase = VocabularyView.Phase.LOADING) else it }
        job = scope.launch {
            val next = try {
                val v = b.get()
                _state.value.copy(phase = VocabularyView.Phase.READY, vocabulary = v)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "vocabulary: ${e.httpStatus} ${e.code}")
                if (e.httpStatus == 401) {
                    onUnauthorized()
                    return@launch
                }
                failed(e)
            } catch (e: Exception) {
                failed(null)
            }
            _state.value = next
        }
    }

    /** Adds [raw] at the end; already there: nothing is sent. */
    fun add(raw: String) = change(added = true, raw) { VocabularyRules.add(it, raw) }

    /** Takes [term] out. */
    fun remove(term: String) = change(added = false, term) { VocabularyRules.remove(it, term) }

    fun noticeShown() = _state.update { it.copy(notice = null) }

    fun clearError() = _state.update { it.copy(error = null) }

    /** Sign-out, or the detail and the page closed: the names go from memory. */
    fun clear() {
        job?.cancel()
        job = null
        _state.value = VocabularyView()
    }

    private fun change(added: Boolean, raw: String, apply: (List<String>) -> VocabularyRules.Change) {
        val s = _state.value
        val v = s.vocabulary ?: return
        if (!s.canChange) return
        val terms = when (val c = apply(v.terms)) {
            VocabularyRules.Change.Same -> {
                _state.value = s.copy(error = null, notice = if (added) VocabularyRules.added(raw.trim()) else null)
                return
            }
            is VocabularyRules.Change.Bad -> {
                _state.value = s.copy(error = c.why)
                return
            }
            is VocabularyRules.Change.Ok -> c.terms
        }
        val b = backend() ?: return
        job?.cancel()
        _state.value = s.copy(sending = true, error = null, notice = null)
        job = scope.launch {
            try {
                val saved = try {
                    b.put(Vocabulary(v.version, terms))
                } catch (e: ApiException) {
                    if (e.httpStatus != 409 || e.code != CHANGED) throw e
                    // Another phone changed it first: the same change on the list as it is now, once.
                    val fresh = b.get()
                    _state.update { it.copy(vocabulary = fresh) }
                    when (val again = apply(fresh.terms)) {
                        VocabularyRules.Change.Same -> fresh
                        is VocabularyRules.Change.Bad -> {
                            _state.update { it.copy(sending = false, error = again.why) }
                            return@launch
                        }
                        is VocabularyRules.Change.Ok -> b.put(Vocabulary(fresh.version, again.terms))
                    }
                }
                val term = raw.trim()
                _state.value = VocabularyView(
                    VocabularyView.Phase.READY,
                    saved,
                    notice = if (added) VocabularyRules.added(term) else VocabularyRules.removed(term),
                )
                Log.i(TAG, "vocabulary v${saved.version}: ${saved.terms.size} terms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "vocabulary change: ${e.httpStatus} ${e.code}")
                if (e.httpStatus == 401) {
                    _state.update { it.copy(sending = false) }
                    onUnauthorized()
                    return@launch
                }
                val why = when {
                    e.httpStatus == 409 -> VocabularyRules.CHANGED
                    e.code == HOME_ONLY -> VocabularyRules.HOME_ONLY
                    e.httpStatus == 422 -> VocabularyRules.NOT_TAKEN
                    else -> VocabularyRules.CANT_REACH
                }
                _state.update { it.copy(sending = false, error = why) }
                if (e.httpStatus == 409) open()
            } catch (e: Exception) {
                _state.update { it.copy(sending = false, error = VocabularyRules.CANT_REACH) }
            }
        }
    }

    /** No list: what already shows stays, with nothing shown the reason. */
    private fun failed(e: ApiException?): VocabularyView {
        val s = _state.value
        val phase = when {
            e?.code == HOME_ONLY -> VocabularyView.Phase.AWAY
            e?.httpStatus == 404 -> VocabularyView.Phase.NOT_OFFERED
            else -> VocabularyView.Phase.UNREACHABLE
        }
        // Away from home the list may not show, even one read earlier.
        if (phase == VocabularyView.Phase.AWAY || phase == VocabularyView.Phase.NOT_OFFERED) return VocabularyView(phase)
        return if (s.vocabulary != null) s.copy(phase = VocabularyView.Phase.READY) else VocabularyView(phase)
    }

    internal companion object {
        const val TAG = "LinkVocabulary"
        const val CHANGED = "vocabulary_changed"
        const val HOME_ONLY = "home_lan_only"
    }
}
