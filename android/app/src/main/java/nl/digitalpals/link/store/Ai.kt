package nl.digitalpals.link.store

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.AiStatus
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.domain.ConversationSearchRules

// ---- conversation search (POST /v1/history/search) ---------------------------------------------

/** POST /v1/history/search, behind an interface for tests. */
fun interface HistorySearchBackend {
    suspend fun search(query: String, before: String?): HistoryResponse
}

class ApiHistorySearchBackend(private val api: LinkApi) : HistorySearchBackend {
    override suspend fun search(query: String, before: String?) = api.searchHistory(query, before)
}

/** What the search shows under “In conversations”. Held in memory only: never logged or saved. */
data class ConversationSearchState(
    /** The words the [entries] are for; null: nothing searched. */
    val query: String? = null,
    val entries: List<HistoryEntry> = emptyList(),
    /** The next page's cursor; null: no more. */
    val nextBefore: String? = null,
    /** A search (or the next page) is on its way. */
    val loading: Boolean = false,
    /** The last search had no answer: Try again. */
    val failed: Boolean = false,
    /** Typed more than [ConversationSearchRules.MAX] characters: nothing is sent. */
    val tooLong: Boolean = false,
    /** `404`: a Link older than the search. The section hides. */
    val notOffered: Boolean = false,
) {
    val hasMore: Boolean get() = nextBefore != null

    /** Never the words or the calls. */
    override fun toString(): String =
        "ConversationSearchState(${entries.size} calls, loading=$loading, failed=$failed, more=$hasMore, notOffered=$notOffered)"
}

/**
 * Searching calls by what was said (POST /v1/history/search). Each keystroke calls [onQuery];
 * after [ConversationSearchRules.DEBOUNCE_MS] without another the trimmed words go to Link.
 * A newer query cancels the one on its way, and an answer for words no longer shown is dropped
 * (stale), so results never jump back. [more] reads the next page with the last answer's
 * opaque cursor. Runs on the main thread (the app's scope).
 */
class ConversationSearchController(
    private val scope: CoroutineScope,
    private val backend: () -> HistorySearchBackend?,
    private val onUnauthorized: () -> Unit = {},
    private val debounceMs: Long = ConversationSearchRules.DEBOUNCE_MS,
) {
    private val _state = MutableStateFlow(ConversationSearchState())
    val state: StateFlow<ConversationSearchState> = _state

    private var job: Job? = null

    /** The words the newest search is for: an answer for other words is stale. */
    private var current: String? = null

    /** Invalidate cancelled requests even if the same words are entered again. */
    private var epoch = 0

    /** The search field changed. Blank, or the same words, cancels nothing new. */
    fun onQuery(typed: String) {
        if (_state.value.notOffered) return
        val q = ConversationSearchRules.query(typed)
        if (q != null && q == current && !_state.value.failed) return
        epoch++
        job?.cancel()
        job = null
        current = q
        if (q == null) {
            _state.value = ConversationSearchState(tooLong = ConversationSearchRules.tooLong(typed))
            return
        }
        // Results for other words go at once; the new ones show when Link answers.
        _state.value = ConversationSearchState(query = q, loading = true)
        val mine = epoch
        job = scope.launch {
            delay(debounceMs)
            load(q, before = null, mine)
        }
    }

    /** The next page of the words shown. */
    fun more() {
        val s = _state.value
        val q = s.query ?: return
        val before = s.nextBefore ?: return
        if (s.loading) return
        _state.update { it.copy(loading = true, failed = false) }
        val mine = epoch
        job = scope.launch { load(q, before, mine) }
    }

    /** Try again after a search without an answer. */
    fun retry() {
        val s = _state.value
        val q = s.query ?: return
        if (s.loading) return
        if (s.nextBefore != null) return more()
        _state.update { it.copy(loading = true, failed = false) }
        val mine = epoch
        job = scope.launch { load(q, null, mine) }
    }

    /** The search closed: nothing is kept. */
    fun close() {
        epoch++
        job?.cancel()
        job = null
        current = null
        val notOffered = _state.value.notOffered
        _state.value = ConversationSearchState(notOffered = notOffered)
    }

    /** Sign-out, or another server. */
    fun clear() {
        epoch++
        job?.cancel()
        job = null
        current = null
        _state.value = ConversationSearchState()
    }

    /** A call the search found, for its detail when it isn't in Recents' list. */
    fun entry(callId: String): HistoryEntry? = _state.value.entries.firstOrNull { it.callId == callId }

    private suspend fun load(q: String, before: String?, mine: Int) {
        val b = backend() ?: return settle(q, mine) { it.copy(loading = false, failed = true) }
        try {
            val page = b.search(q, before)
            settle(q, mine) { s ->
                val base = if (before == null) emptyList() else s.entries
                val seen = base.mapTo(HashSet()) { it.callId }
                s.copy(entries = base + page.entries.filter { seen.add(it.callId) }, nextBefore = page.nextBefore, loading = false, failed = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Log.w(TAG, "search refused: ${e.httpStatus} ${e.code}")
            when {
                e.httpStatus == 401 -> {
                    if (mine == epoch) onUnauthorized()
                    settle(q, mine) { it.copy(loading = false) }
                }
                e.httpStatus == 404 -> if (mine == epoch) _state.value = ConversationSearchState(notOffered = true)
                else -> settle(q, mine) { it.copy(loading = false, failed = true) }
            }
        } catch (e: Exception) {
            settle(q, mine) { it.copy(loading = false, failed = true) }
        }
    }

    /** Applies [f] only while [q] is still the words shown, for the same account: else the answer is stale. */
    private inline fun settle(q: String, mine: Int, f: (ConversationSearchState) -> ConversationSearchState) {
        if (mine != epoch || q != current || _state.value.query != q) return
        _state.update(f)
    }

    private companion object {
        const val TAG = "LinkSearch"
    }
}

// ---- AI status (GET /v1/ai/status) -------------------------------------------------------------

/** GET /v1/ai/status, behind an interface for tests. */
fun interface AiStatusBackend {
    suspend fun get(): AiStatus
}

class ApiAiStatusBackend(private val api: LinkApi) : AiStatusBackend {
    override suspend fun get() = api.aiStatus()
}

data class AiStatusState(
    /** Link's last answer; kept while Link can't be reached. */
    val status: AiStatus? = null,
    val loading: Boolean = false,
    val unreachable: Boolean = false,
    /** `404`: a Link older than the status. Its card hides. */
    val notFound: Boolean = false,
)

/** Link AI's status card and the server page's row: read when they show, never in the background. */
class AiStatusController(
    private val scope: CoroutineScope,
    private val backend: () -> AiStatusBackend?,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(AiStatusState())
    val state: StateFlow<AiStatusState> = _state

    private var job: Job? = null
    private var epoch = 0

    fun refresh() {
        if (job?.isActive == true) return
        val b = backend() ?: return
        val mine = epoch
        _state.update { it.copy(loading = true) }
        job = scope.launch {
            try {
                val s = b.get()
                if (mine == epoch) _state.value = AiStatusState(status = s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (mine != epoch) return@launch
                Log.w(TAG, "ai status refused: ${e.httpStatus} ${e.code}")
                when (e.httpStatus) {
                    401 -> {
                        _state.update { it.copy(loading = false) }
                        onUnauthorized()
                    }
                    404 -> _state.value = AiStatusState(notFound = true)
                    else -> _state.update { it.copy(loading = false, unreachable = true) }
                }
            } catch (e: Exception) {
                if (mine == epoch) _state.update { it.copy(loading = false, unreachable = true) }
            }
        }
    }

    fun clear() {
        epoch++
        job?.cancel()
        job = null
        _state.value = AiStatusState()
    }

    private companion object {
        const val TAG = "LinkAiStatus"
    }
}
