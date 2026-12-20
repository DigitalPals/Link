package nl.digitalpals.link.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.GatewayLogs
import nl.digitalpals.link.api.GatewayTiming
import nl.digitalpals.link.api.LinkApi

/** GET /v1/gateway/logs and GET /v1/gateway/timing (contract 4.10), behind an interface for tests. */
interface GatewayDiagnosticsBackend {
    suspend fun logs(): GatewayLogs
    suspend fun timing(): GatewayTiming
}

class ApiGatewayDiagnosticsBackend(private val api: LinkApi) : GatewayDiagnosticsBackend {
    override suspend fun logs() = api.gatewayLogs()
    override suspend fun timing() = api.gatewayTiming()
}

/** The Gateway logs and Call timing pages, and the Gateway page's Call timing row. */
data class GatewayDiagnosticsState(
    val logs: GatewayLogs? = null,
    /** 404 `gateway_logs_none` (or an older Link): no upload to show. */
    val noLogs: Boolean = false,
    val logsLoaded: Boolean = false,
    val timing: GatewayTiming? = null,
    /** 404: an older Link without call timing. The row hides. */
    val timingNotFound: Boolean = false,
    /** The last read had no answer. */
    val unreachable: Boolean = false,
) {
    override fun toString(): String = "GatewayDiagnosticsState(logs=${logs?.lines?.size}, timing=${timing?.calls?.size})"
}

/**
 * Reads the Pixel's logs when the Gateway logs page opens ([openLogs]) and the call timing when
 * the Gateway page or the Call timing page opens ([openTiming]); never in the background. Each
 * read drops an answer older than one already used. Runs on the main thread (the app's scope).
 */
class GatewayDiagnosticsController(
    private val scope: CoroutineScope,
    private val backend: () -> GatewayDiagnosticsBackend?,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(GatewayDiagnosticsState())
    val state: StateFlow<GatewayDiagnosticsState> = _state

    private var epoch = 0
    private var seq = 0L
    private var appliedLogs = 0L
    private var appliedTiming = 0L

    fun openLogs() {
        val b = backend() ?: return
        val mine = epoch
        val ticket = ++seq
        scope.launch {
            try {
                val r = b.logs()
                if (mine != epoch || ticket <= appliedLogs) return@launch
                appliedLogs = ticket
                _state.update { it.copy(logs = r, noLogs = false, logsLoaded = true, unreachable = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine != epoch || ticket <= appliedLogs) return@launch
                val api = e as? ApiException
                when {
                    api?.httpStatus == 401 -> onUnauthorized()
                    api?.httpStatus == 404 -> {
                        appliedLogs = ticket
                        _state.update { it.copy(logs = null, noLogs = true, logsLoaded = true) }
                    }
                    else -> _state.update { it.copy(unreachable = true, logsLoaded = true) }
                }
            }
        }
    }

    fun openTiming() {
        val b = backend() ?: return
        val mine = epoch
        val ticket = ++seq
        scope.launch {
            try {
                val r = b.timing()
                if (mine != epoch || ticket <= appliedTiming) return@launch
                appliedTiming = ticket
                _state.update { it.copy(timing = r, timingNotFound = false, unreachable = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine != epoch || ticket <= appliedTiming) return@launch
                val api = e as? ApiException
                when {
                    api?.httpStatus == 401 -> onUnauthorized()
                    api?.httpStatus == 404 -> _state.update { it.copy(timing = null, timingNotFound = true) }
                    else -> _state.update { it.copy(unreachable = true) }
                }
            }
        }
    }

    /** Sign-out: everything goes; late answers are dropped. */
    fun clear() {
        epoch++
        _state.value = GatewayDiagnosticsState()
    }
}
