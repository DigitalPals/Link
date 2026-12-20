package nl.digitalpals.link.store

import android.util.Log
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HttpClients
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.domain.LanPairing.Mode
import nl.digitalpals.link.domain.ServerAddress

/** Retry only an explicit one-second refusal. An interrupted request may already have succeeded. */
internal suspend fun <T> retryPairingIfBusy(stillOpen: () -> Boolean = { true }, send: suspend () -> T): T {
    try {
        return send()
    } catch (e: ApiException) {
        if (e.httpStatus != 429 || e.code != "rate_limited" || e.retryAfterS != 1) throw e
        delay(1_000)
        if (!stillOpen()) throw e
        return send()
    }
}

/** What “Connect at home” needs from the network; a fake in tests. */
interface LanSetupBackend {
    /** The server key at [apiBase] (TLS key and a pinned health check), or null when nothing answers. */
    suspend fun probe(apiBase: String): String?

    suspend fun mode(apiBase: String, pin: String): PairingLookup

    suspend fun pair(apiBase: String, pin: String, mode: Mode, code: String): PairResult
}

class AccountLanBackend(private val account: Account) : LanSetupBackend {
    override suspend fun probe(apiBase: String): String? {
        val pin = (account.probe(apiBase, handshakeOnly = true) as? Probe.Ok)?.pin ?: return null
        // An announcement can copy the public certificate. Only a completed pinned
        // handshake proves this server owns its key. It is still untrusted.
        val client = HttpClients.pinned(pin).newBuilder().callTimeout(LanPairing.SEARCH_MS, TimeUnit.MILLISECONDS).build()
        LinkApi(apiBase, client) { null }.health()
        return pin
    }

    override suspend fun mode(apiBase: String, pin: String) = account.pairingMode(apiBase, pin)
    override suspend fun pair(apiBase: String, pin: String, mode: Mode, code: String) = account.pair(apiBase, pin, mode, code)
}

/** A Link server that answered on the home LAN: its address and its key. */
data class FoundServer(val apiBase: String, val pin: String) {
    val address: String get() = ServerAddress.display(apiBase)
    val fingerprint: String get() = LanPairing.fingerprint(pin)
}

enum class LanStep { SEARCHING, FOUND, NOT_FOUND, PIN, LOCKED, OLD_SERVER }

/** Which PIN the PIN screen asks for. */
enum class PinStage { CREATE, CONFIRM, ENTER }

/**
 * What “Connect at home” shows. Never the PIN itself: only how many digits are in ([entered]).
 * [server] is the one offered (or being joined); [busy] while a request is out.
 */
data class LanSetupState(
    val step: LanStep = LanStep.SEARCHING,
    val server: FoundServer? = null,
    val stage: PinStage = PinStage.CREATE,
    val entered: Int = 0,
    val busy: Boolean = false,
    val error: String? = null,
)

/**
 * Connect at home finds Link via DNS-SD or a typed private address. After the person
 * compares the key, the app asks the server whether this phone
 * creates the PIN or enters it. The PIN's digits live here only, in memory: never in the
 * state, saved state or a log, and wiped after each try and when the flow ends. Runs on the
 * main thread (the view model's scope).
 */
class LanSetupController(
    private val scope: CoroutineScope,
    private val finder: ServerFinder,
    private val backend: LanSetupBackend,
    private val searchMs: Long = LanPairing.SEARCH_MS,
    private val onJoined: () -> Unit = {},
) {
    private val _state = MutableStateFlow(LanSetupState())
    val state: StateFlow<LanSetupState> = _state

    /** Other servers found with keys this phone doesn't know, offered after [LanSetupState.server]. */
    private val queue = ArrayDeque<FoundServer>()
    private val digits = StringBuilder(LanPairing.PIN_LENGTH)
    private var created: CharArray? = null
    private var job: Job? = null

    /** Bumped when the flow starts again or ends: a late answer belongs to an earlier one. */
    private var epoch = 0

    fun start() = search(null)

    fun manual(input: String) {
        if (_state.value.step != LanStep.NOT_FOUND) return
        val base = LanPairing.candidate(input.trim(), LanPairing.PORT)
        if (base == null) {
            _state.update { it.copy(error = LanPairing.INVALID_ADDRESS) }
            return
        }
        search(base)
    }

    /** Probe at most eight distinct addresses. A manual lookup contacts exactly one. */
    private fun search(manualBase: String?) {
        end()
        val mine = epoch
        job = scope.launch {
            val tried = HashSet<String>()
            val found = LinkedHashMap<String, FoundServer>()
            withTimeoutOrNull(searchMs) {
                fun tryAddress(apiBase: String) {
                    if (tried.size >= 8 || !tried.add(apiBase)) return
                    launch probe@{
                        val pin = runCatching { backend.probe(apiBase) }.getOrNull() ?: return@probe
                        found.putIfAbsent(pin, FoundServer(apiBase, pin))
                    }
                }
                if (manualBase != null) {
                    tryAddress(manualBase)
                } else {
                    runCatching { finder.find().collect { tryAddress(it) } }
                }
            }
            if (mine != epoch) return@launch
            queue.addAll(found.values)
            val first = queue.removeFirstOrNull()
            Log.i(TAG, "found ${found.size} server(s)")
            _state.value = when {
                first != null -> LanSetupState(step = LanStep.FOUND, server = first)
                manualBase != null -> LanSetupState(step = LanStep.NOT_FOUND, error = LanPairing.UNREACHABLE)
                else -> LanSetupState(step = LanStep.NOT_FOUND)
            }
        }
    }

    /** Only after the person compared the key, ask the server how to join. */
    fun connect() {
        val s = _state.value
        val server = s.server ?: return
        if (s.busy || (s.step != LanStep.FOUND && s.step != LanStep.LOCKED)) return
        val mine = epoch
        _state.update { it.copy(busy = true, error = null) }
        job = scope.launch {
            val r = backend.mode(server.apiBase, server.pin)
            if (mine != epoch) return@launch
            when (r) {
                is PairingLookup.Found -> showMode(r.mode, error = null)
                PairingLookup.OldServer -> _state.value = LanSetupState(step = LanStep.OLD_SERVER, server = server)
                PairingLookup.NotHome -> _state.update { it.copy(busy = false, error = LanPairing.HOME_ONLY) }
                PairingLookup.Unreachable -> _state.update { it.copy(busy = false, error = LanPairing.UNREACHABLE) }
                PairingLookup.PinMismatch -> {
                    // Another key answered than the one accepted: never send anything there.
                    _state.value = LanSetupState(step = LanStep.NOT_FOUND, error = LanPairing.PIN_MISMATCH)
                }
                is PairingLookup.Refused -> _state.update { it.copy(busy = false, error = LanPairing.refused(r.code)) }
            }
        }
    }

    /** LOCKED's Check again: a phone that uses Link may have set a PIN meanwhile. */
    fun checkAgain() = connect()

    /** “Key is different”: nothing was sent; the next server found, if any. */
    fun keyDifferent() {
        val s = _state.value
        if (s.step != LanStep.FOUND || s.busy) return
        val next = queue.removeFirstOrNull()
        _state.value = if (next != null) {
            LanSetupState(step = LanStep.FOUND, server = next, error = LanPairing.NOT_YOURS)
        } else {
            LanSetupState(step = LanStep.NOT_FOUND, error = LanPairing.NOT_YOURS)
        }
    }

    private fun showMode(m: Mode, error: String?) {
        wipe()
        val server = _state.value.server
        _state.value = when (m) {
            Mode.SETUP -> LanSetupState(step = LanStep.PIN, server = server, stage = PinStage.CREATE, error = error)
            Mode.JOIN -> LanSetupState(step = LanStep.PIN, server = server, stage = PinStage.ENTER, error = error)
            Mode.LOCKED -> LanSetupState(step = LanStep.LOCKED, server = server, error = error)
        }
    }

    /** A key of the PIN pad: one digit (0–9). The sixth sends it, or asks for it again. */
    fun digit(c: Char) {
        val s = _state.value
        if (s.step != LanStep.PIN || s.busy || c !in '0'..'9' || digits.length >= LanPairing.PIN_LENGTH) return
        digits.append(c)
        _state.update { it.copy(entered = digits.length, error = null) }
        if (digits.length == LanPairing.PIN_LENGTH) complete(s.stage)
    }

    fun delete() {
        val s = _state.value
        if (s.step != LanStep.PIN || s.busy || digits.isEmpty()) return
        digits.setCharAt(digits.lastIndex, '0')
        digits.setLength(digits.length - 1)
        _state.update { it.copy(entered = digits.length) }
    }

    private fun complete(stage: PinStage) {
        when (stage) {
            PinStage.CREATE -> {
                created = CharArray(digits.length) { digits[it] }
                clearDigits()
                _state.update { it.copy(stage = PinStage.CONFIRM, entered = 0) }
            }
            PinStage.CONFIRM -> {
                val first = created
                if (first != null && first.size == digits.length && first.indices.all { first[it] == digits[it] }) {
                    send(Mode.SETUP)
                } else {
                    wipe()
                    _state.update { it.copy(stage = PinStage.CREATE, entered = 0, error = LanPairing.NO_MATCH) }
                }
            }
            PinStage.ENTER -> send(Mode.JOIN)
        }
    }

    private fun send(asked: Mode) {
        val server = _state.value.server ?: return
        val code = digits.toString()
        wipe()
        val mine = epoch
        _state.update { it.copy(busy = true, error = null) }
        job = scope.launch {
            val r = backend.pair(server.apiBase, server.pin, asked, code)
            if (mine != epoch) return@launch
            when (r) {
                PairResult.Done -> {
                    // Enrolled: the app moves on to the permissions; this flow is over.
                    end()
                    onJoined()
                }
                PairResult.Forbidden -> forbidden(server, asked, mine)
                is PairResult.Problem -> again(asked, r.message)
            }
        }
    }

    /** `403 forbidden`: a wrong PIN, or Link changed meanwhile (another phone set it up). */
    private suspend fun forbidden(server: FoundServer, asked: Mode, mine: Int) {
        val now = (backend.mode(server.apiBase, server.pin) as? PairingLookup.Found)?.mode
        if (mine != epoch) return
        when {
            now == Mode.JOIN && asked == Mode.SETUP -> showMode(Mode.JOIN, LanPairing.SET_UP_MEANWHILE)
            now == Mode.LOCKED -> showMode(Mode.LOCKED, null)
            now == Mode.SETUP && asked == Mode.JOIN -> showMode(Mode.SETUP, LanPairing.NO_PIN_NOW)
            asked == Mode.JOIN -> again(asked, LanPairing.WRONG_PIN)
            else -> again(asked, LanPairing.refused("forbidden"))
        }
    }

    /** The PIN screen again, empty, with [message]: creating starts over. */
    private fun again(asked: Mode, message: String) {
        wipe()
        _state.update {
            it.copy(
                busy = false,
                entered = 0,
                stage = if (asked == Mode.SETUP) PinStage.CREATE else PinStage.ENTER,
                error = message,
            )
        }
    }

    /**
     * Back inside the flow: from Enter it again to Create, from the PIN to the server found.
     * False when the flow should close (the caller then calls [end]).
     */
    fun back(): Boolean {
        val s = _state.value
        if (s.busy && s.step == LanStep.PIN) return true
        return when {
            s.step == LanStep.PIN && s.stage == PinStage.CONFIRM -> {
                wipe()
                _state.update { it.copy(stage = PinStage.CREATE, entered = 0, error = null) }
                true
            }
            s.step == LanStep.PIN || s.step == LanStep.LOCKED -> {
                wipe()
                _state.value = LanSetupState(step = LanStep.FOUND, server = s.server)
                true
            }
            else -> false
        }
    }

    /** Leaving the app clears even a completed first entry waiting for confirmation. */
    fun forgetEntry() {
        val s = _state.value
        if (s.step != LanStep.PIN || s.busy) return
        wipe()
        _state.value = s.copy(
            stage = if (s.stage == PinStage.CONFIRM) PinStage.CREATE else s.stage,
            entered = 0,
            error = null,
        )
    }

    /** The flow ends (back to Welcome, an enrollment code, or joined): everything is dropped. */
    fun end() {
        epoch++
        job?.cancel()
        job = null
        queue.clear()
        wipe()
        _state.value = LanSetupState()
    }

    private fun clearDigits() {
        for (i in digits.indices) digits.setCharAt(i, '0')
        digits.setLength(0)
    }

    private fun wipe() {
        clearDigits()
        created?.fill('0')
        created = null
    }

    private companion object {
        const val TAG = "LinkLanSetup"
    }
}
