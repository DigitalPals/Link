package nl.digitalpals.link.store

import android.util.Log
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.DeviceView
import nl.digitalpals.link.api.EnrollRequest
import nl.digitalpals.link.api.EnrollResponse
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.HttpClients
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.PairingRequest
import nl.digitalpals.link.api.PinCapturingTrustManager
import nl.digitalpals.link.api.Pins
import nl.digitalpals.link.api.PushRegistration
import nl.digitalpals.link.api.RotateRequest
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.api.isPinMismatch
import nl.digitalpals.link.call.ApiCallBackend
import nl.digitalpals.link.call.CallBackend
import nl.digitalpals.link.call.CallManager
import nl.digitalpals.link.domain.AddressText
import nl.digitalpals.link.domain.CallerCrypto
import nl.digitalpals.link.domain.EnrollLink
import nl.digitalpals.link.domain.EnrollTarget
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.RecentsRules
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.sip.SipConfig
import nl.digitalpals.link.sip.SipEngine
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** FCM, behind an interface so builds without Firebase values (CI) and tests work. */
interface PushTokens {
    val available: Boolean
    suspend fun token(): String?
    suspend fun delete()
}

/** The keypad's status chip and the Settings rows (design README sections 2 and 2.1). */
data class LineState(
    val reachable: Boolean? = null,
    val device: DeviceView? = null,
    val disabled: Boolean = false,
    val pinMismatch: Boolean = false,
    val sipCheckedAt: Instant? = null,
    val sipOk: Boolean? = null,
    val checking: Boolean = false,
    val pushAvailable: Boolean = true,
) {
    val status: LineStatus get() = LineStatus.of(reachable, device?.push?.registered, disabled, pinMismatch)
}

data class RecentsState(
    val entries: List<HistoryEntry> = emptyList(),
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val offline: Boolean = false,
    val savedAt: Instant? = null,
    val seenUpTo: Instant? = null,
) {
    val unseenMissed: Int get() = RecentsRules.unseenCount(entries, seenUpTo)
}

sealed interface Probe {
    data class Ok(val apiBase: String, val pin: String) : Probe
    data class Bad(val message: String) : Probe
}

/** The outcome of checking another address of the enrolled server ([Account.checkAddress]). */
sealed interface AddressCheck {
    data class Ok(val apiBase: String, val display: String, val kind: ServerAddress.Kind, val pinPrefix: String) : AddressCheck
    data class Bad(val message: String) : AddressCheck
}

/** What GET /v1/pairing said at a server ([Account.pairingMode]). */
sealed interface PairingLookup {
    data class Found(val mode: LanPairing.Mode) : PairingLookup
    /** `404`: a call service from before PINs. */
    data object OldServer : PairingLookup
    /** `403 home_lan_only`: not on the home Wi-Fi (or through Tailscale). */
    data object NotHome : PairingLookup
    data object PinMismatch : PairingLookup
    data object Unreachable : PairingLookup
    data class Refused(val code: String) : PairingLookup
}

/** How POST /v1/pairing went ([Account.pair]). */
sealed interface PairResult {
    data object Done : PairResult
    /** `403 forbidden`: a wrong PIN, or the mode changed meanwhile; the caller reads the mode again. */
    data object Forbidden : PairResult
    data class Problem(val message: String) : PairResult
}

sealed interface SignOutResult {
    data object Done : SignOutResult
    data class Offline(val deviceId: String) : SignOutResult
}

/**
 * The enrolled phone: credentials, the line's state, recents, enrollment and
 * sign-out (design README section 7). Also the [CallManager.Listener] that
 * turns a 401 into a sign-out.
 */
class Account(
    private val scope: CoroutineScope,
    private val store: CredentialStore,
    private val prefs: AppPrefs,
    private val cache: RecentsCache,
    private val push: PushTokens,
    private val sip: SipEngine,
    private val appVersion: String,
    private val deviceName: () -> String,
    private val onSignedOut: () -> Unit = {},
    private val onEnrolled: () -> Unit = {},
    private val onPinRestored: () -> Unit = {},
    /** A call is ringing, being set up or connected: the server address isn't changed then. */
    private val callLive: () -> Boolean = { false },
    /** The server address changed: the event stream and the screens' data reconnect to it. */
    private val onAddressChanged: () -> Unit = {},
    /** The whole history as the server just returned it (the deletes forget what is gone). */
    private val onHistoryLoaded: (List<HistoryEntry>) -> Unit = {},
    /** The address in use couldn't be reached (no answer, not another key): Link chooses again (contract 3.1). */
    private val onUnreachable: () -> Unit = {},
    /**
     * WhatsApp notifications for this phone (contract 5.8): true only after `GET /v1/whatsapp/status`
     * answered 200 for this enrollment and while they are on ([WhatsAppController.alertsWanted]);
     * false leaves `whatsapp_alerts` out of the registration.
     */
    private val whatsAppAlerts: () -> Boolean = { false },
    /** The server refused `whatsapp_alerts` (an older one): this phone registered without it. */
    private val onWhatsAppAlertsRefused: () -> Unit = {},
) : CallManager.Listener {
    private val _credentials = MutableStateFlow(store.load())
    val credentials: StateFlow<Credentials?> = _credentials

    private val _line = MutableStateFlow(LineState(pushAvailable = push.available, sipCheckedAt = prefs.lastSipCheckAt))
    val line: StateFlow<LineState> = _line

    private val _recents = MutableStateFlow(
        RecentsState(
            entries = cache.load()?.entries.orEmpty(),
            loaded = false,
            savedAt = cache.savedAt(),
            seenUpTo = prefs.recentsSeenUpTo,
        ),
    )
    val recents: StateFlow<RecentsState> = _recents

    private val _signedOutByServer = MutableStateFlow(prefs.signedOutByServer)
    val signedOutByServer: StateFlow<Boolean> = _signedOutByServer

    private var cachedClient: Pair<Credentials, OkHttpClient>? = null
    private var cachedApi: Pair<Credentials, LinkApi>? = null
    private var cachedBackend: Pair<Credentials, CallBackend>? = null
    private var cachedSms: Pair<Credentials, SmsBackend>? = null
    private var cachedWhatsApp: Pair<Credentials, WhatsAppBackend>? = null
    private var refreshJob: Job? = null
    private var recentsJob: Job? = null

    /**
     * Each read of the history counts when it starts; one that finishes after a later one was
     * applied is older and is dropped, so a post-call label (or any newer entry) never goes back.
     */
    private val recentsStarted = AtomicLong()
    private var recentsApplied = 0L
    private val recentsLock = Any()
    private val recentsReading = AtomicInteger()

    /**
     * Reads counted up to here started before the last sign-out: they were the account signed
     * out, and what they bring (its Recents, a 401, out of reach) is dropped. Under [recentsLock].
     */
    private var recentsDropped = 0L

    /**
     * One `PUT /v1/devices/self/push` at a time, each with the token read inside
     * it: two that overlapped (a refresh and a new FCM token) could arrive
     * reversed and leave the server with the old token.
     */
    private val pushRegistration = Mutex()

    /**
     * A push-key request has been made (or is under way) since the key was last
     * found healthy: re-armed by the next refresh that finds it so ([ensurePushKey]).
     */
    private var pushKeyAsked = false

    val enrolled: Boolean get() = _credentials.value != null

    private fun pinnedClient(c: Credentials): OkHttpClient {
        cachedClient?.let { (k, client) -> if (k == c) return client }
        val client = HttpClients.pinned(c.pin)
        cachedClient = c to client
        return client
    }

    // A client retained by an old request can use a rotated token for the same enrollment
    // but must never authenticate as the phone that signed in next.
    private fun tokenFor(c: Credentials) =
        _credentials.value?.takeIf { it.deviceId == c.deviceId && it.pin == c.pin }?.apiToken

    fun api(): LinkApi? {
        val c = _credentials.value ?: return null
        cachedApi?.let { (k, api) -> if (k == c) return api }
        val api = LinkApi(c.apiBase.toHttpUrl(), pinnedClient(c)) { tokenFor(c) }
        cachedApi = c to api
        return api
    }

    fun backend(): CallBackend? {
        val c = _credentials.value ?: return null
        cachedBackend?.let { (k, b) -> if (k == c) return b }
        val api = api() ?: return null
        val sseClient = pinnedClient(c).newBuilder().readTimeout(45, TimeUnit.SECONDS).build()
        val b = ApiCallBackend(api, sseClient, c.deviceId, sipConfig(c))
        cachedBackend = c to b
        return b
    }

    /** The SMS API; sends get a 90 s read timeout (see [ApiSmsBackend]). */
    fun smsBackend(): SmsBackend? {
        val c = _credentials.value ?: return null
        val read = api() ?: return null
        cachedSms?.let { (k, b) -> if (k == c) return b }
        val writeClient = pinnedClient(c).newBuilder().readTimeout(90, TimeUnit.SECONDS).build()
        val write = LinkApi(c.apiBase.toHttpUrl(), writeClient) { tokenFor(c) }
        val b = ApiSmsBackend(c.deviceId, read, write)
        cachedSms = c to b
        return b
    }

    /** WhatsApp's API (contract 4.20); a send waits up to 45 s for its answer, then it is looked up. */
    fun whatsAppBackend(): WhatsAppBackend? {
        val c = _credentials.value ?: return null
        if (_line.value.disabled) return null
        val read = api() ?: return null
        cachedWhatsApp?.let { (k, b) -> if (k == c) return b }
        val writeClient = pinnedClient(c).newBuilder().readTimeout(45, TimeUnit.SECONDS).build()
        val write = LinkApi(c.apiBase.toHttpUrl(), writeClient) { tokenFor(c) }
        val b = ApiWhatsAppBackend(c.deviceId, read, write)
        cachedWhatsApp = c to b
        return b
    }

    fun sipConfig(c: Credentials): SipConfig = SipConfig(
        host = c.apiBase.toHttpUrl().host,
        port = c.sipPort,
        username = c.sipUsername,
        password = c.sipPassword,
        realm = c.sipRealm,
        transports = c.sipTransports,
    )

    // ---- enrollment ---------------------------------------------------------------------

    /** Connects to a typed address and reads the server's key, so the person can compare its pin. */
    suspend fun probe(input: String, handshakeOnly: Boolean = false): Probe {
        val base = EnrollLink.normalizeApi(input) ?: return Probe.Bad("Use the Link server's home or Tailscale address.")
        val trust = PinCapturingTrustManager(stopAfterCapture = handshakeOnly)
        val api = LinkApi(base.toHttpUrl(), HttpClients.withTrust(trust)) { null }
        return try {
            api.health()
            val pin = trust.capturedPin ?: return Probe.Bad("Can't reach the Link server. At home on Wi-Fi, or Tailscale on?")
            Probe.Ok(base, pin)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trust.capturedPin?.let { Probe.Ok(base, it) } ?: Probe.Bad("Can't reach the Link server. At home on Wi-Fi, or Tailscale on?")
        }
    }

    /** Returns null when enrolled, or the message to show (board 1's error list). */
    suspend fun enroll(target: EnrollTarget): String? {
        val api = LinkApi(target.apiBase.toHttpUrl(), HttpClients.pinned(target.pin)) { null }
        val token = runCatching { push.token() }.getOrNull()
        return try {
            val r = api.enroll(
                EnrollRequest(
                    code = target.code,
                    platform = "android",
                    deviceName = deviceName(),
                    appVersion = appVersion,
                    push = token?.let { PushRegistration("fcm", it) },
                ),
            )
            if (!keep(target.apiBase, target.pin, r)) return "The server's answer was incomplete. Try a new code."
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            when {
                e.httpStatus == 403 || e.code == "enrollment_code_invalid" ->
                    "That code didn't work. Codes work once and expire after 10 minutes. Make a new one on the server."
                e.httpStatus == 429 -> "Too many tries. Try again in ${minutes(e.retryAfterS)}."
                e.code == "device_limit_reached" -> "The server already has 8 phones."
                else -> "The server refused to enroll this phone (${e.code})."
            }
        } catch (e: Exception) {
            if (e.isPinMismatch()) "This isn't your Link server." else "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?"
        }
    }

    // ---- joining at home with the PIN (section 6, “Connect at home”) ----------------------

    /**
     * GET /v1/pairing at [apiBase] over TLS pinned to [pin] (the key the person compared): whether this phone creates the PIN, enters it, or can't join yet.
     */
    suspend fun pairingMode(apiBase: String, pin: String): PairingLookup {
        val api = LinkApi(apiBase.toHttpUrl(), HttpClients.pinned(pin)) { null }
        return try {
            val mode = LanPairing.Mode.of(api.pairingStatus().mode) ?: return PairingLookup.Refused("unknown_mode")
            PairingLookup.Found(mode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            when {
                e.httpStatus == 404 -> PairingLookup.OldServer
                e.code == "home_lan_only" -> PairingLookup.NotHome
                else -> PairingLookup.Refused(e.code)
            }
        } catch (e: Exception) {
            if (e.isPinMismatch()) PairingLookup.PinMismatch else PairingLookup.Unreachable
        }
    }

    /**
     * POST /v1/pairing: joins Link at [apiBase] (pinned to [pin]) with the six-digit [code],
     * creating it ([LanPairing.Mode.SETUP]) or entering it ([LanPairing.Mode.JOIN]). Enrolled
     * like [enroll] when it works. The PIN is sent once and never kept, logged or shown.
     */
    suspend fun pair(apiBase: String, pin: String, mode: LanPairing.Mode, code: String): PairResult {
        if (enrolled) return PairResult.Done
        if (!LanPairing.validPin(code) || mode == LanPairing.Mode.LOCKED) return PairResult.Problem(LanPairing.BAD_PIN)
        val api = LinkApi(apiBase.toHttpUrl(), HttpClients.pinned(pin)) { null }
        val token = runCatching { push.token() }.getOrNull()
        return try {
            currentCoroutineContext().ensureActive()
            if (enrolled) return PairResult.Done
            val request = PairingRequest(
                mode = mode.wire,
                pin = code,
                platform = "android",
                deviceName = deviceName(),
                appVersion = appVersion,
                push = token?.let { PushRegistration("fcm", it) },
            )
            val r = retryPairingIfBusy(stillOpen = { !enrolled }) { api.pair(request) }
            if (enrolled || keep(apiBase, pin, r)) PairResult.Done else PairResult.Problem(LanPairing.INCOMPLETE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Log.w(TAG, "pairing refused: ${e.httpStatus} ${e.code}")
            if (e.httpStatus == 403 && e.code != "home_lan_only") PairResult.Forbidden else PairResult.Problem(LanPairing.problem(e))
        } catch (e: Exception) {
            PairResult.Problem(if (e.isPinMismatch()) LanPairing.PIN_MISMATCH else LanPairing.UNREACHABLE)
        }
    }

    /**
     * Saves what POST /v1/enroll or /v1/pairing answered as this phone's credentials for
     * [apiBase] and its key [pin]; false when the answer lacks them (nothing is saved then).
     */
    private fun keep(apiBase: String, pin: String, r: EnrollResponse): Boolean {
        // A server from before push keys sends none: the phone asks for one later (refreshDevice).
        val pushKey = r.credentials.pushKey?.takeIf(CallerCrypto::validKey)
        val apiToken = r.credentials.apiToken
        val sipPassword = r.credentials.sipPassword
        if (apiToken.isNullOrEmpty() || sipPassword.isNullOrEmpty()) return false
        val c = Credentials(
            apiBase = apiBase,
            pin = pin,
            deviceId = r.device.deviceId,
            deviceName = r.device.name,
            enrolledAt = r.device.createdAt,
            apiToken = apiToken,
            sipUsername = r.sip.username,
            sipPassword = sipPassword,
            sipRealm = r.sip.realm,
            sipPort = r.sip.port,
            sipTransports = r.sip.transports,
            pushKey = pushKey,
            serverAddresses = ServerAddress.learn(emptyList(), r.device.serverAddresses),
            chosenAddresses = listOf(apiBase),
        )
        store.save(c)
        prefs.signedOutByServer = false
        prefs.pushKeyStale = false
        // The enrollment's registration carried no `whatsapp_alerts`; they wait for this server's status.
        prefs.whatsAppAlertsSent = false
        prefs.whatsAppSeen = false
        _signedOutByServer.value = false
        _credentials.value = c
        _line.value = LineState(reachable = true, device = r.device, pushAvailable = push.available)
        Log.i(TAG, "device enrolled")
        onEnrolled()
        scope.launch { checkSip() }
        return true
    }

    private fun minutes(seconds: Int?): String {
        val s = seconds ?: 60
        return if (s < 90) "$s seconds" else "${(s + 59) / 60} minutes"
    }

    // ---- server address -----------------------------------------------------------------

    /**
     * Settings › Server address, first step: is [input] another address of the server
     * this phone is enrolled with? Sends only `GET /v1/health`, without the API token,
     * over TLS that trusts nothing but the enrolled pin: a server with another key
     * fails the handshake before anything is sent. Changes nothing.
     */
    suspend fun checkAddress(input: String): AddressCheck {
        val c = _credentials.value ?: return AddressCheck.Bad(AddressText.UNREACHABLE)
        if (callLive()) return AddressCheck.Bad(AddressText.CALL_LIVE)
        val base = ServerAddress.normalize(input, c.apiBase) ?: return AddressCheck.Bad(AddressText.NOT_PRIVATE)
        if (base == c.apiBase) return AddressCheck.Bad(AddressText.SAME)
        val probe = LinkApi(base.toHttpUrl(), HttpClients.pinned(c.pin)) { null }
        return try {
            probe.health()
            AddressCheck.Ok(base, ServerAddress.display(base), ServerAddress.kindOf(base), Pins.displayPrefix(c.pin))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            AddressCheck.Bad(AddressText.refused(e.code))
        } catch (e: Exception) {
            AddressCheck.Bad(if (e.isPinMismatch()) AddressText.PIN_MISMATCH else AddressText.UNREACHABLE)
        }
    }

    /**
     * Settings › Server address, after the person confirmed: switches this phone to
     * [apiBase], another address of the same server (from [checkAddress]). Reads this
     * device there with the API token, again over TLS pinned to the enrolled key, and
     * tries the SIP account at the new host; only when both work is the address saved.
     * Returns null when switched, or the message to show; then nothing has changed.
     * Never while a call is live, so a call is never moved. A 401 here doesn't sign
     * the phone out: the address that works stays.
     */
    suspend fun switchAddress(apiBase: String): String? {
        val c = _credentials.value ?: return AddressText.SAVE_FAILED
        if (callLive()) return AddressText.CALL_LIVE
        if (apiBase == c.apiBase) return AddressText.SAME
        val there = runCatching { apiBase.toHttpUrl() }.getOrNull() ?: return AddressText.NOT_PRIVATE
        val api = LinkApi(there, HttpClients.pinned(c.pin)) { c.apiToken }
        // Null for a phone paused on the server: it matched this phone's token (so it knows
        // it) and refuses everything else with device_disabled.
        val device = try {
            api.deviceSelf()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            when {
                e.code == "device_disabled" -> null
                e.httpStatus == 401 -> return AddressText.UNKNOWN_DEVICE
                else -> return AddressText.refused(e.code)
            }
        } catch (e: Exception) {
            return if (e.isPinMismatch()) AddressText.PIN_MISMATCH else AddressText.UNREACHABLE
        }
        if (device != null && device.deviceId != c.deviceId) return AddressText.UNKNOWN_DEVICE
        // The server takes a paused phone's SIP account away: nothing to try then.
        val sipChecked = device?.enabled == true
        if (sipChecked && !runCatching { sip.checkAccount(sipConfig(c).copy(host = there.host)) }.getOrDefault(false)) {
            return AddressText.SIP_FAILED
        }
        if (callLive()) return AddressText.CALL_LIVE
        // Signed out or switched meanwhile: not this request's to change.
        val cur = _credentials.value
        if (cur == null || cur.deviceId != c.deviceId || cur.apiBase != c.apiBase) return AddressText.SAVE_FAILED
        // The latest credentials (a push key may have arrived meanwhile) with the new address,
        // which the phone keeps among those it knows (contract 3.1).
        val next = cur.copy(
            apiBase = apiBase,
            previousApiBase = cur.apiBase,
            serverAddresses = ServerAddress.learn(cur.serverAddresses, device?.serverAddresses.orEmpty()),
            chosenAddresses = ServerAddress.remember(cur.chosenAddresses, apiBase),
        )
        try {
            store.save(next)
        } catch (e: Exception) {
            Log.w(TAG, "server address not saved: ${e.javaClass.simpleName}")
            // The blob is replaced by a rename; should that have failed half-way, the old one is written back.
            runCatching { store.save(cur) }
            return AddressText.SAVE_FAILED
        }
        _credentials.value = next
        val now = Instant.now()
        if (sipChecked) prefs.lastSipCheckAt = now
        _line.update {
            it.copy(
                reachable = true,
                device = device ?: it.device,
                disabled = !sipChecked,
                pinMismatch = false,
                checking = false,
                sipOk = if (sipChecked) true else it.sipOk,
                sipCheckedAt = if (sipChecked) now else it.sipCheckedAt,
            )
        }
        Log.i(TAG, "server address changed (${ServerAddress.kindOf(apiBase).label.lowercase()})")
        onAddressChanged()
        refreshRecentsSoon()
        return null
    }

    /**
     * Link chose [to], another address of the same server that answered with the enrolled key
     * ([AddressSelector]), instead of [from]: kept as the address in use, [from] as the previous one.
     * The API, SMS and calls (SIP to the same host) use it from now on; the event stream and the
     * screens reconnect there. False when the address in use is no longer [from] (switched or signed
     * out meanwhile) or it couldn't be saved: then nothing changed.
     */
    fun useAddress(from: String, to: String): Boolean {
        val cur = _credentials.value ?: return false
        if (cur.apiBase != from || to == from) return false
        val next = cur.copy(apiBase = to, previousApiBase = from)
        try {
            store.save(next)
        } catch (e: Exception) {
            Log.w(TAG, "server address not saved: ${e.javaClass.simpleName}")
            runCatching { store.save(cur) }
            return false
        }
        cachedClient = null
        cachedApi = null
        cachedBackend = null
        cachedSms = null
        _credentials.value = next
        _line.update { it.copy(reachable = true, pinMismatch = false) }
        Log.i(TAG, "server address chosen (${ServerAddress.kindOf(to).label.lowercase()})")
        onAddressChanged()
        // This device and its server addresses, and the history, read there.
        scope.launch { refreshDevice() }
        refreshRecentsSoon()
        return true
    }

    // ---- line state, push, recents ------------------------------------------------------

    /** On launch and when the app comes to the foreground. */
    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            refreshDevice()
            refreshRecents()
        }
    }

    /**
     * Reads the device and settles its push registration and push key. An answer
     * that arrives after the phone was signed out (or enrolled again) belongs to
     * the device that asked, and is ignored: a late 401 can't sign out the new one.
     */
    suspend fun refreshDevice() {
        val deviceId = _credentials.value?.deviceId ?: return
        val api = api() ?: return
        val wasPinMismatch = _line.value.pinMismatch
        _line.update { it.copy(checking = true) }
        try {
            var device = api.deviceSelf()
            if (!isCurrent(deviceId)) return
            val listed = device.serverAddresses
            if (!device.push.registered || device.appVersion != appVersion || alertsChanged()) {
                // The registration carries app_version, so a version change settles after one request.
                pushRegistration.withLock {
                    val token = runCatching { push.token() }.getOrNull()
                    if (token != null && isCurrent(deviceId)) device = register(api, token, deviceId)
                }
            }
            if (!isCurrent(deviceId)) return
            learnAddresses(deviceId, listed)
            _line.update { it.copy(reachable = true, device = device, disabled = !device.enabled, pinMismatch = false, checking = false) }
            if (wasPinMismatch) onPinRestored()
            ensurePushKey(api, device)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (!isCurrent(deviceId)) return
            _line.update {
                it.copy(
                    reachable = true,
                    pinMismatch = false,
                    checking = false,
                    disabled = if (e.code == "device_disabled") true else it.disabled,
                )
            }
            if (wasPinMismatch && e.httpStatus != 401) onPinRestored()
            if (e.httpStatus == 401) onUnauthorized()
        } catch (e: Exception) {
            if (!isCurrent(deviceId)) return
            _line.update { it.copy(reachable = false, pinMismatch = e.isPinMismatch(), checking = false) }
            if (!e.isPinMismatch()) onUnreachable()
        }
    }

    private fun isCurrent(deviceId: String) = _credentials.value?.deviceId == deviceId

    /**
     * Keeps the server's addresses from GET /v1/devices/self (contract 3.1): the whole list
     * replaces the one kept; an empty or missing one keeps it ([ServerAddress.learn]). Switches nothing.
     */
    private fun learnAddresses(deviceId: String, listed: List<String>) {
        val cur = _credentials.value ?: return
        if (cur.deviceId != deviceId) return
        val list = ServerAddress.learn(cur.serverAddresses, listed)
        if (list == cur.serverAddresses) return
        val next = cur.copy(serverAddresses = list)
        try {
            store.save(next)
        } catch (e: Exception) {
            Log.w(TAG, "server addresses not saved: ${e.javaClass.simpleName}")
            runCatching { store.save(cur) }
            return
        }
        _credentials.value = next
        Log.i(TAG, "server addresses: ${list.size}")
    }

    fun onNewPushToken(token: String) {
        scope.launch {
            pushRegistration.withLock {
                // The device and token when this request's turn comes, not when it was started.
                val deviceId = _credentials.value?.deviceId ?: return@withLock
                val api = api() ?: return@withLock
                val latest = runCatching { push.token() }.getOrNull() ?: token
                if (!isCurrent(deviceId)) return@withLock
                runCatching { register(api, latest, deviceId) }
                    .onSuccess { d -> if (isCurrent(deviceId)) _line.update { it.copy(device = d, reachable = true, pinMismatch = false) } }
            }
        }
    }

    /**
     * WhatsApp's notifications were turned on or off here, or the server turned out to have
     * WhatsApp (or not): the registration says so again, when it differs from what was sent.
     */
    fun whatsAppAlertsChanged() {
        // Checked in turn, not now: a registration on its way may have read the value before this change.
        scope.launch {
            pushRegistration.withLock {
                val deviceId = _credentials.value?.deviceId ?: return@withLock
                if (!alertsChanged()) return@withLock
                val api = api() ?: return@withLock
                val token = runCatching { push.token() }.getOrNull() ?: return@withLock
                if (!isCurrent(deviceId)) return@withLock
                runCatching { register(api, token, deviceId) }
                    .onSuccess { d -> if (isCurrent(deviceId)) _line.update { it.copy(device = d, reachable = true, pinMismatch = false) } }
            }
        }
    }

    /** The server doesn't echo `whatsapp_alerts`: this phone keeps what it last registered. */
    private fun alertsChanged(): Boolean = whatsAppAlerts() != prefs.whatsAppAlertsSent

    private suspend fun register(api: LinkApi, token: String, deviceId: String): DeviceView {
        val alerts = whatsAppAlerts()
        val d = try {
            api.registerPush(registration(token, alerts))
        } catch (e: ApiException) {
            if (!alerts || !refusesAlerts(e) || !isCurrent(deviceId)) throw e
            // An older server (or one rolled back) refuses the unknown field: registered again
            // without it, so its calls and texts keep their pushes. Only when that one is taken
            // was the field the reason, and the alerts stay out until a later status says 200.
            val again = api.registerPush(registration(token, false))
            if (!isCurrent(deviceId)) return again
            Log.i(TAG, "push registration refused whatsapp_alerts; registered without")
            onWhatsAppAlertsRefused()
            prefs.whatsAppAlertsSent = false
            return again
        }
        if (isCurrent(deviceId)) prefs.whatsAppAlertsSent = alerts
        return d
    }

    /**
     * A registration refused for `whatsapp_alerts`: an older server refuses every unknown field
     * with `400 bad_request`; `422 invalid_field` on it would say the same.
     */
    private fun refusesAlerts(e: ApiException): Boolean =
        (e.httpStatus == 400 && e.code == "bad_request") || (e.code == "invalid_field" && e.field == "whatsapp_alerts")

    private fun registration(token: String, whatsAppAlerts: Boolean) =
        PushRegistration("fcm", token, appVersion = appVersion, whatsappAlerts = if (whatsAppAlerts) true else null)

    /**
     * Asks for a new push key (`POST /v1/devices/self/rotate {"push_key": true}`)
     * and stores it with the other credentials when this phone has none (enrolled
     * before push keys existed), when the server says it holds none for this
     * device ([device]`.push_key_set` false), or when a caller didn't decrypt with
     * the key held ([decryptCaller]): this phone's key and the server's differ, as
     * after a restored backup or a server rollback. Until then calls show “Link”
     * until the number loads. One request until a refresh finds the key healthy
     * (held, `push_key_set` not false, no caller that didn't decrypt): a refusal
     * (400 or 422) or an answer without a usable key is not retried until then or
     * the next app start; no answer, a server error, a rate limit or any other
     * error answer (a paused phone) is retried at the next refresh. So a key the
     * server loses later in the run (a restored backup) is replaced at the next
     * refresh, not only after an app restart.
     */
    private suspend fun ensurePushKey(api: LinkApi, device: DeviceView) {
        val c = _credentials.value ?: return
        val why = when {
            c.pushKey == null -> "none held"
            device.pushKeySet == false -> "the server holds none"
            prefs.pushKeyStale -> "a caller didn't decrypt"
            else -> {
                // Healthy: a later loss of the key gets one request again.
                pushKeyAsked = false
                return
            }
        }
        if (pushKeyAsked) return
        pushKeyAsked = true
        Log.i(TAG, "asking for a push key: $why")
        try {
            val key = api.rotate(RotateRequest(apiToken = false, sipPassword = false, pushKey = true)).credentials.pushKey
            if (!CallerCrypto.validKey(key)) {
                Log.w(TAG, "push key rotation answered without a usable key")
                return
            }
            val cur = _credentials.value ?: return
            if (cur.deviceId != c.deviceId) return
            val next = cur.copy(pushKey = key)
            store.save(next)
            _credentials.value = next
            prefs.pushKeyStale = false
            Log.i(TAG, "push key stored")
        } catch (e: CancellationException) {
            if (isCurrent(c.deviceId)) pushKeyAsked = false
            throw e
        } catch (e: ApiException) {
            // A late answer for a device signed out since: not this phone's to act on.
            if (!isCurrent(c.deviceId)) return
            Log.w(TAG, "push key rotation refused: ${e.httpStatus} ${e.code}")
            // Only a refusal of the request itself waits for a healthy refresh; a
            // transient answer (5xx, 429, device_disabled) is asked again like no answer.
            if (e.httpStatus != 400 && e.httpStatus != 422) pushKeyAsked = false
            if (e.httpStatus == 401) onUnauthorized()
        } catch (e: Exception) {
            if (isCurrent(c.deviceId)) pushKeyAsked = false
        }
    }

    /**
     * The caller of a `call.incoming` push (contract 5.1) opened with this phone's
     * push key: the number, `""` when withheld, or null when the push has no
     * caller, the phone no key, or it doesn't decrypt. A caller that doesn't
     * decrypt means the server encrypts with another key: the key is marked stale
     * and replaced at the next refresh ([ensurePushKey]). No network here: it runs
     * in the FCM handler. Never logs the number.
     */
    fun decryptCaller(msg: PushMessage): String? {
        val sealed = msg.caller ?: return null
        val key = _credentials.value?.pushKey ?: return null
        val number = CallerCrypto.decrypt(key, msg.callId, sealed)
        if (number == null) {
            Log.w(TAG, "caller doesn't decrypt; showing it without, and asking for a new push key at the next refresh")
            // Only for the key still held: one replaced meanwhile is already new.
            if (_credentials.value?.pushKey == key) prefs.pushKeyStale = true
        }
        return number
    }

    suspend fun refreshRecents() {
        // Counted before the credentials are read: a sign-out after this drops the read.
        val read = recentsStarted.incrementAndGet()
        val api = api() ?: return
        recentsReading.incrementAndGet()
        _recents.update { it.copy(refreshing = true) }
        try {
            val entries = mutableListOf<HistoryEntry>()
            var before: String? = null
            val seenCursors = HashSet<String>()
            do {
                val page: HistoryResponse = api.history(limit = 100, before = before)
                if (page.entries.isEmpty()) break
                entries += page.entries
                val next = page.nextBefore
                before = if (next != null && seenCursors.add(next)) next else null
            } while (before != null && entries.size < RecentsCache.MAX)
            val list = entries.take(RecentsCache.MAX)
            val applied = synchronized(recentsLock) {
                if (read <= recentsDropped || read < recentsApplied) return@synchronized false
                recentsApplied = read
                if (list != _recents.value.entries || cache.savedAt() == null) {
                    cache.save(HistoryResponse(list))
                }
                _recents.update { it.copy(entries = list, loaded = true, offline = false, savedAt = cache.savedAt()) }
                true
            }
            if (applied) onHistoryLoaded(list)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            // The account signed out meanwhile: its 401 never signs out the next one.
            if (synchronized(recentsLock) { read <= recentsDropped }) return
            _recents.update { it.copy(loaded = true) }
            if (e.httpStatus == 401) onUnauthorized()
        } catch (e: Exception) {
            // A later read that already came back says Link was reachable.
            synchronized(recentsLock) {
                if (read > recentsApplied && read > recentsDropped) _recents.update { it.copy(loaded = true, offline = true) }
            }
        } finally {
            recentsReading.decrementAndGet()
            // Still reading while another read is out.
            _recents.update { it.copy(refreshing = recentsReading.get() > 0) }
        }
    }

    fun refreshRecentsSoon() {
        if (recentsJob?.isActive == true) return
        recentsJob = scope.launch { refreshRecents() }
    }

    /** Entries deleted on the server (by either phone): gone from the list and the saved copy. */
    fun dropHistory(callIds: Collection<String>) {
        val gone = callIds.toHashSet()
        val entries = _recents.value.entries
        if (entries.none { it.callId in gone }) return
        val list = entries.filterNot { it.callId in gone }
        cache.save(HistoryResponse(list))
        _recents.update { it.copy(entries = list, savedAt = cache.savedAt()) }
    }

    /**
     * A `transcript` event (contract 4.14): the call's Recents mark follows at once. Only the
     * state word is kept, with the entry; a call this phone doesn't list yet comes with the
     * next read of the history.
     */
    fun transcriptChanged(callId: String, state: String) {
        val entries = _recents.value.entries
        val at = entries.indexOfFirst { it.callId == callId }
        if (at < 0) {
            refreshRecentsSoon()
            return
        }
        if (entries[at].transcript == state) {
            // Ready to ready: a correction or a new summary; the history's summary line is read again.
            if (state == TranscriptState.READY) refreshRecentsSoon()
            return
        }
        val list = entries.toMutableList().also { it[at] = it[at].copy(transcript = state) }
        cache.save(HistoryResponse(list))
        _recents.update { it.copy(entries = list, savedAt = cache.savedAt()) }
    }

    /** Opening Recents marks every missed call so far as seen on this phone. */
    fun markRecentsSeen() {
        val newest = _recents.value.entries
            .mapNotNull { runCatching { Instant.parse(it.endedAt) }.getOrNull() }
            .maxOrNull() ?: Instant.now()
        val seen = maxOf(newest, _recents.value.seenUpTo ?: Instant.EPOCH)
        prefs.recentsSeenUpTo = seen
        _recents.update { it.copy(seenUpTo = seen) }
    }

    /** Settings › Check connection: the API, then a one-off SIP REGISTER. */
    suspend fun checkConnection() {
        refreshDevice()
        if (_line.value.reachable == true) checkSip()
    }

    suspend fun checkSip(): Boolean {
        val c = _credentials.value ?: return false
        val ok = runCatching { sip.checkAccount(sipConfig(c)) }.getOrDefault(false)
        if (ok) {
            val now = Instant.now()
            prefs.lastSipCheckAt = now
            _line.update { it.copy(sipOk = true, sipCheckedAt = now) }
        } else {
            _line.update { it.copy(sipOk = false) }
        }
        return ok
    }

    // ---- sign-out -----------------------------------------------------------------------

    /** Revokes on the server, then erases everything local; offline it changes nothing. */
    suspend fun signOut(): SignOutResult {
        val c = _credentials.value ?: return SignOutResult.Done
        val api = api() ?: return SignOutResult.Done
        try {
            api.revokeSelf()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.httpStatus != 401) return SignOutResult.Offline(c.deviceId)
        } catch (e: Exception) {
            return SignOutResult.Offline(c.deviceId)
        }
        eraseLocal(byServer = false)
        return SignOutResult.Done
    }

    /** “Sign out on this phone only”: the server keeps the device until the revoke command runs. */
    fun signOutLocally() = eraseLocal(byServer = false)

    fun acknowledgeServerSignOut() {
        prefs.signedOutByServer = false
        _signedOutByServer.value = false
    }

    private fun eraseLocal(byServer: Boolean) {
        val had = _credentials.value != null
        scope.launch { runCatching { push.delete() } }
        store.clear()
        prefs.clearAccountState()
        prefs.signedOutByServer = byServer
        cachedClient = null
        cachedApi = null
        cachedBackend = null
        cachedSms = null
        cachedWhatsApp = null
        pushKeyAsked = false
        _credentials.value = null
        _signedOutByServer.value = byServer
        _line.value = LineState(pushAvailable = push.available)
        // With the credentials gone, so no read starts for this account after: any still out is dropped.
        synchronized(recentsLock) {
            recentsDropped = recentsStarted.get()
            cache.clear()
            _recents.value = RecentsState()
        }
        if (had) {
            Log.i(TAG, if (byServer) "signed out by the server" else "signed out")
            onSignedOut()
        }
    }

    // ---- CallManager.Listener -----------------------------------------------------------

    override fun onUnauthorized() {
        if (_credentials.value != null) eraseLocal(byServer = true)
    }

    override fun onDevice(device: DeviceView) {
        _line.update { it.copy(device = device, disabled = !device.enabled, reachable = true, pinMismatch = false) }
    }

    override fun onReachable(reachable: Boolean) {
        _line.update { it.copy(reachable = reachable, pinMismatch = if (reachable) false else it.pinMismatch) }
        if (!reachable) onUnreachable()
    }

    override fun onPinMismatch() {
        _line.update { it.copy(reachable = false, pinMismatch = true, checking = false) }
    }

    override fun onCallFinished() {
        refreshRecentsSoon()
    }

    private companion object {
        const val TAG = "LinkAccount"
    }
}
