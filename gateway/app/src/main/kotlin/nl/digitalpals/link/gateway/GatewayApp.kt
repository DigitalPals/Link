// Rewritten by DigitalPals for Link Gateway, 2026-12-20. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package nl.digitalpals.link.gateway

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import io.github.sparkcyf.voicesipagent.gateway.CallBridge
import io.github.sparkcyf.voicesipagent.pjsua2.PjsipEndpoint
import io.github.sparkcyf.voicesipagent.pjsua2.TlsCertificates
import io.github.sparkcyf.voicesipagent.privileged.*
import io.github.sparkcyf.voicesipagent.telephony.*
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.InetAddress
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import nl.digitalpals.link.gateway.contract.*
import nl.digitalpals.link.gateway.pairing.Helper
import nl.digitalpals.link.gateway.pairing.Prepared
import nl.digitalpals.link.gateway.pairing.SettingsAccess
import nl.digitalpals.link.gateway.pairing.SimPin
import nl.digitalpals.link.gateway.pairing.SpamListener
import nl.digitalpals.link.gateway.pairing.TetherAnswer
import nl.digitalpals.link.gateway.pairing.TetherReading
import nl.digitalpals.link.gateway.pairing.Upstream
import nl.digitalpals.link.gateway.pairing.UsbRootAccess
import nl.digitalpals.link.gateway.pairing.VoiceOwner
import nl.digitalpals.link.gateway.pairing.savedPairedSubscription

/** A single owner across Activity recreation. No automatic permission, role, SIM or audio-method
 * changes. Only the root helper, with the owner's root consent, sets up call control (the app op
 * and Telecom companion entry) and never the default dialer. */
class GatewayApp : Application(), VoiceOwner {
    // Even direct-boot services start after the Application is constructed.
    init { DialingProfile.install(BuildConfig.DIALING_PROFILE) }

    override fun onCreate() {
        super.onCreate()
        // Before any call: the last unforwarded calls come first in the diagnostic log.
        PixelMissedCalls.start(AndroidMissedLines(this))
        // The paired SIM from local storage before the first check, which may wait on Link or never run (a
        // process Telecom started for a call): a call on it that ends meanwhile is still told. Off the main
        // thread, as reading the pairing may decrypt.
        cleanup.execute { runCatching { seedPaired(savedPairedSubscription(this)) } }
    }

    /** Free-form call lines, numbers redacted, exception texts included: logcat only, never the diagnostic log. */
    private fun callLog(line: String) {
        runCatching { Log.i(PixelCallDiagnostics.LOG_TAG, line) }
    }

    /**
     * What became of incoming calls Link didn't take, for [pairing] ([PixelMissedCalls.pairing] when made):
     * a call that ends after that pairing was forgotten never reaches the next one's queue. Fixed words only.
     */
    private fun incomingCalls(pairing: Long) = object : IncomingCalls {
        // Fixed notes also go to the diagnostic log, as the missed-call lines do; nothing else from a call does.
        override fun note(line: String) {
            callLog(line)
            if (callNote(line)) DiagnosticLog.add(line)
        }

        override fun unforwarded(end: MissedEnd, reason: Unforwarded, ringMs: Long, endedElapsedMs: Long) {
            PixelMissedCalls.record(end, reason, ringMs, endedElapsedMs, pairing = pairing)
            runCatching { Log.i(PixelCallDiagnostics.LOG_TAG, "call unforwarded end=${end.name} reason=${reason.name} ringMs=$ringMs") }
        }

        // A call waits for calling: poll Link now rather than at the next interval.
        override fun waiting() {
            onReadyChange?.invoke()
        }
    }

    /** The SIM and pairing [CellularEndpoint.paired] was last set for. */
    private var pairedFor: Pair<Int, Long>? = null
    /** A check has told the paired SIM: from then on only checks do, never the seed read at start. */
    private var checked = false

    /** Independent of the call side: set while a confirmed pairing exists, so its calls are still told. */
    @Synchronized override fun paired(subscription: Int?) {
        checked = true
        setPaired(subscription)
    }

    /** At start, from local storage: a confirmed pairing's SIM, unless a check already told it (or none). */
    @Synchronized private fun seedPaired(subscription: Int?) {
        if (!checked && subscription != null) setPaired(subscription)
    }

    private fun setPaired(subscription: Int?) {
        val pairing = PixelMissedCalls.pairing()
        val next = subscription?.let { it to pairing }
        if (next == pairedFor) return
        pairedFor = next
        CellularEndpoint.paired = subscription?.let { PairedSim(this, it, sims, incomingCalls(pairing)) }
    }

    private val helper by lazy {
        HelperConnection(this) { Log.i(TAG, it) }.apply {
            onConnected = { supervisor.current?.onHelperConnected() }
        }
    }
    private val sims by lazy { SystemSimSlots(this) }
    private val retry = VoiceRecovery(SystemClock::elapsedRealtime)
    @Volatile private var releasing: java.util.concurrent.CompletableFuture<Unit>? = null
    private val mediaNotifications = Executors.newSingleThreadExecutor()
    private val cleanup = Executors.newSingleThreadExecutor()
    @Volatile private var onReadyChange: (() -> Unit)? = null
    private val supervisor: VoiceSupervisor<Runtime> = VoiceSupervisor(
        recovery = retry,
        releasing = { releasing?.isDone == false },
        admits = { helper.admits(it) },
        onWake = { onReadyChange?.invoke() },
        create = { session, gateway -> Runtime(session, gateway) },
    )

    private inner class Runtime(
        override val session: VoiceSession,
        override val gateway: PixelGateway,
    ) : VoiceRuntime {
        private val ip = InetAddress.getByAddress(session.server.split('.').map { it.toInt().toByte() }.toByteArray())
        val sip = linkVoice(ip as Inet4Address, session.profile.account, session.profile.password,
            TlsCertificates.pem(session.certificate))
        @Volatile var method: Int? = null
        @Volatile private var lastCheck = VoiceCheck(Signal.unknown)
        @Volatile private var notifiedHelper = false
        private val hasAudio get() = lastCheck.audio == Signal.ready
        private val hasControl get() = lastCheck.control == true
        @Volatile private var sipActive = false
        val cell = CellularEndpoint(this@GatewayApp, CallAudioOpener(::open), ::callLog,
            sims = sims, subscription = session.subscription,
            admitted = { gateway.stillAdmitted(session) && available() },
            // A waiting call is looked at again on the main thread: no binder call to the helper there.
            admissible = { gateway.stillAdmitted(session) && available(ping = false) },
            calls = incomingCalls(PixelMissedCalls.pairing()))
        val bridge: CallBridge = digitalBridge(cell, sip, DigitalPolicy(
            ready = { gateway.canCall(session) && available() },
            elapsed = SystemClock::elapsedRealtime,
            awake = SystemClock::uptimeMillis,
            elapsedNanos = SystemClock::elapsedRealtimeNanos,
            onMediaReady = { dialog ->
                mediaNotifications.execute { runCatching { gateway.reportMediaReady(session, dialog) } }
            },
            onCallFinished = { timing ->
                PixelCallDiagnostics.record(timing)
                Log.i(PixelCallDiagnostics.LOG_TAG, timing.toLogLine())
            },
        ), log = ::callLog)

        override fun inCall() = cell.hasCalls || bridge.session != null

        /**
         * The one incoming call this runtime took over that rings now. Its label is keyed by the Telecom call,
         * not the offer: a call offered again (a new leg, perhaps by the next runtime) is still one call with
         * one label, named by the INVITE of its newest offer. Link is dialed for one offer at most, and none
         * follows it.
         */
        fun ringing(): RingingCall? {
            val ringing = cell.ringingInbound() ?: return null
            val call = WeakReference(ringing.call)
            val key = synchronized(CALL_KEYS_BY_CALL) {
                CALL_KEYS_BY_CALL.getOrPut(ringing.call) { CALL_KEYS.incrementAndGet() }
            }
            val since = ringing.sinceMillis.takeIf { it > 0 } ?: System.currentTimeMillis()
            // Retries only while the call is still on the Pixel: never at the cost of the next call.
            return RingingCall(key, since, onPixel = { call.get()?.let(CellularEndpoint::callOnPixel) == true }) {
                call.get()?.let(CellularEndpoint::newestOffer)?.let { offer ->
                    bridge.sipCallId(offer) ?: supervisor.current?.bridge?.sipCallId(offer)
                }
            }
        }

        override fun available() = available(ping = true)

        /** [ping]: also ask the helper's binder whether it still answers, a call into another process. */
        fun available(ping: Boolean) = supervisor.isCurrent(this) && helper.authorized() && sip.registered() &&
            hasControl && hasAudio &&
            helper.service?.let { !ping || it.asBinder()?.pingBinder() == true } == true && account(session.subscription)

        override fun sipStarted() = sipActive

        override fun sipRegistered() = sip.registered()

        override fun control() = hasControl

        override fun audioReady() = hasAudio

        override fun helperError() = helper.state == HelperConnection.State.ERROR

        override fun waitingForHelper() = helper.waitingForHelper()

        override fun refreshHelper() = helper.refresh()

        override fun startSip() {
            sipActive = true
            sip.start()
        }

        override fun setCellReadiness(ready: Boolean) = cell.setReadiness(ready, "calling")

        fun preflight(): VoiceCheck {
            val result = try { inspectVoice() } catch (_: Exception) { VoiceCheck(Signal.unavailable) }
            lastCheck = result
            return result
        }

        private fun inspectVoice(): VoiceCheck {
            val svc = helper.service ?: return VoiceCheck(when (helper.state) {
                HelperConnection.State.PERMISSION_REQUIRED, HelperConnection.State.PERMISSION_DENIED -> Signal.needs_permission
                else -> Signal.unavailable
            })
            check(helper.authorized() && helper.verified(svc))
            var health = svc.voiceHealth(packageName)
            // Root only, with consent: put back call control a restart or Telecom cleared.
            val missing = !health.getBoolean(HealthKeys.MANAGE_ONGOING_CALLS) || !health.getBoolean(HealthKeys.COMPANION_OVERRIDE)
            if (helper.ensureCallAccess(svc, packageName, missing, inCall()) != null) health = svc.voiceHealth(packageName)
            val chosen = when {
                health.getBoolean(HealthKeys.REDIRECT_AUDIO) -> AudioMethod.OFFICIAL
                health.getBoolean(HealthKeys.DIRECT_AUDIO) -> AudioMethod.LEGACY
                else -> null
            }
            if (method == null) method = chosen
            val supported = when (method) {
                AudioMethod.OFFICIAL -> health.getBoolean(HealthKeys.REDIRECT_AUDIO)
                AudioMethod.LEGACY -> health.getBoolean(HealthKeys.DIRECT_AUDIO)
                else -> false
            }
            val access = health.getBoolean(HealthKeys.MANAGE_ONGOING_CALLS) &&
                health.getBoolean(HealthKeys.COMPANION_OVERRIDE) &&
                runCatching { account(session.subscription) }.getOrDefault(false)
            return VoiceCheck(Signal.ready, supported, control = access, registered = sip.registered())
        }

        private fun open(lost: (String) -> Unit): CallAudioHandle {
            check(supervisor.isCurrent(this) && hasControl && account(session.subscription))
            val audio = checkNotNull(getSystemService(AudioManager::class.java))
            if (audio.mode != AudioManager.MODE_IN_CALL) throw AudioModePending()
            val svc = checkNotNull(helper.service)
            check(helper.authorized() && helper.verified(svc))
            val format = DigitalAudio.format
            // A private diagnostic flag, sampled once outside the audio callbacks.
            val bypass = runCatching {
                createDeviceProtectedStorageContext().filesDir.resolve("bypass-gain").isFile
            }.getOrDefault(false)
            if (bypass) Log.i(TAG, "Incoming gain bypassed")
            val fd = svc.openCallAudio(checkNotNull(method), format.sampleRate)
            val power = CallPower(this@GatewayApp)
            val pcm = try {
                PcmSocketPort(
                    pfd = fd,
                    boost = !bypass,
                    format = format,
                    injected = {
                        power.renew()
                        svc.injectedFrames()
                    },
                    onClosed = {
                        power.close()
                        lost("audio unavailable")
                    },
                    timing = {
                        runCatching { CallAudioStatus.fromBundle(svc.callAudioStatus()).toPortDiagnostics() }.getOrNull()
                    },
                ).also { it.start() }
            } catch (e: Throwable) {
                power.close()
                fd.close()
                throw e
            }
            return object : CallAudioHandle {
                override val port = pcm
                override fun close() {
                    power.close()
                    port.close()
                }
            }
        }

        fun onHelperConnected() {
            if (supervisor.isCurrent(this) && !notifiedHelper) {
                notifiedHelper = true
                onReadyChange?.invoke()
            }
        }

        override fun start() {
            helper.start(session.rootAudio)
            bridge.start()
            bridge.addListener { active ->
                if (active.endedAtMs != null && !inCall()) cleanup.execute {
                    supervisor.onCallEnded(this)
                }
            }
            cell.onCallsChanged = { calls ->
                if (!inCall()) cleanup.execute { supervisor.onCallEnded(this) }
                // Google Phone may have shown its spam label before the call reached this Gateway.
                if (calls.incoming) SpamListener.ringing()
            }
            sip.addStatusListener { _, status ->
                if (status.ready || status.detail != "registering") cleanup.execute {
                    supervisor.onSipStatus(this, status.ready, status.detail)
                }
            }
        }

        override fun stop() {
            gateway.dropVoice(session)
            cell.onCallsChanged = null
            bridge.stop()
            cell.close()
            try {
                if (sipActive) {
                    sip.stop()
                    releasing = PjsipEndpoint.stopLibrary()
                    releasing?.get(6, TimeUnit.SECONDS)
                }
            } finally { helper.stop() }
        }
    }

    private fun account(subscription: Int): Boolean =
        checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED &&
            sims.active().singleOrNull { it.subId == subscription }?.account != null

    override fun checkVoice(subscription: Int): VoiceCheck? =
        supervisor.current?.takeIf { it.session.subscription == subscription }?.preflight()

    override fun inCall() = supervisor.inCall()

    override fun ringingCall(): RingingCall? = supervisor.current?.ringing()

    /** The helper as the connection manager reads it. Starts nothing. */
    override fun helper(rootAllowed: Boolean): Helper = when (helper.status(rootAllowed)) {
        HelperConnection.Status.RUNNING -> Helper.running
        HelperConnection.Status.ROOT_RUNNING -> Helper.rootRunning
        HelperConnection.Status.ROOT_READY -> Helper.rootReady
        HelperConnection.Status.STARTING -> Helper.starting
        HelperConnection.Status.NOT_RUNNING -> Helper.notRunning
        HelperConnection.Status.NEEDS_OK -> Helper.needsOk
        HelperConnection.Status.REFUSED -> Helper.refused
        HelperConnection.Status.NOT_RESPONDING -> Helper.notResponding
        HelperConnection.Status.ROOT_FAILED -> Helper.rootFailed
    }

    override fun rootHelper() = helper.rootNeeded()

    /** Whether the default phone app stayed the same the last time root set call control. */
    @Volatile private var dialerKept: Boolean? = null
    /** The root consent setup started the helper with, so a changed choice starts it again. */
    private var preparedRoot: Boolean? = null

    @Synchronized override fun prepare(rootAllowed: Boolean): Prepared {
        // A running call session owns the helper and sets call control itself.
        if (supervisor.current == null) {
            if (preparedRoot != null && preparedRoot != rootAllowed) helper.stop()
            preparedRoot = rootAllowed
            helper.start(rootAllowed)
        }
        val svc = helper.service ?: return Prepared()
        if (helper.mode != HelperConnection.Mode.ROOT || !helper.authorized() || !helper.verified(svc)) return Prepared()
        return try {
            var health = svc.voiceHealth(packageName)
            val missing = !health.getBoolean(HealthKeys.MANAGE_ONGOING_CALLS) || !health.getBoolean(HealthKeys.COMPANION_OVERRIDE)
            helper.ensureCallAccess(svc, packageName, missing, inCall())?.let {
                dialerKept = it.dialerKept
                health = svc.voiceHealth(packageName)
            }
            Prepared(health.getBoolean(HealthKeys.MANAGE_ONGOING_CALLS) && health.getBoolean(HealthKeys.COMPANION_OVERRIDE), dialerKept)
        } catch (_: Exception) {
            Prepared()
        }
    }

    override fun simPin(subscription: Int) = when (helper.simLock(subscription)) {
        SimLock.ON -> SimPin.on
        SimLock.OFF -> SimPin.off
        else -> SimPin.notChecked
    }

    override val settingsAccess: SettingsAccess by lazy {
        object : SettingsAccess {
            private val bridge = PixelSettingsBridge(this@GatewayApp)
            override fun open(retry: Boolean) = bridge.open(retry)
            override fun read(field: String) = bridge.read(field)
            override fun write(field: String, value: Int) = bridge.write(field, value)
            override fun close() = bridge.close()
        }
    }

    override val usbAccess: UsbRootAccess by lazy {
        object : UsbRootAccess {
            private val bridge = UsbTetherBridge(this@GatewayApp)
            override fun open(retry: Boolean) = bridge.open(retry)
            override fun read(): TetherReading? = bridge.status()?.takeIf { it.read }?.let {
                TetherReading(it.tethered, it.iface, it.address, when (it.upstream) {
                    UsbTetherStatus.UPSTREAM_CELLULAR -> Upstream.cellular
                    UsbTetherStatus.UPSTREAM_WIFI -> Upstream.wifi
                    UsbTetherStatus.UPSTREAM_NONE -> Upstream.none
                    else -> Upstream.unknown
                })
            }
            override fun start() = TetherAnswer.of(bridge.start())
            override fun stop() = TetherAnswer.of(bridge.stop())
            override fun reboot() = bridge.reboot()
            override fun close() = bridge.close()
        }
    }

    override fun chargeLevels() = helper.chargeLevels()

    override fun setChargeLevels(stop: Int, start: Int) = helper.setChargeLevels(stop, start)

    override fun rootRunning() = helper.rootRunning()

    override fun reconnectMobileNetwork() = helper.reconnectMobileNetwork()

    override fun rootAvailable() = helper.rootAvailable()

    override fun allowHelper(rootAllowed: Boolean) = helper.requestAccess(rootAllowed)

    override fun rootConsent(allowed: Boolean) = helper.rootConsent(allowed)

    override fun watch(onReadyChange: (() -> Unit)?) {
        this.onReadyChange = onReadyChange
    }

    override fun refreshSubscriptions() = sims.refresh()

    override fun update(session: VoiceSession?, gateway: PixelGateway) =
        update(session, gateway, forceStop = false)

    override fun update(session: VoiceSession?, gateway: PixelGateway, forceStop: Boolean) =
        supervisor.update(session, gateway, forceStop)

    override fun onLocalNetworkRestored() = supervisor.onLocalNetworkRestored()

    private companion object {
        const val TAG = "LinkHelper"
        /** Process-wide, so no two calls ever share a spam label key. */
        val CALL_KEYS = AtomicLong()
        /** Opaque keys for spam labels by Telecom call, across runtimes, so no label holds on to a call. */
        val CALL_KEYS_BY_CALL = WeakHashMap<Any, Long>()
    }
}

/** The last unforwarded calls, device-protected so they survive a restart before the first unlock. Fixed words only. */
private class AndroidMissedLines(context: Context) : MissedLines {
    private val prefs = (if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext())
        .getSharedPreferences("missed", Context.MODE_PRIVATE)

    override fun read(): String? = prefs.getString(LINES, null)

    // Written from the main thread: apply() never waits for the disk.
    override fun write(text: String) = prefs.edit().putString(LINES, text).apply()

    private companion object {
        const val LINES = "lines"
    }
}
