package nl.digitalpals.link.store

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.StatusRules

/** GET /v1/status (contract 4.11), behind an interface for tests. */
fun interface StatusBackend {
    suspend fun status(): Dated<StatusResponse>
}

class ApiStatusBackend(private val api: LinkApi) : StatusBackend {
    override suspend fun status() = api.status()
}

/** What the Status screen and the top bars' signal show. */
data class StatusState(
    /** Link's last answer; kept, greyed, while Link can't be reached. */
    val status: StatusResponse? = null,
    /** This phone's clock at that answer. */
    val answeredAtMs: Long? = null,
    /** Link's clock minus this phone's, from the answer's `Date`. */
    val offsetMs: Long = 0,
    /** 404: an older Link without GET /v1/status. The bars and Settings' Status row hide. */
    val notFound: Boolean = false,
    /** The last read had no answer. */
    val unreachable: Boolean = false,
    /** 403 `device_disabled`. */
    val paused: Boolean = false,
) {
    /** Settings shows its Status row: Link has the endpoint, as far as this phone knows. */
    val available: Boolean get() = !notFound

    /** What's shown isn't Link's word now: no answer lately. */
    fun stale(nowMs: Long): Boolean =
        unreachable || paused || answeredAtMs == null || nowMs - answeredAtMs > StatusRules.STALE_MS

    /** The top bars' signal; null hides it (no Gateway paired, or an older Link). */
    fun bars(nowMs: Long): StatusRules.Bars? = if (notFound) null else StatusRules.bars(status?.gateway, stale(nowMs))

    /** Link's clock now. */
    fun serverNow(nowMs: Long): Instant = Instant.ofEpochMilli(nowMs + offsetMs)
}

/**
 * Reads GET /v1/status: every 5 s while the Status screen shows ([setScreenVisible]),
 * every 30 s while a list with the signal bars shows ([setBarsVisible]), and never
 * otherwise. Reads one at a time; an answer to an older read never replaces a newer one.
 * Runs on the main thread (the app's scope); [clock] is this phone's clock.
 */
class StatusController(
    private val scope: CoroutineScope,
    private val backend: () -> StatusBackend?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(StatusState())
    val state: StateFlow<StatusState> = _state

    private var screen = false
    private var bars = false
    private var epoch = 0
    private var reading = false
    private var lastReadMs: Long? = null
    private var pollJob: Job? = null

    /** The Status screen shows (and the app is in front): read now and every 5 s. */
    fun setScreenVisible(shown: Boolean) {
        if (shown == screen) return
        screen = shown
        reschedule()
    }

    /** A list with the signal bars shows: read every 30 s, and now if the last read is older. */
    fun setBarsVisible(shown: Boolean) {
        if (shown == bars) return
        bars = shown
        reschedule()
    }

    /** The Gateway was paired or removed: read once now. */
    fun refresh() {
        scope.launch { read() }
    }

    /** Sign-out: everything goes; late answers are dropped. */
    fun clear() {
        epoch++
        screen = false
        bars = false
        reading = false
        lastReadMs = null
        pollJob?.cancel()
        pollJob = null
        _state.value = StatusState()
    }

    /** The current interval, or null when nothing shows. */
    internal fun intervalMs(): Long? = when {
        screen -> StatusRules.POLL_MS
        bars -> StatusRules.BARS_POLL_MS
        else -> null
    }

    private fun reschedule() {
        pollJob?.cancel()
        pollJob = null
        val interval = intervalMs() ?: return
        pollJob = scope.launch {
            // A read that ended just before (opening the screen from the bars) counts.
            val since = lastReadMs?.let { clock() - it }
            if (since != null && since in 0 until interval) delay(interval - since)
            while (true) {
                read()
                delay(interval)
            }
        }
    }

    private suspend fun read() {
        if (reading) return
        val b = backend() ?: return
        val mine = epoch
        reading = true
        try {
            val answer = b.status()
            if (mine != epoch) return
            val now = clock()
            lastReadMs = now
            _state.value = StatusState(
                status = answer.value,
                answeredAtMs = now,
                offsetMs = answer.date?.let { GatewayRules.clockOffsetMs(it, now) } ?: _state.value.offsetMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mine != epoch) return
            lastReadMs = clock()
            val api = e as? ApiException
            when {
                api == null -> _state.update { it.copy(unreachable = true) }
                api.httpStatus == 401 -> onUnauthorized()
                api.code == "device_disabled" -> _state.update { it.copy(paused = true) }
                api.httpStatus == 404 -> _state.value = StatusState(notFound = true)
                else -> _state.update { it.copy(unreachable = true) }
            }
        } finally {
            if (mine == epoch) reading = false
        }
    }
}
