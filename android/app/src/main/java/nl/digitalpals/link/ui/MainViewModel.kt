package nl.digitalpals.link.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.net.URI
import kotlinx.coroutines.launch
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.api.Pins
import nl.digitalpals.link.domain.EnrollLink
import nl.digitalpals.link.domain.EnrollParse
import nl.digitalpals.link.domain.EnrollTarget
import nl.digitalpals.link.store.AccountLanBackend
import nl.digitalpals.link.store.LanSetupController
import nl.digitalpals.link.store.LanStep
import nl.digitalpals.link.store.NsdServerFinder
import nl.digitalpals.link.store.Probe
import nl.digitalpals.link.store.SignOutResult

enum class EnrollPage { WELCOME, ENTER_CODE, AT_HOME }

/** The dialogs drawn over the home (board 6). */
sealed interface HomeDialog {
    data class SignOut(val busy: Boolean) : HomeDialog
    data class Offline(val deviceId: String) : HomeDialog
    data object Licences : HomeDialog
}

/** External `link://enroll` deep link waiting for explicit confirmation before contacting the server. */
data class PendingEnrollLink(
    val target: EnrollTarget,
    val host: String,
    val pinPrefix: String,
)

/**
 * Enrollment and sign-out run here, so folding or unfolding the phone (which
 * recreates the activity) doesn't cancel them half-way.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val account = LinkApp.graph(app).account

    var page by mutableStateOf(EnrollPage.WELCOME)
        private set
    var enterCode by mutableStateOf(EnterCodeState())
        private set
    var welcomeBusy by mutableStateOf(false)
        private set
    var welcomeError by mutableStateOf<String?>(null)
        private set
    var pendingEnrollLink by mutableStateOf<PendingEnrollLink?>(null)
        private set
    var dialog by mutableStateOf<HomeDialog?>(null)
        private set
    var checking by mutableStateOf(false)
        private set

    /**
     * Connect at home (section 6): the search, the key, the PIN. Its digits stay in the
     * controller's memory; a fold or rotation keeps them, a process restart drops them.
     */
    val atHome = LanSetupController(
        scope = viewModelScope,
        finder = NsdServerFinder(app),
        backend = AccountLanBackend(account),
        onJoined = { page = EnrollPage.WELCOME },
    )

    private var probed: Probe.Ok? = null
    /** Connect at home has a PIN on its way: the phone may be enrolled by its answer. */
    private val joining: Boolean get() = atHome.state.value.let { it.busy && it.step == LanStep.PIN }
    private val enrolling: Boolean get() = welcomeBusy || enterCode.busy || joining

    // ---- connect at home ---------------------------------------------------------------------

    /** Cold launch only. A paired or explicitly revoked phone stays on its own screen. */
    fun discoverIfNew() {
        if (!account.enrolled && !account.signedOutByServer.value) openAtHome()
    }

    fun openAtHome() {
        if (enrolling) return
        welcomeError = null
        page = EnrollPage.AT_HOME
        atHome.start()
    }

    /** Back inside Connect at home, or out of it to Welcome. */
    fun atHomeBack() {
        if (atHome.back()) return
        atHome.end()
        page = EnrollPage.WELCOME
    }

    /** Both the scanner and manual code entry are available on Welcome. */
    fun atHomeUseCode() {
        atHome.end()
        page = EnrollPage.WELCOME
    }

    override fun onCleared() {
        atHome.end()
    }

    // ---- enroll by hand ---------------------------------------------------------------------

    fun openEnterCode() {
        welcomeError = null
        page = EnrollPage.ENTER_CODE
    }

    fun backToWelcome() {
        if (enterCode.busy) return
        probed = null
        enterCode = enterCode.copy(pinPrefix = null, error = null)
        page = EnrollPage.WELCOME
    }

    fun setAddress(value: String) {
        probed = null
        enterCode = enterCode.copy(address = value, pinPrefix = null, error = null)
    }

    fun setCode(value: String) {
        enterCode = enterCode.copy(code = value.uppercase(), error = null)
    }

    /** Reads the server's key so the person can compare its pin; the code isn't sent yet. */
    fun connect() {
        if (enterCode.busy) return
        if (EnrollLink.normalizeCode(enterCode.code) == null) {
            enterCode = enterCode.copy(error = BAD_CODE)
            return
        }
        enterCode = enterCode.copy(busy = true, error = null)
        val address = enterCode.address
        viewModelScope.launch {
            when (val r = account.probe(address)) {
                is Probe.Ok -> {
                    probed = r
                    enterCode = enterCode.copy(busy = false, pinPrefix = Pins.displayPrefix(r.pin))
                }
                is Probe.Bad -> enterCode = enterCode.copy(busy = false, error = r.message)
            }
        }
    }

    fun pinMatches() {
        if (enrolling) return
        val p = probed ?: return
        val code = EnrollLink.normalizeCode(enterCode.code)
        if (code == null) {
            enterCode = enterCode.copy(error = BAD_CODE)
            return
        }
        enterCode = enterCode.copy(busy = true, error = null)
        viewModelScope.launch {
            val error = account.enroll(EnrollTarget(p.apiBase, code, p.pin))
            if (error == null) {
                probed = null
                enterCode = EnterCodeState()
                page = EnrollPage.WELCOME
            } else {
                enterCode = enterCode.copy(busy = false, error = error)
            }
        }
    }

    /** “Pin is different”: stop without sending the code (board 1). */
    fun pinDifferent() {
        probed = null
        enterCode = enterCode.copy(pinPrefix = null, error = PIN_MISMATCH)
    }

    // ---- scan or link ------------------------------------------------------------------------

    /** Direct in-app QR scan: enrolls immediately. */
    fun enrollFromLink(link: String) {
        if (enrolling) return
        atHome.end()
        page = EnrollPage.WELCOME
        when (val parsed = EnrollLink.parse(link)) {
            is EnrollParse.Bad -> welcomeError = "This code can't be used: ${parsed.why}."
            is EnrollParse.Ok -> startEnrollTarget(parsed.target)
        }
    }

    /** External deep link: parse and ask the person to confirm host + pin before contacting the server. */
    fun requestEnrollFromExternalLink(link: String) {
        if (enrolling) return
        atHome.end()
        page = EnrollPage.WELCOME
        when (val parsed = EnrollLink.parse(link)) {
            is EnrollParse.Bad -> welcomeError = "This code can't be used: ${parsed.why}."
            is EnrollParse.Ok -> {
                val host = runCatching { URI(parsed.target.apiBase).host }.getOrNull() ?: parsed.target.apiBase
                welcomeError = null
                pendingEnrollLink = PendingEnrollLink(parsed.target, host, Pins.displayPrefix(parsed.target.pin))
            }
        }
    }

    fun confirmExternalEnroll() {
        val pending = pendingEnrollLink ?: return
        pendingEnrollLink = null
        if (enrolling) return
        startEnrollTarget(pending.target)
    }

    fun dismissExternalEnroll() {
        pendingEnrollLink = null
    }

    private fun startEnrollTarget(target: EnrollTarget) {
        welcomeBusy = true
        welcomeError = null
        viewModelScope.launch {
            val error = account.enroll(target)
            welcomeBusy = false
            welcomeError = error
        }
    }

    fun scanFailed() {
        welcomeError = "Couldn't open the code scanner. Enter the code by hand instead."
    }

    // ---- settings ----------------------------------------------------------------------------

    fun checkConnection() {
        if (checking) return
        checking = true
        viewModelScope.launch {
            try {
                account.checkConnection()
            } finally {
                checking = false
            }
        }
    }

    fun showLicences() {
        dialog = HomeDialog.Licences
    }

    fun askSignOut() {
        dialog = HomeDialog.SignOut(busy = false)
    }

    fun clearOnSignOut() {
        dialog = null
        pendingEnrollLink = null
    }

    fun signOut() {
        if ((dialog as? HomeDialog.SignOut)?.busy == true) return
        dialog = HomeDialog.SignOut(busy = true)
        viewModelScope.launch {
            dialog = when (val r = account.signOut()) {
                SignOutResult.Done -> null
                is SignOutResult.Offline -> HomeDialog.Offline(r.deviceId)
            }
        }
    }

    fun signOutHere() {
        dialog = null
        account.signOutLocally()
    }

    fun dismissDialog() {
        if ((dialog as? HomeDialog.SignOut)?.busy == true) return
        dialog = null
    }

    companion object {
        const val PIN_MISMATCH = "This isn't your Link server."
        const val BAD_CODE = "Check the code: it has 12 letters and digits, like 7KQ4-MZ2X-9TPH."
    }
}
