package nl.digitalpals.link.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import nl.digitalpals.link.domain.ServerAddress

/** Settings › Server address: the dialog's state; null while it is closed. */
data class AddressChangeState(
    val step: Step = Step.EDIT,
    val input: String = "",
    val error: String? = null,
    /** The checked address as `https://host:port/`, from [Step.CONFIRM] on. */
    val candidate: String? = null,
    val display: String? = null,
    val kind: ServerAddress.Kind? = null,
    /** The enrolled pin's first 12 characters in groups of four, which the new address presented. */
    val pinPrefix: String? = null,
    /** The address used before the last switch, offered to switch back. */
    val previous: String? = null,
) {
    enum class Step { EDIT, CHECKING, CONFIRM, SAVING }

    val busy: Boolean get() = step == Step.CHECKING || step == Step.SAVING
}

/**
 * Settings › Server address: type another address of the enrolled server, Link checks
 * its key ([Account.checkAddress]), the person confirms, and Link switches
 * ([Account.switchAddress]). Cancel, or any failure, leaves the address as it was.
 * Lives in the app graph, so folding the phone doesn't lose it half-way.
 */
class AddressChanger(
    private val scope: CoroutineScope,
    private val account: Account,
) {
    private val _state = MutableStateFlow<AddressChangeState?>(null)
    val state: StateFlow<AddressChangeState?> = _state

    private var job: Job? = null

    /** Bumped by every new step, cancel and close: a late answer of an earlier step is dropped. */
    private var generation = 0L

    fun open() {
        val c = account.credentials.value ?: return
        stop()
        _state.value = AddressChangeState(previous = c.previousApiBase?.let(ServerAddress::display))
    }

    fun setInput(value: String) {
        val s = _state.value ?: return
        if (s.step == AddressChangeState.Step.SAVING) return
        stop()
        _state.value = s.copy(step = AddressChangeState.Step.EDIT, input = value, error = null, candidate = null, display = null, kind = null, pinPrefix = null)
    }

    /** “Use … again”: the previous address, checked at once. */
    fun useAgain() {
        val s = _state.value ?: return
        if (s.busy) return
        val c = account.credentials.value ?: return
        val previous = c.previousApiBase ?: return
        setInput(ServerAddress.input(previous, c.apiBase))
        check()
    }

    fun check() {
        val s = _state.value ?: return
        if (s.step != AddressChangeState.Step.EDIT) return
        val gen = ++generation
        _state.value = s.copy(step = AddressChangeState.Step.CHECKING, error = null)
        job = scope.launch {
            val r = account.checkAddress(s.input)
            if (gen != generation) return@launch
            val cur = _state.value ?: return@launch
            _state.value = when (r) {
                is AddressCheck.Ok -> cur.copy(
                    step = AddressChangeState.Step.CONFIRM,
                    candidate = r.apiBase,
                    display = r.display,
                    kind = r.kind,
                    pinPrefix = r.pinPrefix,
                )
                is AddressCheck.Bad -> cur.copy(step = AddressChangeState.Step.EDIT, error = r.message)
            }
        }
    }

    fun confirm() {
        val s = _state.value ?: return
        if (s.step != AddressChangeState.Step.CONFIRM) return
        val target = s.candidate ?: return
        val gen = ++generation
        _state.value = s.copy(step = AddressChangeState.Step.SAVING, error = null)
        job = scope.launch {
            val error = account.switchAddress(target)
            if (gen != generation) return@launch
            val cur = _state.value ?: return@launch
            _state.value = if (error == null) {
                null
            } else {
                cur.copy(step = AddressChangeState.Step.EDIT, error = error, candidate = null, display = null, kind = null, pinPrefix = null)
            }
        }
    }

    /** Cancel: nothing changes. Not while switching, which saves in one go or not at all. */
    fun cancel() {
        val s = _state.value ?: return
        if (s.step == AddressChangeState.Step.SAVING) return
        stop()
        _state.value = null
    }

    /** Sign-out: closes whatever is open. */
    fun close() {
        stop()
        _state.value = null
    }

    private fun stop() {
        generation++
        job?.cancel()
        job = null
    }
}
