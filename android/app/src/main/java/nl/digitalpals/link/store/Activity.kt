package nl.digitalpals.link.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ActivityEvent
import nl.digitalpals.link.api.ActivityResponse
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.domain.ActivityRules

/** GET /v1/activity (contract 4.17), behind an interface for tests. */
fun interface ActivityBackend {
    suspend fun activity(limit: Int, before: String?): ActivityResponse
}

class ApiActivityBackend(private val api: LinkApi) : ActivityBackend {
    override suspend fun activity(limit: Int, before: String?) = api.activity(limit, before)
}

/** The Link tab's Activity and the Event log page. */
data class ActivityState(
    /** Newest first: the newest page, then any older pages asked for with Show older. */
    val events: List<ActivityEvent> = emptyList(),
    /** Older events follow the last one. */
    val more: Boolean = false,
    /** Link answered at least once. */
    val loaded: Boolean = false,
    /** Show older is on its way. */
    val loadingMore: Boolean = false,
    /** 404: an older Link without the activity log. The Link tab's section and the Event log row hide. */
    val notFound: Boolean = false,
    /** The last read had no answer: what's shown stays. */
    val unreachable: Boolean = false,
    /** 403 `device_disabled`. */
    val paused: Boolean = false,
) {
    override fun toString(): String = "ActivityState(events=${events.size}, more=$more, notFound=$notFound)"
}

/**
 * Reads Link's activity log: the newest page when the Link tab or the Event log shows and every
 * 30 s while one does ([setVisible]), never in the background; older pages on [loadMore], with
 * the last event's id as `before`. A newer read keeps the older pages already shown below it.
 * An answer to a read older than one already used is dropped, and so is an older page that no
 * longer continues the list. Once Link answers `404` (an older Link) it isn't asked again until
 * the event stream reconnects ([onStreamHello]) or the app starts again. Runs on the main
 * thread (the app's scope).
 */
class ActivityController(
    private val scope: CoroutineScope,
    private val backend: () -> ActivityBackend?,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(ActivityState())
    val state: StateFlow<ActivityState> = _state

    private var epoch = 0
    private var seq = 0L
    private var applied = 0L
    private var reading = false
    private var visible = false
    private var pollJob: Job? = null

    /** Link answered `404`: no reads until the stream reconnects. */
    private var missing = false

    /** The Link tab or the Event log shows (and the app is in front): read now and every 30 s. */
    fun setVisible(shown: Boolean) {
        if (shown == visible) return
        visible = shown
        pollJob?.cancel()
        pollJob = null
        if (shown) poll()
    }

    private fun poll() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (!missing) {
                read()
                if (missing) break
                delay(POLL_MS)
            }
        }
    }

    /**
     * The event stream (re)connected: Link may have restarted as a newer version, so one that
     * answered `404` is asked again (and polled again while the Link tab or the Event log shows).
     */
    fun onStreamHello() {
        if (!missing) return
        missing = false
        if (visible) poll()
    }

    /** A `server.changed` push or pull to refresh: read the newest page once. */
    fun refresh() {
        scope.launch { read() }
    }

    /** Show older: the page before the last event shown. */
    fun loadMore() {
        val s = _state.value
        if (s.loadingMore || !s.more || s.notFound || s.paused) return
        val before = s.events.lastOrNull()?.id ?: return
        val b = backend() ?: return
        val mine = epoch
        _state.update { it.copy(loadingMore = true) }
        scope.launch {
            try {
                val r = b.activity(ActivityRules.PAGE, before)
                if (mine != epoch) return@launch
                _state.update { cur ->
                    // A newer read since may have changed the list's end: this page no longer follows it.
                    if (cur.events.lastOrNull()?.id != before) return@update cur
                    val seen = cur.events.mapTo(HashSet()) { it.id }
                    cur.copy(events = cur.events + r.events.filter { it.id !in seen }, more = r.more, unreachable = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine == epoch) fail(e)
            } finally {
                if (mine == epoch) _state.update { it.copy(loadingMore = false) }
            }
        }
    }

    /** Sign-out: everything goes; late answers are dropped. */
    fun clear() {
        epoch++
        reading = false
        visible = false
        missing = false
        pollJob?.cancel()
        pollJob = null
        _state.value = ActivityState()
    }

    private suspend fun read() {
        if (reading || missing) return
        val b = backend() ?: return
        val mine = epoch
        val ticket = ++seq
        reading = true
        try {
            val r = b.activity(ActivityRules.PAGE, null)
            if (mine != epoch || ticket <= applied) return
            applied = ticket
            _state.update { cur -> cur.copy(events = merge(cur, r), more = moreAfter(cur, r), loaded = true, notFound = false, unreachable = false, paused = false) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mine == epoch) fail(e)
        } finally {
            if (mine == epoch) reading = false
        }
    }

    /** The newest page, then the older events already shown after its last one. */
    private fun merge(cur: ActivityState, r: ActivityResponse): List<ActivityEvent> {
        val tail = tailAfter(cur, r) ?: return r.events
        return r.events + tail
    }

    /** Older events kept below [r]'s page, or null when the page doesn't reach them (only the page shows). */
    private fun tailAfter(cur: ActivityState, r: ActivityResponse): List<ActivityEvent>? {
        val last = r.events.lastOrNull() ?: return null
        val at = cur.events.indexOfFirst { it.id == last.id }
        if (at < 0) return null
        return cur.events.subList(at + 1, cur.events.size).toList()
    }

    /** Older events follow: the kept tail's word when one is kept, else the page's. */
    private fun moreAfter(cur: ActivityState, r: ActivityResponse): Boolean = if (tailAfter(cur, r) != null) cur.more else r.more

    private fun fail(e: Throwable) {
        val api = e as? ApiException
        when {
            api == null -> _state.update { it.copy(unreachable = true) }
            api.httpStatus == 401 -> onUnauthorized()
            api.code == "device_disabled" -> _state.update { it.copy(paused = true) }
            api.httpStatus == 404 -> {
                missing = true
                _state.value = ActivityState(notFound = true, loaded = true)
            }
            else -> _state.update { it.copy(unreachable = true) }
        }
    }

    companion object {
        /** While the Link tab or the Event log shows. */
        const val POLL_MS = 30_000L
    }
}
