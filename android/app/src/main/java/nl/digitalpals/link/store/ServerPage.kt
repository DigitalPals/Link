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
import nl.digitalpals.link.api.BackupsResponse
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.ReleasesResponse
import nl.digitalpals.link.api.RestartResponse
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.domain.ServerPageRules
import nl.digitalpals.link.domain.StatusRules.Tone

/** GET /v1/releases, GET /v1/backups and POST /v1/server/restart (contract 4.17), behind an interface for tests. */
interface ServerPageBackend {
    suspend fun releases(): ReleasesResponse
    suspend fun backups(): BackupsResponse
    suspend fun restart(target: String): RestartResponse
}

class ApiServerPageBackend(private val api: LinkApi) : ServerPageBackend {
    override suspend fun releases() = api.releases()
    override suspend fun backups() = api.backups()
    override suspend fun restart(target: String) = api.restartServer(target)
}

/** The Maintenance card's restart: asked, on its way, restarting, and how the last one went. */
data class RestartUi(
    /** The confirm sheet is open for this target (after the fingerprint check). */
    val asked: String? = null,
    /** The POST is on its way. */
    val sending: String? = null,
    /** Link accepted it: “Restarting…” until GET /v1/status shows it back. */
    val watch: ServerPageRules.Watch? = null,
    /** The last restart's line: restarted, slow, or refused. */
    val message: String? = null,
    val tone: Tone = Tone.NONE,
) {
    /** The buttons work: nothing on its way or restarting. */
    val idle: Boolean get() = sending == null && watch == null

    val restarting: String? get() = watch?.target
}

/** Link › Server's App releases, Backups and Maintenance. */
data class ServerPageState(
    val releases: ReleasesResponse? = null,
    val backups: BackupsResponse? = null,
    /**
     * 404 from the releases or the backups: an older Link without the server page. Its rows and
     * the Maintenance card hide. A 404 from the restart alone only says so under the buttons.
     */
    val notFound: Boolean = false,
    /** The last read had no answer: what's shown stays. */
    val unreachable: Boolean = false,
    /** 403 `device_disabled`. */
    val paused: Boolean = false,
    val restart: RestartUi = RestartUi(),
)

/**
 * Link › Server's pages: reads the releases and backups when the Server page, App releases,
 * Backups or the Gateway page opens ([open]), never in the background, and runs a restart:
 * the fingerprint check (in the UI), then [ask] opens the confirm sheet, then [restart] posts
 * it and watches [status] (read every 5 s while the Server page shows) for its return. A
 * restart is judged overdue only while the Server page is in front ([setShown]): in the
 * background Status isn't read, so its return can't be seen there.
 * Runs on the main thread (the app's scope); [clock] is this phone's clock.
 */
class ServerPageController(
    private val scope: CoroutineScope,
    private val backend: () -> ServerPageBackend?,
    private val status: StateFlow<StatusState>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(ServerPageState())
    val state: StateFlow<ServerPageState> = _state

    private var epoch = 0
    private var seq = 0L
    private var appliedReleases = 0L
    private var appliedBackups = 0L
    private var overdueJob: Job? = null
    private var shown = false

    init {
        scope.launch { status.collect { onStatus(it) } }
    }

    /** A page that shows releases or backups opened: read both once. */
    fun open() {
        val b = backend() ?: return
        val mine = epoch
        val ticket = ++seq
        scope.launch {
            read(mine) {
                val r = b.releases()
                if (mine == epoch && ticket > appliedReleases) {
                    appliedReleases = ticket
                    _state.update { it.copy(releases = r, unreachable = false, paused = false) }
                }
            }
        }
        scope.launch {
            read(mine) {
                val r = b.backups()
                if (mine == epoch && ticket > appliedBackups) {
                    appliedBackups = ticket
                    _state.update { it.copy(backups = r, unreachable = false, paused = false) }
                }
            }
        }
    }

    /** The fingerprint check passed: open the confirm sheet for [target]. */
    fun ask(target: String) {
        if (target !in RestartTarget.ALL) return
        val s = _state.value
        if (!s.restart.idle || s.notFound) return
        update { it.copy(asked = target, message = null) }
    }

    fun dismiss() = update { it.copy(asked = null) }

    /** The confirm sheet's Restart: POST /v1/server/restart. */
    fun restart() {
        val r = _state.value.restart
        val target = r.asked ?: return
        if (!r.idle) return
        val b = backend()
        if (b == null) {
            update { it.copy(asked = null) }
            return
        }
        val mine = epoch
        val startedAt = status.value.status?.server?.startedAt
        update { it.copy(asked = null, sending = target, message = null, tone = Tone.NONE) }
        scope.launch {
            try {
                b.restart(target)
                if (mine != epoch) return@launch
                val w = ServerPageRules.Watch(target, Instant.ofEpochMilli(clock()), startedAt)
                update { it.copy(sending = null, watch = w) }
                watchOverdue(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine != epoch) return@launch
                update { it.copy(sending = null) }
                val api = e as? ApiException
                when {
                    api?.httpStatus == 401 -> onUnauthorized()
                    api?.code == "device_disabled" -> _state.update { it.copy(paused = true) }
                    // A 404 here (a Link without restarts) says so; the releases and backups stay.
                    else -> update { it.copy(message = ServerPageRules.refusal(e), tone = Tone.WARN) }
                }
            }
        }
    }

    /** The message under the buttons goes (leaving the page). */
    fun dismissMessage() = update { if (it.watch == null) it.copy(message = null, tone = Tone.NONE) else it }

    /**
     * The Server page is in front (and the app with it), so Status is read every 5 s: a restart
     * may be judged overdue. Away from it no judgement is made; back in front, the first reads
     * decide, and the overdue line waits at least [SETTLE_MS] for them.
     */
    fun setShown(shown: Boolean) {
        if (shown == this.shown) return
        this.shown = shown
        overdueJob?.cancel()
        overdueJob = null
        if (shown) watchOverdue(SETTLE_MS)
    }

    /** Sign-out: everything goes; late answers are dropped. */
    fun clear() {
        epoch++
        overdueJob?.cancel()
        overdueJob = null
        _state.value = ServerPageState()
    }

    private fun onStatus(s: StatusState) {
        // No answer (or a paused phone) keeps Link's last answer: it says nothing new about the restart.
        if (s.unreachable || s.paused) return
        val st = s.status ?: return
        val w0 = _state.value.restart.watch ?: return
        val w = ServerPageRules.observe(w0, st)
        val now = Instant.ofEpochMilli(clock())
        when {
            ServerPageRules.done(w, st, now) -> {
                overdueJob?.cancel()
                update { it.copy(watch = null, message = ServerPageRules.restarted(w.target), tone = Tone.GOOD) }
            }
            // Only an answer read while the page is in front shows it hasn't come back.
            shown && ServerPageRules.overdue(w, now) -> {
                overdueJob?.cancel()
                overdue(w)
            }
            w != w0 -> update { it.copy(watch = w) }
        }
    }

    /** While the page is in front: the restart is overdue at 3 minutes, and not before [minWaitMs] from now. */
    private fun watchOverdue(minWaitMs: Long) {
        val w = _state.value.restart.watch ?: return
        if (!shown) return
        overdueJob?.cancel()
        overdueJob = scope.launch {
            delay(maxOf(OVERDUE_MS - (clock() - w.since.toEpochMilli()), minWaitMs))
            if (shown) overdue(w)
        }
    }

    /** “…hasn't come back after 3 minutes”, if [w] is still the restart being watched. */
    private fun overdue(w: ServerPageRules.Watch) = update {
        if (it.watch?.since == w.since && it.watch?.target == w.target) it.copy(watch = null, message = ServerPageRules.slow(w.target), tone = Tone.WARN) else it
    }

    private suspend fun read(mine: Int, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mine != epoch) return
            val api = e as? ApiException
            when {
                api == null -> _state.update { it.copy(unreachable = true) }
                api.httpStatus == 401 -> onUnauthorized()
                api.code == "device_disabled" -> _state.update { it.copy(paused = true) }
                api.httpStatus == 404 -> _state.update { it.copy(notFound = true) }
                else -> _state.update { it.copy(unreachable = true) }
            }
        }
    }

    private inline fun update(f: (RestartUi) -> RestartUi) = _state.update { it.copy(restart = f(it.restart)) }

    companion object {
        /** “Restarting…” gives up after this long without a sign of the return. */
        const val OVERDUE_MS = 180_000L

        /** Back on the page after that: Status reads first (now and 5 s later) before it gives up. */
        const val SETTLE_MS = 12_000L
    }
}
