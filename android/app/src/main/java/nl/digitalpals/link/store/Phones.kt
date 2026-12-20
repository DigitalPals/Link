package nl.digitalpals.link.store

import android.util.Log
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.AppEnrollmentCodeRequest
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.DevicesResponse
import nl.digitalpals.link.api.EnrollmentCodeResponse
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.PairingPinRequest
import nl.digitalpals.link.api.PairingStatus
import nl.digitalpals.link.api.PhoneView
import nl.digitalpals.link.api.UpdateDeviceRequest
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.domain.PhonesRules
import nl.digitalpals.link.domain.PhonesRules.Act
import nl.digitalpals.link.domain.Timestamps

/** The phones' endpoints (contract 4.13), behind an interface for tests. */
interface PhonesBackend {
    suspend fun list(): Dated<DevicesResponse>
    suspend fun update(deviceId: String, request: UpdateDeviceRequest): PhoneView
    suspend fun revoke(deviceId: String)
    suspend fun code(request: AppEnrollmentCodeRequest): Dated<EnrollmentCodeResponse>

    /** GET /v1/pairing: whether new phones join with a PIN. An older Link answers `404`. */
    suspend fun pairing(): PairingStatus = throw ApiException(404, "not_found")

    /** PUT /v1/pairing: set or change the PIN (home LAN only). */
    suspend fun setPin(request: PairingPinRequest): Unit = throw ApiException(404, "not_found")
}

class ApiPhonesBackend(private val api: LinkApi) : PhonesBackend {
    override suspend fun list() = api.devices()
    override suspend fun update(deviceId: String, request: UpdateDeviceRequest) = api.updateDevice(deviceId, request)
    override suspend fun revoke(deviceId: String) = api.revokeDevice(deviceId)
    override suspend fun code(request: AppEnrollmentCodeRequest) = api.createEnrollmentCode(request)
    override suspend fun pairing() = api.pairingStatus()
    override suspend fun setPin(request: PairingPinRequest) = api.setPairingPin(request)
}

/** A question the Phones screen asks in a dialog. */
sealed interface PhoneAsk {
    data class Rename(val phone: PhoneView) : PhoneAsk

    data class Remove(val phone: PhoneView) : PhoneAsk

    /** Add a phone: its name first. */
    data object Add : PhoneAsk
}

/**
 * A code to add a phone, on screen once. [expiresAtMs] is on this phone's clock (Link's
 * `expires_at` moved by the answer's `Date`). Memory only: never saved, logged or put in
 * saved state, and gone when Phones locks.
 */
class ShownCode(val response: EnrollmentCodeResponse, val expiresAtMs: Long, val host: String?) {
    override fun toString() = "ShownCode(expiresAtMs=$expiresAtMs)"
}

/** Which PIN the PIN page asks for: the one in use (when one is set), the new one, then the new one again. */
enum class PinEditStage { CURRENT, NEW, AGAIN }

/**
 * Link › Phones › PIN being set or changed: how many digits are in ([entered]), never the
 * digits. [change]: a PIN is set, so the current one is asked first.
 */
data class PinEdit(
    val change: Boolean,
    val stage: PinEditStage,
    val entered: Int = 0,
    val busy: Boolean = false,
    val error: String? = null,
)

/** What Settings › Phones shows. */
data class PhonesState(
    /** The check passed (fingerprint, face or screen lock); false again in the background. */
    val unlocked: Boolean = false,
    /** Link's last list; only while [unlocked]. */
    val phones: List<PhoneView>? = null,
    /** This phone's clock at that answer, and Link's clock minus this phone's. */
    val answeredAtMs: Long? = null,
    val offsetMs: Long = 0,
    /** 404: an older Link without GET /v1/devices. Settings hides Phones. */
    val notFound: Boolean = false,
    /** The last read had no answer: the last list stays. */
    val unreachable: Boolean = false,
    /** 403 `device_disabled`: this phone is paused. */
    val paused: Boolean = false,
    /** A change on its way: for this phone, or [ADDING]. */
    val busy: String? = null,
    /** Why the last change or read didn't work, until the next one. */
    val problem: PhonesRules.Problem? = null,
    val ask: PhoneAsk? = null,
    val code: ShownCode? = null,
    /** Whether new phones join with a PIN (GET /v1/pairing); null: an older Link, or not read yet. */
    val pin: LanPairing.PinStatus? = null,
    /** The PIN page, while it shows. */
    val pinEdit: PinEdit? = null,
    /** “PIN saved”, after a change, until the next one. */
    val pinSaved: Boolean = false,
) {
    /** Add a phone's code shows only while no PIN is set: with one, phones join at home with it. */
    val showAdd: Boolean get() = pin != LanPairing.PinStatus.SET

    /** The PIN can be set or changed: Link answered at home. */
    val canEditPin: Boolean get() = canAct && (pin == LanPairing.PinStatus.SET || pin == LanPairing.PinStatus.NOT_SET)

    /** Link's clock now. */
    fun serverNow(nowMs: Long): Instant = Instant.ofEpochMilli(nowMs + offsetMs)

    val canAct: Boolean get() = unlocked && phones != null && busy == null && !paused

    companion object {
        /** [busy] while a code is being made. */
        const val ADDING = "add"
    }
}

/**
 * Settings › Phones (docs/server-settings.md, section B): the list, rename, disable or
 * enable, remove, and a code to add a phone. Nothing is read or changed until [unlock]
 * (the app's check passed); [lock] ends access when the app goes to the background or the
 * phone locks, and drops the list and any code. This phone can't be disabled or removed
 * here (the server's `409 device_self` too). One change at a time; a late answer after
 * [lock] or sign-out is dropped. Runs on the main thread (the app's scope).
 */
class PhonesController(
    private val scope: CoroutineScope,
    private val backend: () -> PhonesBackend?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(PhonesState())
    val state: StateFlow<PhonesState> = _state

    /** The PIN page's digits: memory only, never in [state], wiped after each try and at [lock]. */
    private val digits = StringBuilder(LanPairing.PIN_LENGTH)
    private var currentPin: CharArray? = null
    private var newPin: CharArray? = null

    /** Bumped at [lock] and sign-out: a late answer belongs to a session that ended. */
    private var epoch = 0
    private var reading = false

    /** A read was asked for while one was on its way: its answer may be older than a change. */
    private var readAgain = false

    /** The check passed: read the list. */
    fun unlock() {
        if (_state.value.unlocked) return
        _state.update { it.copy(unlocked = true, problem = null) }
        refresh()
    }

    /** Access ends (background, the phone locked, Phones closed): the list and the code go. */
    fun lock() {
        val s = _state.value
        if (!s.unlocked && s.code == null && s.phones == null && s.pinEdit == null) return
        epoch++
        reading = false
        readAgain = false
        wipePin()
        _state.value = PhonesState(notFound = s.notFound)
    }

    /** Sign-out: everything goes. */
    fun clear() {
        epoch++
        reading = false
        readAgain = false
        wipePin()
        _state.value = PhonesState()
    }

    /**
     * Settings opened: whether Link has the phones at all, so an older Link's Settings hides
     * the row. The list itself is dropped unread: it shows only after the check.
     */
    fun probe() {
        if (_state.value.unlocked) return
        val mine = epoch
        scope.launch {
            val b = backend() ?: return@launch
            try {
                b.list()
                if (mine == epoch) _state.update { it.copy(notFound = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (mine != epoch) return@launch
                when {
                    e.httpStatus == 401 -> onUnauthorized()
                    e.httpStatus == 404 -> _state.update { it.copy(notFound = true) }
                }
            } catch (e: Exception) {
                // Out of reach: the row stays as it was.
            }
        }
    }

    /**
     * Read the list again (a notice, a pull, after a change), while unlocked. With a read
     * already on its way, one more follows it: that answer may predate a change just made.
     */
    fun refresh() {
        if (!_state.value.unlocked) return
        if (reading) {
            readAgain = true
            return
        }
        reading = true
        val mine = epoch
        scope.launch {
            try {
                do {
                    readAgain = false
                    load(mine)
                } while (readAgain && mine == epoch)
            } finally {
                if (mine == epoch) reading = false
            }
        }
    }

    /** A `server.changed` phone notice: the list may have changed on another phone. */
    fun onServerChanged() = refresh()

    fun askRename(phone: PhoneView) = ask(PhoneAsk.Rename(phone))

    fun askRemove(phone: PhoneView) {
        if (phone.thisDevice) {
            _state.update { it.copy(problem = PhonesRules.problem(Act.REMOVE, ApiException(409, "device_self"))) }
            return
        }
        ask(PhoneAsk.Remove(phone))
    }

    fun askAdd() {
        if (_state.value.showAdd) ask(PhoneAsk.Add)
    }

    private fun ask(a: PhoneAsk) {
        if (!_state.value.canAct) return
        _state.update { it.copy(ask = a, problem = null) }
    }

    fun dismissAsk() {
        _state.update { it.copy(ask = null) }
    }

    fun dismissProblem() {
        _state.update { it.copy(problem = null) }
    }

    /** The code's page closes: the code is gone for good. */
    fun closeCode() {
        _state.update { it.copy(code = null) }
    }

    /** Rename [phone] to [input] (trimmed); a bad name stays in the dialog. Returns false when it can't be sent. */
    fun rename(phone: PhoneView, input: String): Boolean {
        val name = PhonesRules.cleanName(input) ?: return false
        _state.update { it.copy(ask = null) }
        if (name == phone.name) return true
        change(phone.deviceId, Act.RENAME) { b -> replaced(b.update(phone.deviceId, UpdateDeviceRequest(name = name))) }
        return true
    }

    /** The switch: enable or disable [phone]. Never this phone (`device_self`). */
    fun setEnabled(phone: PhoneView, enabled: Boolean) {
        if (phone.enabled == enabled) return
        val act = if (enabled) Act.ENABLE else Act.DISABLE
        if (phone.thisDevice && !enabled) {
            _state.update { it.copy(problem = PhonesRules.problem(act, ApiException(409, "device_self"))) }
            return
        }
        change(phone.deviceId, act) { b -> replaced(b.update(phone.deviceId, UpdateDeviceRequest(enabled = enabled))) }
    }

    /** Remove [phone] (after the dialog). Never this phone. */
    fun remove(phone: PhoneView) {
        _state.update { it.copy(ask = null) }
        if (phone.thisDevice) {
            _state.update { it.copy(problem = PhonesRules.problem(Act.REMOVE, ApiException(409, "device_self"))) }
            return
        }
        change(phone.deviceId, Act.REMOVE) { b ->
            b.revoke(phone.deviceId)
            return@change { s -> s.copy(phones = s.phones?.filterNot { it.deviceId == phone.deviceId }) }
        }
    }

    /** Add a phone named [input]: Link makes a code (home Wi-Fi only). Returns false for a bad name. */
    fun makeCode(input: String): Boolean {
        if (!_state.value.showAdd) return false
        val name = PhonesRules.cleanName(input) ?: return false
        _state.update { it.copy(ask = null) }
        change(PhonesState.ADDING, Act.ADD) { b ->
            val r = b.code(AppEnrollmentCodeRequest(name))
            val now = clock()
            val expires = Timestamps.parse(r.value.expiresAt)?.toEpochMilli()
            val local = when {
                expires == null -> now + PhonesRules.CODE_MINUTES * 60_000L
                r.date != null -> now + (expires - r.date.toEpochMilli())
                else -> expires
            }
            val shown = ShownCode(r.value, local, PhonesRules.serverHost(r.value.enrollUri))
            return@change { s -> if (s.showAdd) s.copy(code = shown) else s }
        }
        return true
    }

    /**
     * One change: [busy] while it runs, the list read again after it, the problem shown when
     * it fails. [run] answers with what changes on screen, applied only while the session
     * that asked lasts (a code that arrives after [lock] is never shown).
     */
    private fun change(busy: String, act: Act, run: suspend (PhonesBackend) -> (PhonesState) -> PhonesState) {
        if (!_state.value.canAct) return
        val b = backend() ?: return
        val mine = epoch
        _state.update { it.copy(busy = busy, problem = null) }
        scope.launch {
            try {
                val result = run(b)
                if (mine != epoch) return@launch
                Log.i(TAG, "phones: ${act.name.lowercase()} done")
                _state.update { result(it).copy(busy = null, unreachable = false) }
                if (act != Act.ADD) refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (mine != epoch) return@launch
                Log.w(TAG, "phones: ${act.name.lowercase()} refused: ${e.httpStatus} ${e.code}")
                _state.update { it.copy(busy = null) }
                when {
                    e.httpStatus == 401 -> onUnauthorized()
                    e.code == "device_disabled" -> _state.update { it.copy(paused = true, problem = PhonesRules.problem(act, e)) }
                    else -> {
                        _state.update { it.copy(problem = PhonesRules.problem(act, e)) }
                        // Gone, or changed meanwhile: show Link's list as it is now.
                        if (e.httpStatus == 404 || e.httpStatus == 409) refresh()
                    }
                }
            } catch (e: Exception) {
                if (mine != epoch) return@launch
                _state.update { it.copy(busy = null, problem = PhonesRules.problem(act, null)) }
            }
        }
    }

    /** The list with Link's answer for [p] in its place. */
    private fun replaced(p: PhoneView): (PhonesState) -> PhonesState =
        { s -> s.copy(phones = s.phones?.map { if (it.deviceId == p.deviceId) p else it }) }

    private suspend fun load(mine: Int) {
        val b = backend() ?: return
        try {
            val r = b.list()
            // A change or notice came meanwhile: this answer may predate it, and the read after it follows.
            if (mine != epoch || readAgain) return
            val now = clock()
            _state.update {
                it.copy(
                    phones = r.value.devices,
                    answeredAtMs = now,
                    offsetMs = r.date?.let { d -> d.toEpochMilli() - now } ?: 0,
                    notFound = false,
                    unreachable = false,
                    paused = false,
                )
            }
            loadPin(b, mine)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (mine != epoch) return
            if (e.httpStatus != 401 && readAgain) return
            when {
                e.httpStatus == 401 -> onUnauthorized()
                e.code == "device_disabled" -> _state.update { it.copy(paused = true) }
                e.httpStatus == 404 -> _state.update { it.copy(notFound = true, phones = null) }
                else -> _state.update { it.copy(unreachable = true) }
            }
        } catch (e: Exception) {
            if (mine == epoch && !readAgain) _state.update { it.copy(unreachable = true) }
        }
    }

    // ---- the PIN new phones join with (Link › Phones › PIN) ---------------------------------------

    /** GET /v1/pairing after the list: whether a PIN is set. `404`: an older Link, no PIN row. */
    private suspend fun loadPin(b: PhonesBackend, mine: Int) {
        val status = try {
            LanPairing.status(LanPairing.Mode.of(b.pairing().mode))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            when {
                e.httpStatus == 404 -> null
                e.code == "home_lan_only" -> LanPairing.PinStatus.AWAY
                else -> LanPairing.PinStatus.UNKNOWN
            }
        } catch (e: Exception) {
            LanPairing.PinStatus.UNKNOWN
        }
        if (mine != epoch || readAgain) return
        _state.update { s ->
            if (status == LanPairing.PinStatus.SET) {
                // A PIN set on another phone invalidates all outstanding app codes.
                return@update s.copy(pin = status, code = null, ask = s.ask.takeUnless { it == PhoneAsk.Add })
            }
            // Away or out of reach, the last status read at home stays.
            val keep = s.pin == LanPairing.PinStatus.SET || s.pin == LanPairing.PinStatus.NOT_SET
            s.copy(pin = if (keep && status != null && status != LanPairing.PinStatus.SET && status != LanPairing.PinStatus.NOT_SET) s.pin else status)
        }
    }

    /** Set (no PIN yet) or Change (the current PIN first). */
    fun startPinEdit() {
        val s = _state.value
        if (!s.canEditPin || s.pinEdit != null) return
        wipePin()
        val change = s.pin == LanPairing.PinStatus.SET
        _state.update { it.copy(pinEdit = PinEdit(change, if (change) PinEditStage.CURRENT else PinEditStage.NEW), pinSaved = false, problem = null) }
    }

    /** The PIN page closes (Back, Close): nothing was changed unless it said so. */
    fun closePinEdit() {
        wipePin()
        _state.update { it.copy(pinEdit = null) }
    }

    /** Back on the PIN page: Enter it again goes back to New PIN; otherwise it closes. */
    fun pinBack() {
        val e = _state.value.pinEdit ?: return
        if (e.busy) return
        if (e.stage == PinEditStage.AGAIN) {
            clearDigits()
            newPin?.fill('0')
            newPin = null
            _state.update { it.copy(pinEdit = e.copy(stage = PinEditStage.NEW, entered = 0, error = null)) }
        } else {
            closePinEdit()
        }
    }

    fun pinDigit(c: Char) {
        val e = _state.value.pinEdit ?: return
        if (e.busy || c !in '0'..'9' || digits.length >= LanPairing.PIN_LENGTH) return
        digits.append(c)
        _state.update { it.copy(pinEdit = e.copy(entered = digits.length, error = null)) }
        if (digits.length < LanPairing.PIN_LENGTH) return
        val entered = CharArray(digits.length) { digits[it] }
        clearDigits()
        when (e.stage) {
            PinEditStage.CURRENT -> {
                currentPin = entered
                _state.update { it.copy(pinEdit = e.copy(stage = PinEditStage.NEW, entered = 0, error = null)) }
            }
            PinEditStage.NEW -> {
                newPin = entered
                _state.update { it.copy(pinEdit = e.copy(stage = PinEditStage.AGAIN, entered = 0, error = null)) }
            }
            PinEditStage.AGAIN -> {
                val first = newPin
                if (first == null || !first.contentEquals(entered)) {
                    entered.fill('0')
                    first?.fill('0')
                    newPin = null
                    _state.update { it.copy(pinEdit = e.copy(stage = PinEditStage.NEW, entered = 0, error = LanPairing.NO_MATCH_NEW)) }
                } else {
                    entered.fill('0')
                    sendPin(e)
                }
            }
        }
    }

    fun pinDelete() {
        val e = _state.value.pinEdit ?: return
        if (e.busy || digits.isEmpty()) return
        digits.setCharAt(digits.lastIndex, '0')
        digits.setLength(digits.length - 1)
        _state.update { it.copy(pinEdit = e.copy(entered = digits.length)) }
    }

    private fun sendPin(e: PinEdit) {
        val b = backend()
        val pin = newPin?.let(::String)
        val current = currentPin?.let(::String)
        wipePin()
        if (b == null || pin == null || (e.change && current == null)) {
            // Nothing to send to (signed out meanwhile): start over.
            _state.update { it.copy(pinEdit = e.copy(stage = if (e.change) PinEditStage.CURRENT else PinEditStage.NEW, entered = 0)) }
            return
        }
        val mine = epoch
        _state.update { it.copy(pinEdit = e.copy(entered = 0, busy = true, error = null)) }
        scope.launch {
            try {
                retryPairingIfBusy(stillOpen = { mine == epoch }) {
                    b.setPin(PairingPinRequest(pin, if (e.change) current else null))
                }
                if (mine != epoch) return@launch
                Log.i(TAG, "phones: pin ${if (e.change) "changed" else "set"}")
                // A status reply already in flight can predate the successful save.
                if (reading) readAgain = true
                _state.update { it.copy(pinEdit = null, pin = LanPairing.PinStatus.SET, pinSaved = true) }
            } catch (x: CancellationException) {
                throw x
            } catch (x: ApiException) {
                if (mine != epoch) return@launch
                Log.w(TAG, "phones: pin refused: ${x.httpStatus} ${x.code}")
                when {
                    x.httpStatus == 401 -> onUnauthorized()
                    x.code == "device_disabled" -> _state.update {
                        it.copy(pinEdit = null, paused = true, problem = PhonesRules.problem(Act.LOAD, x))
                    }
                    // A wrong current PIN: ask for it again. Someone set one meanwhile: change it instead.
                    x.httpStatus == 403 && x.code != "home_lan_only" -> {
                        val changed = !e.change
                        if (reading) readAgain = true
                        _state.update {
                            it.copy(
                                pin = LanPairing.PinStatus.SET,
                                pinEdit = PinEdit(
                                    change = true,
                                    stage = PinEditStage.CURRENT,
                                    error = if (changed) LanPairing.SET_MEANWHILE else LanPairing.WRONG_CURRENT,
                                ),
                            )
                        }
                    }
                    else -> _state.update {
                        it.copy(pinEdit = e.copy(stage = if (e.change) PinEditStage.CURRENT else PinEditStage.NEW, entered = 0, busy = false, error = LanPairing.problem(x)))
                    }
                }
            } catch (x: Exception) {
                if (mine != epoch) return@launch
                _state.update {
                    it.copy(pinEdit = e.copy(stage = if (e.change) PinEditStage.CURRENT else PinEditStage.NEW, entered = 0, busy = false, error = LanPairing.problem(null)))
                }
            }
        }
    }

    private fun clearDigits() {
        for (i in digits.indices) digits.setCharAt(i, '0')
        digits.setLength(0)
    }

    private fun wipePin() {
        clearDigits()
        currentPin?.fill('0')
        currentPin = null
        newPin?.fill('0')
        newPin = null
    }

    fun dismissPinSaved() {
        _state.update { it.copy(pinSaved = false) }
    }

    private companion object {
        const val TAG = "LinkPhones"
    }
}
