package nl.digitalpals.link.sip

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nl.digitalpals.link.BuildConfig
import nl.digitalpals.link.api.CallQualityReport
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.domain.VoiceBoost
import org.linphone.core.Account
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.CallStats
import org.linphone.core.Config
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.GlobalState
import org.linphone.core.LogLevel
import org.linphone.core.MediaEncryption
import org.linphone.core.Reason
import org.linphone.core.RegistrationState
import org.linphone.core.StreamType
import org.linphone.core.TransportType

/**
 * Linphone SDK behind [SipEngine]. The core lives on the main thread (Linphone
 * iterates there), is started for a call or an account check and stopped
 * again when idle, so nothing listens or keeps a connection open between calls.
 *
 * Liblinphone only persists settings, accounts and auth info into its in-memory
 * config while [GlobalState.On], and restarting a stopped core re-initialises
 * the C++ Core from that config (detaching any previously created [Account]
 * references). We therefore always start the core first, re-apply runtime
 * settings and rebuild/verify the Link account on the live core, and verify
 * that the CallParams remain bound to the Link identity before inviting.
 */
class LinphoneSipEngine internal constructor(
    private val driver: SipDriver,
    private val scheduler: SipScheduler,
    private val dispatcher: CoroutineDispatcher,
    private val clock: () -> Long,
    private val log: SipLogger,
    audioMode: AudioModePort = NoAudioMode,
    private val wifiLock: WifiLockPort = NoWifiLock,
    private val network: NetworkPort = NoNetwork,
) : SipEngine {
    constructor(context: Context) : this(
        driver = AndroidLinphoneDriver(context.applicationContext),
        scheduler = MainSipScheduler(Handler(Looper.getMainLooper())),
        dispatcher = Dispatchers.Main,
        clock = System::currentTimeMillis,
        log = AndroidSipLogger,
        audioMode = AndroidAudioMode(context.applicationContext),
        wifiLock = AndroidWifiLock(context.applicationContext),
        network = AndroidNetworkWatch(context.applicationContext),
    )

    private val callAudioMode = CallAudioMode(audioMode)

    private var core: SipCore? = null
    private var account: SipAccount? = null
    private var accountKey: SipConfig? = null
    private var accountTransport: String? = null
    private var call: SipCall? = null
    private var attempt: Attempt? = null
    private var bluetoothPreferred = false
    private var desiredMuted = false
    private var desiredSpeakerMuted = false
    private var registration: CompletableDeferred<Boolean>? = null

    /** Louder for this call ([LouderVoice]): the guard's boost, and what Linphone's playback gain is now. */
    private val louder = LouderGuard()
    private var louderAppliedDb = 0f

    /** The output Louder last played through; a change takes the boost away until the new one settles. */
    private var louderRouteId: String? = null

    private val _leg = MutableStateFlow<SipLeg?>(null)
    override val leg: StateFlow<SipLeg?> = _leg

    /** The leg that connected, until its end: its counts and numbers for [reports]. */
    private var legStats: LegStats? = null
    private val _reports = MutableSharedFlow<LegReport>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val reports: Flow<LegReport> = _reports.asSharedFlow()

    private data class Attempt(
        val config: SipConfig,
        val extension: String,
        val callId: String,
        val deadlineAtMs: Long,
        val transports: List<String>,
        val index: Int,
        val reachedServer: Boolean = false,
    )

    private sealed interface ReadyAccount {
        data class Ok(val core: SipCore, val account: SipAccount) : ReadyAccount
        data class Failed(val reason: String) : ReadyAccount
    }

    private val coreCallbacks = object : SipCoreCallbacks {
        override fun onCallStateChanged(call: SipCall, state: SipCallEvent) {
            if (call != this@LinphoneSipEngine.call) return
            onCallState(call, state)
        }

        override fun onAudioDevicesChanged() = publishRoutes()

        override fun onRegistrationStateChanged(state: SipRegistrationEvent) {
            when (state) {
                SipRegistrationEvent.OK -> registration?.complete(true)
                SipRegistrationEvent.FAILED -> registration?.complete(false)
                SipRegistrationEvent.CLEARED ->
                    if (call == null && attempt == null && registration == null) stopSoon()
            }
        }
    }

    override fun join(config: SipConfig, extension: String, callId: String, deadlineAtMs: Long) = onMain {
        prepareEpoch++
        registration?.let { pending ->
            registration = null
            pending.complete(false)
        }
        // A connected leg still on (its end never came): it reports what it has.
        finishLeg(failed = false, reason = null, stale = true)
        call?.let { stale ->
            call = null
            stale.terminate()
        }
        attempt = null
        bluetoothPreferred = false
        desiredMuted = false
        desiredSpeakerMuted = false
        resetLouder()
        louderRouteId = null
        val transports = normalizeTransports(config.transports)
        _leg.value = SipLeg(callId, SipLegState.DIALING)
        holdCallResources(callId)
        place(Attempt(config, extension, callId, deadlineAtMs, transports, 0))
    }

    private fun place(a: Attempt) {
        attempt = a
        val transport = a.transports[a.index]
        val ready = ensureCoreAndAccount(a.config, transport)
        if (ready !is ReadyAccount.Ok) {
            fail(a.callId, (ready as ReadyAccount.Failed).reason)
            return
        }
        when (val invited = ready.core.invite(ready.account, a.config, a.extension, transport, a.callId)) {
            is InviteResult.Failed -> fail(a.callId, invited.reason)
            is InviteResult.Placed -> {
                call = invited.call
                if (desiredMuted) invited.call.setMuted(true)
                if (desiredSpeakerMuted) invited.call.setSpeakerMuted(true)
                log.i(TAG, "join placed transport=$transport")
                // The outputs from the start: Speaker works (and Speaker when unfolded decides) while calling.
                publishRoutes()
            }
        }
    }

    private fun onCallState(c: SipCall, state: SipCallEvent) {
        val a = attempt ?: return
        when (state) {
            SipCallEvent.OutgoingProgress -> {
                attempt = a.copy(reachedServer = true)
                update(a.callId) { it.copy(state = SipLegState.DIALING) }
            }
            SipCallEvent.OutgoingRinging -> {
                attempt = a.copy(reachedServer = true)
                update(a.callId) { it.copy(state = SipLegState.RINGING) }
            }
            is SipCallEvent.Connected -> {
                attempt = a.copy(reachedServer = true)
                if (state.streamsRunning) log.i(TAG, "media call=${a.callId} codec=${state.codec}")
                if (legStats == null) startLeg(a.callId)
                holdWifiLock(a.callId)
                if (desiredMuted) c.setMuted(true)
                if (desiredSpeakerMuted) c.setSpeakerMuted(true)
                update(a.callId) { it.copy(state = SipLegState.CONNECTED, codec = state.codec ?: it.codec, muted = desiredMuted) }
                if (!bluetoothPreferred) {
                    bluetoothPreferred = true
                    core?.preferBluetooth(c)
                }
                publishRoutes()
            }
            is SipCallEvent.Error -> {
                val timeLeft = a.deadlineAtMs - clock() > 1500
                call = null
                if (!a.reachedServer && state.transportProblem && timeLeft && a.index + 1 < a.transports.size) {
                    log.w(TAG, "join over ${a.transports[a.index]} failed (${state.reason}); trying ${a.transports[a.index + 1]}")
                    place(a.copy(index = a.index + 1))
                } else {
                    fail(a.callId, state.reason)
                }
            }
            is SipCallEvent.Quality -> {
                log.i(TAG, state.quality.logLine(a.callId))
                legStats?.quality = state.quality
            }
            is SipCallEvent.End -> {
                finishLeg(failed = false, reason = state.reason)
                if (_leg.value?.isOver == false) update(a.callId) { it.copy(state = SipLegState.ENDED) }
                releaseCallResources(a.callId)
            }
            SipCallEvent.Released -> {
                finishLeg(failed = false, reason = null)
                if (_leg.value?.isOver == false) update(a.callId) { it.copy(state = SipLegState.ENDED) }
                releaseCallResources(a.callId)
                call = null
                attempt = null
                bluetoothPreferred = false
                desiredMuted = false
                desiredSpeakerMuted = false
                // Louder's 0 dB, if a SIM call's speaker mute held it back at End.
                applyLouder()
                stopSoon()
            }
        }
    }

    private fun fail(callId: String, why: String) {
        // A leg that connected and then failed (an error after connect) still reports.
        finishLeg(failed = true, reason = why)
        log.w(TAG, "join failed call=$callId: $why")
        _leg.value = (_leg.value?.takeIf { it.callId == callId } ?: SipLeg(callId, SipLegState.FAILED))
            .copy(state = SipLegState.FAILED, failure = why)
        releaseCallResources(callId)
        call = null
        attempt = null
        bluetoothPreferred = false
        desiredMuted = false
        desiredSpeakerMuted = false
        applyLouder()
        stopSoon()
    }

    /** The leg connected: its quality report counts from now (outputs and networks). */
    private fun startLeg(callId: String) {
        val stats = LegStats(callId)
        legStats = stats
        network.watch { key -> onMain { if (legStats === stats) stats.network(key) } }
    }

    /**
     * The connected leg's end, however it came: its one report ([reports]). Nothing when no leg
     * connected, or its report went already. [stale]: replaced by a new join before its end came.
     */
    private fun finishLeg(failed: Boolean, reason: String?, stale: Boolean = false) {
        val stats = legStats ?: return
        legStats = null
        network.stop()
        val end = if (stale) CallQualityReport.UNKNOWN else QualityReports.end(failed, reason, stats.quality != null, stats.networkUp)
        val report = stats.report(end)
        log.i(TAG, "leg report end=$end outputs=${report.routeChanges} networks=${report.networkChanges}")
        _reports.tryEmit(LegReport(stats.callId, report))
    }

    private var prepareEpoch: Long = 0L

    /**
     * Starts the core and configures the account off the answer's critical path. It
     * runs after whatever the main thread is doing now (the ringing screen, sending
     * POST /v1/calls), sets no audio mode and never registers; [join] then finds the
     * core started and the account ready. Stops on its own when no join follows.
     */
    override fun prepare(config: SipConfig) = onMain {
        val epoch = ++prepareEpoch
        scheduler.post {
            if (epoch != prepareEpoch || call != null || attempt != null || registration != null) return@post
            val transport = normalizeTransports(config.transports).first()
            val ready = ensureCoreAndAccount(config, transport)
            if (ready is ReadyAccount.Failed) {
                log.w(TAG, "sip not prepared: ${ready.reason}")
                stopSoon()
                return@post
            }
            log.i(TAG, "sip prepared transport=$transport")
            // A safety net: the ringing ends (or the call is placed) long before this.
            stopSoon(delayMs = PREPARED_IDLE_MS)
        }
    }

    override fun unprepare() = onMain {
        prepareEpoch++
        if (call == null && attempt == null && registration == null && core != null) stopSoon()
    }

    override fun hangup() = onMain {
        val c = call
        if (c == null) {
            _leg.value?.let { if (!it.isOver) _leg.value = it.copy(state = SipLegState.ENDED) }
            attempt = null
            releaseCallResources(_leg.value?.callId)
            return@onMain
        }
        c.terminate()
    }

    override fun setMuted(muted: Boolean) = onMain {
        desiredMuted = muted
        call?.setMuted(muted)
        _leg.value?.let { _leg.value = it.copy(muted = muted) }
    }

    override fun setSpeakerMuted(muted: Boolean) = onMain {
        desiredSpeakerMuted = muted
        call?.setSpeakerMuted(muted)
        // Linphone put back its playback gain from before the mute: Louder catches up.
        if (!muted) applyLouder()
    }

    override fun setBoost(boost: VoiceBoost) = onMain {
        val c = call
        val leg = _leg.value
        if (c == null || leg == null || leg.isOver) {
            log.w(TAG, "louder not changed: no call")
            return@onMain
        }
        if (boost == louder.limit) return@onMain
        louder.turn(boost, levelOf(c), clock())
        _leg.value = leg.copy(boost = boost)
        applyLouder()
        scheduler.cancel(louderTick)
        if (louder.active) scheduler.postDelayed(louderTick, LouderVoice.POLL_MS)
        log.i(TAG, "louder call=${leg.callId} limit=${boost.db}dB boost=${louder.boostDb}dB")
    }

    /**
     * While Louder is on, and while it fades out after Off: the guard reads the incoming
     * level every [LouderVoice.POLL_MS] and moves the gain a step at a time.
     */
    private val louderTick: Runnable = object : Runnable {
        override fun run() {
            val c = call ?: return
            if (!louder.active) return
            louder.onLevel(levelOf(c), clock())
            applyLouder()
            if (louder.active) scheduler.postDelayed(this, LouderVoice.POLL_MS)
        }
    }

    private fun levelOf(c: SipCall): Float = LouderVoice.levelDbfs(c.incomingLevel())

    /**
     * The call's audio goes to output [routeId] now (or is about to). Another output
     * than before takes Louder's boost away at once, before or as the switch interrupts
     * the sound; the guard brings it back once the new output has settled.
     */
    private fun rerouteLouder(routeId: String?) {
        if (routeId == null || routeId == louderRouteId) return
        val first = louderRouteId == null
        louderRouteId = routeId
        if (first || !louder.active) return
        louder.rerouted(clock())
        applyLouder()
        log.i(TAG, "louder call=${_leg.value?.callId} new output: boost=${louder.boostDb}dB until it settles")
    }

    /**
     * Linphone's playback gain to the guard's boost. Not while the speaker is muted
     * for a SIM call: Linphone's setter would undo that mute ([setSpeakerMuted]
     * catches up when it ends).
     */
    private fun applyLouder() {
        if (desiredSpeakerMuted) return
        setPlaybackGain(louder.boostDb)
    }

    /** Sets Linphone's playback gain to a real [realDb] when it isn't that already. */
    private fun setPlaybackGain(realDb: Float) {
        if (realDb == louderAppliedDb) return
        val c = core ?: return
        c.setPlaybackGainDb(LouderVoice.linphoneDb(realDb))
        louderAppliedDb = realDb
    }

    /**
     * Louder off and Linphone's gain back at 0 dB: the next call starts as before Louder
     * existed. While a SIM call mutes the speaker, the 0 dB waits too (Released, or the
     * next join, sets it).
     */
    private fun resetLouder() {
        scheduler.cancel(louderTick)
        louder.reset()
        applyLouder()
    }

    override fun sendDtmf(digit: Char) = onMain {
        call?.sendDtmf(digit)
    }

    override fun selectRoute(routeId: String) = onMain {
        val c = call
        val core = core
        if (c == null || core == null) {
            log.w(TAG, "route not changed: no call")
            return@onMain
        }
        // The boost goes before the switch, so the new output starts without it.
        rerouteLouder(routeId)
        core.selectRoute(c, routeId)
        publishRoutes()
    }

    override suspend fun checkAccount(config: SipConfig): Boolean {
        val result = CompletableDeferred<Boolean>()
        var checkedAccount: SipAccount? = null
        val started = withContext(dispatcher) {
            if (call != null || attempt != null || registration != null) return@withContext false
            val transport = normalizeTransports(config.transports).first()
            val ready = ensureCoreAndAccount(config, transport)
            if (ready !is ReadyAccount.Ok) {
                log.w(TAG, "account check skipped: ${(ready as ReadyAccount.Failed).reason}")
                return@withContext false
            }
            registration = result
            checkedAccount = ready.account
            if (!ready.core.setRegisterEnabled(ready.account, true)) {
                registration = null
                return@withContext false
            }
            true
        }
        if (!started) return false
        val ok = withTimeoutOrNull(10_000) { result.await() } ?: false
        withContext(dispatcher) {
            if (registration === result) registration = null
            val activeCore = core
            val acc = checkedAccount
            if (activeCore != null && activeCore.isStarted && acc != null && acc == account && call == null && attempt == null) {
                activeCore.setRegisterEnabled(acc, false)
            }
            if (call == null && attempt == null && registration == null) stopSoon(delayMs = 4_000)
        }
        log.i(TAG, "account check ${if (ok) "ok" else "failed"}")
        return ok
    }

    override fun reset() = onMain {
        if (call == null) {
            // A last safety net: nothing outlives the call that held it.
            if (attempt == null) releaseCallResources(_leg.value?.callId)
            _leg.value = null
        }
    }

    /**
     * For the length of a call, from join: the low-latency Wi-Fi lock, and
     * MODE_IN_COMMUNICATION set before Linphone opens its audio streams
     * (changing the mode under open streams reroutes them mid-call). The mode
     * is set only here, not on later re-INVITEs, so a SIM call's mode is never
     * overridden mid-call.
     */
    private fun holdCallResources(callId: String) {
        holdWifiLock(callId)
        if (callAudioMode.ensureCommunication()) log.i(TAG, "audio mode set to communication call=$callId")
    }

    /** Takes the Wi-Fi lock if it is not held (again on connect, in case the first try failed). */
    private fun holdWifiLock(callId: String) {
        if (wifiLock.isHeld) return
        wifiLock.acquire()
        log.i(TAG, "wifi lock acquired call=$callId held=${wifiLock.isHeld}")
    }

    /** Undoes [holdCallResources] on every way a call ends; safe to call again. */
    private fun releaseCallResources(callId: String?) {
        if (louder.used) log.i(TAG, "louder call=$callId ended ${louder.summary()}")
        resetLouder()
        if (wifiLock.isHeld) {
            wifiLock.release()
            log.i(TAG, "wifi lock released call=$callId")
        }
        if (callAudioMode.restore()) log.i(TAG, "audio mode restored call=$callId")
    }

    private fun ensureCoreAndAccount(config: SipConfig, transport: String): ReadyAccount {
        validateConfig(config)?.let { return ReadyAccount.Failed(it) }
        scheduler.cancel(stopRunnable)
        val c = core ?: driver.createCore(coreCallbacks).also { core = it }
        if (!c.isStarted) {
            if (!c.start() || !c.isStarted) {
                clearCachedAccount()
                return ReadyAccount.Failed("sip core did not start")
            }
            c.applyRuntimeSettings()
            clearCachedAccount()
        }
        val existing = account
        if (existing != null &&
            accountKey == config &&
            accountTransport == transport &&
            c.hasValidAccount(existing, config, transport)
        ) {
            return ReadyAccount.Ok(c, existing)
        }
        c.clearAccountsAndAuth()
        val fresh = c.configureAccount(config, transport)
        if (fresh == null || !c.hasValidAccount(fresh, config, transport)) {
            c.clearAccountsAndAuth()
            clearCachedAccount()
            return ReadyAccount.Failed("sip account not configured")
        }
        account = fresh
        accountKey = config
        accountTransport = transport
        return ReadyAccount.Ok(c, fresh)
    }

    private fun clearCachedAccount() {
        account = null
        accountKey = null
        accountTransport = null
    }

    private fun publishRoutes() {
        val core = core ?: return
        val (routes, current) = core.audioRoutes(call)
        _leg.value?.let { leg ->
            val next = leg.copy(routes = routes, route = current ?: leg.route)
            if (next.route?.id != leg.route?.id || next.routes.map { it.type } != leg.routes.map { it.type }) {
                // Types only: a Bluetooth device's name can carry a person's name.
                log.i(TAG, "audio call=${leg.callId} output=${next.route?.type ?: "default"} outputs=${next.routes.map { it.type }}")
            }
            _leg.value = next
            // A switch Linphone or Android made (a headset connected or gone) as well as the person's.
            if (current != null) rerouteLouder(current.id)
            legStats?.route(current?.id)
        }
    }

    private val stopRunnable = Runnable {
        val c = core ?: return@Runnable
        if (call == null && registration == null && attempt == null) {
            c.stop()
            clearCachedAccount()
        }
    }

    private fun stopSoon(delayMs: Long = 1_000) {
        scheduler.cancel(stopRunnable)
        scheduler.postDelayed(stopRunnable, delayMs)
    }

    private fun onMain(block: () -> Unit) = scheduler.runOnMain(block)

    internal companion object {
        const val TAG = "LinkSip"
        const val RANDOM_PORT = -1
        const val DEFAULT_SIP_PORT = 5060

        /** How long a prepared core waits for its join before it stops (longer than any ring). */
        const val PREPARED_IDLE_MS = 90_000L

        fun normalizeTransports(configured: List<String>): List<String> =
            configured.map { it.lowercase() }.filter { it == "tcp" || it == "udp" }.distinct().ifEmpty { listOf("tcp", "udp") }

        fun validateConfig(config: SipConfig): String? = when {
            config.host.isBlank() -> "missing sip host"
            config.port !in 1..65535 -> "invalid sip port"
            config.username.isBlank() -> "missing sip username"
            config.password.isBlank() -> "missing sip password"
            config.realm.isBlank() -> "missing sip realm"
            else -> null
        }

        fun hostMatches(actual: String?, expected: String): Boolean {
            if (actual.isNullOrBlank()) return false
            return actual.trim('[', ']').equals(expected.trim('[', ']'), ignoreCase = true)
        }
    }

    private fun update(callId: String, f: (SipLeg) -> SipLeg) {
        val cur = _leg.value?.takeIf { it.callId == callId } ?: SipLeg(callId, SipLegState.DIALING)
        _leg.value = f(cur)
    }
}

// ---- internal Linphone SDK adapter (testable in JVM unit tests) -------------------------

internal interface SipScheduler {
    fun runOnMain(block: () -> Unit)

    /** [block] on the main thread after what it is doing now (never inline). */
    fun post(block: () -> Unit) = runOnMain(block)

    fun postDelayed(runnable: Runnable, delayMs: Long)
    fun cancel(runnable: Runnable)
}

internal class MainSipScheduler(private val main: Handler) : SipScheduler {
    override fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    override fun post(block: () -> Unit) {
        main.post(block)
    }

    override fun postDelayed(runnable: Runnable, delayMs: Long) {
        main.postDelayed(runnable, delayMs)
    }

    override fun cancel(runnable: Runnable) {
        main.removeCallbacks(runnable)
    }
}

internal interface SipLogger {
    fun i(tag: String, msg: String)
    fun w(tag: String, msg: String)
}

internal object AndroidSipLogger : SipLogger {
    override fun i(tag: String, msg: String) {
        Log.i(tag, msg)
    }

    override fun w(tag: String, msg: String) {
        Log.w(tag, msg)
    }
}

internal interface SipAccount

internal interface SipCall {
    fun terminate()
    fun setMuted(muted: Boolean)
    fun setSpeakerMuted(muted: Boolean)
    fun sendDtmf(digit: Char)

    /**
     * The incoming level Linphone measures before its playback gain (`Call.playVolume`:
     * 10·log10 of RMS / 0.7 full scale, -120 without audio); NaN when it can't be read.
     */
    fun incomingLevel(): Float = Float.NaN
}

internal sealed interface SipCallEvent {
    data object OutgoingProgress : SipCallEvent
    data object OutgoingRinging : SipCallEvent
    data class Connected(val codec: String?, val streamsRunning: Boolean) : SipCallEvent
    data class Error(val reason: String, val transportProblem: Boolean) : SipCallEvent
    /** The audio stream's numbers, sent just before [End] (or [Error]) once media ran. */
    data class Quality(val quality: CallQuality) : SipCallEvent

    /** [reason]: Linphone's reason's name, "IOError" when it ended the call because no audio came. */
    data class End(val reason: String? = null) : SipCallEvent
    data object Released : SipCallEvent
}

internal enum class SipRegistrationEvent { OK, FAILED, CLEARED }

internal interface SipCoreCallbacks {
    fun onCallStateChanged(call: SipCall, state: SipCallEvent)
    fun onAudioDevicesChanged()
    fun onRegistrationStateChanged(state: SipRegistrationEvent)
}

internal sealed interface InviteResult {
    data class Placed(val call: SipCall) : InviteResult
    data class Failed(val reason: String) : InviteResult
}

internal interface SipCore {
    val isStarted: Boolean
    fun start(): Boolean
    fun stop()
    fun applyRuntimeSettings()
    fun clearAccountsAndAuth()
    fun configureAccount(config: SipConfig, transport: String): SipAccount?
    fun hasValidAccount(account: SipAccount, config: SipConfig, transport: String): Boolean
    fun invite(account: SipAccount, config: SipConfig, extension: String, transport: String, callId: String): InviteResult
    fun setRegisterEnabled(account: SipAccount, enabled: Boolean): Boolean
    fun audioRoutes(currentCall: SipCall?): Pair<List<AudioRoute>, AudioRoute?>
    fun selectRoute(call: SipCall, routeId: String)
    fun preferBluetooth(call: SipCall)

    /** Linphone's playback gain (`Core.playbackGainDb`), in its own units ([LouderVoice.linphoneDb]). */
    fun setPlaybackGainDb(linphoneDb: Float) {}
}

internal interface SipDriver {
    fun createCore(callbacks: SipCoreCallbacks): SipCore
}

private data class AndroidSipAccount(val raw: Account) : SipAccount

private data class AndroidSipCall(val raw: Call) : SipCall {
    override fun terminate() {
        raw.terminate()
    }

    override fun setMuted(muted: Boolean) {
        raw.microphoneMuted = muted
    }

    override fun setSpeakerMuted(muted: Boolean) {
        raw.speakerMuted = muted
    }

    override fun sendDtmf(digit: Char) {
        raw.sendDtmf(digit)
    }

    override fun incomingLevel(): Float = runCatching { raw.playVolume }.getOrDefault(Float.NaN)
}

private class AndroidLinphoneDriver(private val context: Context) : SipDriver {
    private val factory: Factory = Factory.instance()

    override fun createCore(callbacks: SipCoreCallbacks): SipCore {
        factory.loggingService.setLogLevel(if (BuildConfig.DEBUG) LogLevel.Warning else LogLevel.Error)
        factory.enableLogcatLogs(BuildConfig.DEBUG)
        val core = factory.createCoreWithConfig(memoryConfig(), context)
        val wrapped = AndroidLinphoneCore(factory, core, callbacks)
        wrapped.applyRuntimeSettings()
        core.addListener(wrapped.listener)
        return wrapped
    }

    /**
     * Linphone's settings in memory only, and none of its databases (as the
     * iPhone's memoryConfig()): Link keeps no chats, contacts or call logs in
     * Linphone. They would hold the one-time join URIs, and the call service
     * keeps the history.
     */
    private fun memoryConfig(): Config {
        val config = factory.createConfig(null)
        for (key in listOf("uri", "call_logs_db_uri", "friends_db_uri", "zrtp_secrets_db_uri")) {
            config.setString("storage", key, "null")
        }
        return config
    }
}

private class AndroidLinphoneCore(
    private val factory: Factory,
    private val core: Core,
    private val callbacks: SipCoreCallbacks,
) : SipCore {
    /** The audio stream's last numbers from onCallStatsUpdated, in case they are gone by End. */
    private var lastQuality: CallQuality? = null

    val listener = object : CoreListenerStub() {
        override fun onCallStateChanged(core: Core, call: Call, state: Call.State, message: String) {
            if (state == Call.State.OutgoingInit) lastQuality = null
            if (state == Call.State.End || state == Call.State.Error) {
                quality(call)?.let { callbacks.onCallStateChanged(AndroidSipCall(call), SipCallEvent.Quality(it)) }
                lastQuality = null
            }
            val event = when (state) {
                Call.State.OutgoingProgress -> SipCallEvent.OutgoingProgress
                Call.State.OutgoingRinging, Call.State.OutgoingEarlyMedia -> SipCallEvent.OutgoingRinging
                Call.State.Connected -> SipCallEvent.Connected(
                    codec = call.currentParams?.usedAudioPayloadType?.mimeType,
                    streamsRunning = false,
                )
                Call.State.StreamsRunning -> SipCallEvent.Connected(
                    codec = call.currentParams?.usedAudioPayloadType?.mimeType,
                    streamsRunning = true,
                )
                Call.State.Error -> {
                    val reason = call.reason
                    val transportProblem = reason == Reason.IOError ||
                        reason == Reason.NoResponse ||
                        reason == Reason.ServerTimeout ||
                        reason == Reason.Unknown
                    SipCallEvent.Error(reason?.name ?: "error", transportProblem)
                }
                Call.State.End -> SipCallEvent.End(call.reason?.name)
                Call.State.Released -> SipCallEvent.Released
                else -> return
            }
            callbacks.onCallStateChanged(AndroidSipCall(call), event)
        }

        override fun onCallStatsUpdated(core: Core, call: Call, stats: CallStats) {
            // The stats object is only valid inside this callback: copy the numbers out.
            if (stats.type == StreamType.Audio) lastQuality = runCatching { snapshot(call, stats) }.getOrNull() ?: lastQuality
        }

        override fun onAudioDevicesListUpdated(core: Core) = callbacks.onAudioDevicesChanged()

        override fun onAudioDeviceChanged(core: Core, audioDevice: AudioDevice) = callbacks.onAudioDevicesChanged()

        override fun onAccountRegistrationStateChanged(core: Core, account: Account, state: RegistrationState, message: String) {
            when (state) {
                RegistrationState.Ok -> callbacks.onRegistrationStateChanged(SipRegistrationEvent.OK)
                RegistrationState.Failed -> callbacks.onRegistrationStateChanged(SipRegistrationEvent.FAILED)
                RegistrationState.Cleared -> callbacks.onRegistrationStateChanged(SipRegistrationEvent.CLEARED)
                else -> Unit
            }
        }
    }

    /** The audio numbers now, or the last ones seen; null when no audio ever ran. */
    private fun quality(call: Call): CallQuality? {
        val now = runCatching { call.audioStats?.let { snapshot(call, it) } }.getOrNull()
        val fresh = now?.takeIf { it.hadMedia() }
        return fresh ?: lastQuality?.let { last ->
            last.copy(durationS = runCatching { call.duration }.getOrNull() ?: last.durationS)
        }
    }

    private fun CallQuality.hadMedia(): Boolean = codec != null || latePackets > 0 || jitterBufferMs > 0f || roundTripDelayS > 0f

    private fun snapshot(call: Call, stats: CallStats): CallQuality {
        val pt = runCatching { call.currentParams?.usedAudioPayloadType }.getOrNull()
        return callQualityOf(stats, pt?.mimeType, pt?.clockRate, runCatching { call.duration }.getOrNull())
            .withPeaksFrom(lastQuality)
    }

    override val isStarted: Boolean get() = core.globalState == GlobalState.On

    override fun start(): Boolean {
        core.start()
        return core.globalState == GlobalState.On
    }

    override fun stop() {
        core.stop()
    }

    override fun applyRuntimeSettings() {
        core.config.setBool("audio", "android_disable_audio_focus_requests", true)
        core.config.setBool("app", "auto_start", false)
        core.config.setInt("sip", "use_ipv6", 0)
        core.isIpv6Enabled = false
        core.isVideoCaptureEnabled = false
        core.isVideoDisplayEnabled = false
        core.isNativeRingingEnabled = false
        core.isPushNotificationEnabled = false
        core.isKeepAliveEnabled = false
        LinkMedia.apply(object : MediaSettingsTarget {
            override fun setAudioDscp(dscp: Int) { core.audioDscp = dscp }
            override fun setSipDscp(dscp: Int) { core.sipDscp = dscp }
            override fun setAudioJittcompMs(ms: Int) { core.audioJittcomp = ms }
            override fun setAdaptiveJittcomp(enabled: Boolean) { core.isAudioAdaptiveJittcompEnabled = enabled }

            // Off: the platform AEC in MODE_IN_COMMUNICATION does this job (see LinkMedia.apply).
            override fun setEchoCancellation(enabled: Boolean) { core.isEchoCancellationEnabled = enabled }
        })
        core.useRfc2833ForDtmf = true
        core.useInfoForDtmf = false
        core.maxCalls = 1
        core.setUserAgent("Link-Android", BuildConfig.VERSION_NAME)
        val transports = factory.createTransports()
        transports.udpPort = LinphoneSipEngine.RANDOM_PORT
        transports.tcpPort = LinphoneSipEngine.RANDOM_PORT
        transports.tlsPort = 0
        transports.dtlsPort = 0
        core.setTransports(transports)
        configureCodecs()
    }

    override fun clearAccountsAndAuth() {
        core.clearAccounts()
        core.clearAllAuthInfo()
    }

    override fun configureAccount(config: SipConfig, transport: String): SipAccount? {
        val auth = factory.createAuthInfo(config.username, null, config.password, null, config.realm, null)
            ?: return null
        core.addAuthInfo(auth)
        val params = core.createAccountParams()
        val serverAddr = factory.createAddress("sip:${config.host}:${config.port};transport=$transport")
            ?: return null
        val identityAddr = factory.createAddress("sip:${config.username}@${config.host}")
            ?: return null
        if (params.setServerAddress(serverAddr) != 0) return null
        if (params.setIdentityAddress(identityAddr) != 0) return null
        params.isRegisterEnabled = false
        params.isPublishEnabled = false
        params.pushNotificationAllowed = false
        params.remotePushNotificationAllowed = false
        params.expires = 60
        val acc = core.createAccount(params)
        if (core.addAccount(acc) != 0) return null
        core.defaultAccount = acc
        return AndroidSipAccount(acc)
    }

    override fun hasValidAccount(account: SipAccount, config: SipConfig, transport: String): Boolean {
        if (core.globalState != GlobalState.On) return false
        if (core.isIpv6Enabled) return false
        val raw = (account as? AndroidSipAccount)?.raw ?: return false
        if (!matchesAccount(raw, config, transport)) return false
        val def = core.defaultAccount ?: return false
        if (!matchesAccount(def, config, transport)) return false
        if (core.accountList.none { matchesAccount(it, config, transport) }) return false
        return core.authInfoList.any {
            it.username == config.username && (it.realm == null || it.realm == config.realm)
        }
    }

    override fun invite(account: SipAccount, config: SipConfig, extension: String, transport: String, callId: String): InviteResult {
        val rawAccount = (account as? AndroidSipAccount)?.raw
            ?: return InviteResult.Failed("missing sip account")
        val address = factory.createAddress("sip:$extension@${config.host}:${config.port}")
            ?: return InviteResult.Failed("bad address")
        address.setTransport(if (transport == "udp") TransportType.Udp else TransportType.Tcp)
        val params = core.createCallParams(null)
            ?: return InviteResult.Failed("no call params")
        params.setVideoEnabled(false)
        params.setMediaEncryption(MediaEncryption.None)
        params.setAccount(rawAccount)
        // CallSessionParams stores Account as a weak_ptr; if the account was detached
        // by a core stop/restart, params.account returns null immediately. Refuse to
        // invite rather than letting liblinphone fall back to sip:linphone@<local-ip>.
        val bound = params.account
        val boundId = bound?.params?.identityAddress
        if (bound == null || boundId == null ||
            boundId.username != config.username ||
            !LinphoneSipEngine.hostMatches(boundId.domain, config.host)
        ) {
            return InviteResult.Failed("account not bound to call")
        }
        params.addCustomHeader("X-Link-Call-Id", callId)
        val placed = core.inviteAddressWithParams(address, params)
            ?: return InviteResult.Failed("invite refused")
        return InviteResult.Placed(AndroidSipCall(placed))
    }

    override fun setRegisterEnabled(account: SipAccount, enabled: Boolean): Boolean {
        val raw = (account as? AndroidSipAccount)?.raw ?: return false
        val params = raw.params.clone()
        params.isRegisterEnabled = enabled
        raw.setParams(params)
        return true
    }

    override fun audioRoutes(currentCall: SipCall?): Pair<List<AudioRoute>, AudioRoute?> {
        val routes = core.audioDevices
            .filter { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) }
            .mapNotNull { d -> routeType(d.type)?.let { AudioRoute(d.id, it, d.deviceName) } }
            .distinctBy { it.type to it.name }
        val rawCall = (currentCall as? AndroidSipCall)?.raw
        val current = rawCall?.outputAudioDevice?.let { d -> routes.firstOrNull { it.id == d.id } }
        return routes to current
    }

    override fun selectRoute(call: SipCall, routeId: String) {
        val rawCall = (call as? AndroidSipCall)?.raw ?: return
        val out = core.audioDevices.firstOrNull { it.id == routeId } ?: return
        rawCall.outputAudioDevice = out
        // Bluetooth and wired headsets carry their own microphone; otherwise the phone's.
        val input = core.audioDevices.firstOrNull {
            it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) && it.type == out.type && it.deviceName == out.deviceName
        } ?: core.audioDevices.firstOrNull {
            it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) && it.type == AudioDevice.Type.Microphone
        }
        if (input != null) rawCall.inputAudioDevice = input
    }

    /**
     * The receive side only: liblinphone's `set_playback_gain_db` sets the gain of the
     * audio stream's `volrecv` (and keeps the value for the call's next streams).
     */
    override fun setPlaybackGainDb(linphoneDb: Float) {
        core.playbackGainDb = linphoneDb
    }

    override fun preferBluetooth(call: SipCall) {
        val rawCall = (call as? AndroidSipCall)?.raw ?: return
        val bt = core.audioDevices.firstOrNull {
            it.type == AudioDevice.Type.Bluetooth && it.hasCapability(AudioDevice.Capabilities.CapabilityPlay)
        } ?: return
        if (rawCall.outputAudioDevice?.type != AudioDevice.Type.Bluetooth) selectRoute(call, bt.id)
    }

    /**
     * Opus (asking for in-band FEC), then G.722, then G.711 A-law; everything
     * else off ([LinkMedia.CODECS]). Opus's other fmtp parameters are kept.
     */
    private fun configureCodecs() {
        val all = core.audioPayloadTypes.toList()
        val ordered = LinkMedia.orderCodecs(all) { it.mimeType }
        all.forEach { it.enable(it in ordered) }
        ordered.firstOrNull { it.mimeType.equals("opus", ignoreCase = true) }?.let { opus ->
            val fmtp = LinkMedia.withInbandFec(opus.recvFmtp)
            if (fmtp != opus.recvFmtp) opus.recvFmtp = fmtp
        }
        core.setAudioPayloadTypes((ordered + all.filterNot { it in ordered }).toTypedArray())
    }

    private fun matchesAccount(acc: Account, config: SipConfig, transport: String): Boolean {
        val id = acc.params.identityAddress ?: return false
        if (id.username != config.username || !LinphoneSipEngine.hostMatches(id.domain, config.host)) return false
        val server = acc.params.serverAddress ?: return false
        if (!LinphoneSipEngine.hostMatches(server.domain, config.host)) return false
        val portOk = server.port == config.port || (config.port == LinphoneSipEngine.DEFAULT_SIP_PORT && server.port == 0)
        if (!portOk) return false
        val expectedTransport = if (transport == "udp") TransportType.Udp else TransportType.Tcp
        return server.transport == expectedTransport
    }

    private fun routeType(t: AudioDevice.Type): RouteType? = when (t) {
        AudioDevice.Type.Earpiece -> RouteType.EARPIECE
        AudioDevice.Type.Speaker -> RouteType.SPEAKER
        AudioDevice.Type.Bluetooth, AudioDevice.Type.HearingAid -> RouteType.BLUETOOTH
        AudioDevice.Type.Headset, AudioDevice.Type.Headphones, AudioDevice.Type.GenericUsb -> RouteType.WIRED
        else -> null
    }
}

/**
 * Linphone's audio [stats] in this phone's directions ([CallQuality]). The
 * RTCP-based numbers are named after the report they come from: the report this
 * phone sends carries its own measurement of what it receives (`sender…`), the
 * server's report what it measured on what this phone sends (`receiver…`).
 */
internal fun callQualityOf(stats: CallStats, codec: String?, clockRateHz: Int?, durationS: Int?): CallQuality = CallQuality(
    codec = codec,
    clockRateHz = clockRateHz,
    durationS = durationS,
    rxLossRate = stats.localLossRate,
    rxLateRate = stats.localLateRate,
    latePackets = stats.latePacketsCumulativeNumber,
    lostPackets = stats.rtpCumPacketLoss.toLong(),
    txLossRate = stats.receiverLossRate,
    rxJitterS = stats.senderInterarrivalJitter,
    txJitterS = stats.receiverInterarrivalJitter,
    jitterBufferMs = stats.jitterBufferSizeMs,
    roundTripDelayS = stats.roundTripDelay,
    rtpFecRepaired = stats.fecRepairedPacketsNumber,
)

/**
 * What Linphone's default configuration kept in the app's files folder before
 * the in-memory configuration ([LinphoneSipEngine]): `linphone.db` (chats,
 * conferences and call logs, with the one-time join URIs) and `zrtp-secrets.db`,
 * plus the older call log and friends databases that Linphone 5.5 would import
 * from. Nothing opens them any more, so they are deleted at app start, with
 * their SQLite side files. Absent files are fine; a failure is only skipped.
 */
object OldLinphoneFiles {
    val NAMES: List<String> = listOf("linphone.db", "zrtp-secrets.db", "call-history.db", "friends.db")
        .flatMap { db -> listOf(db, "$db-journal", "$db-wal", "$db-shm") }

    /** Deletes them from [filesDir] (`Context.filesDir`, Linphone's data path); returns how many there were. */
    fun remove(filesDir: File): Int = NAMES.count { name ->
        runCatching { File(filesDir, name).let { it.isFile && it.delete() } }.getOrDefault(false)
    }
}
