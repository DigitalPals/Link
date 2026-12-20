package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.net.Socket
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SignalStrength
import android.telephony.SmsManager
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import nl.digitalpals.link.gateway.Evidence
import nl.digitalpals.link.gateway.PixelCallDiagnostics
import nl.digitalpals.link.gateway.PixelMissedCalls
import nl.digitalpals.link.gateway.PixelClock
import nl.digitalpals.link.gateway.Pairing
import nl.digitalpals.link.gateway.contract.MANAGEMENT
import nl.digitalpals.link.gateway.contract.Management
import nl.digitalpals.link.gateway.Readiness
import nl.digitalpals.link.gateway.RemoteControl
import nl.digitalpals.link.gateway.SpamTry
import nl.digitalpals.link.gateway.VoiceCheck
import nl.digitalpals.link.gateway.contract.Battery
import nl.digitalpals.link.gateway.contract.CallReport
import nl.digitalpals.link.gateway.contract.Clock
import nl.digitalpals.link.gateway.contract.COMMAND_READ
import nl.digitalpals.link.gateway.contract.Command
import nl.digitalpals.link.gateway.contract.MissedCall
import nl.digitalpals.link.gateway.contract.CommandResult
import nl.digitalpals.link.gateway.contract.RECONNECT_READ
import nl.digitalpals.link.gateway.contract.Observation
import nl.digitalpals.link.gateway.contract.Radio
import nl.digitalpals.link.gateway.contract.REPORT_MILLIS
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.contract.ProtectedTexts
import nl.digitalpals.link.gateway.contract.SmsAccess
import nl.digitalpals.link.gateway.contract.pixelName

/** An active SIM by position and type only. The ID never leaves this Pixel or reaches a screen. */
internal class Choice(val subscription: Int, val slot: Int, val embedded: Boolean = false)

internal fun selection(saved: Int, active: List<Choice>?): Selection = when {
    active == null -> Selection.unverified
    active.isEmpty() -> Selection.missing
    active.count { it.subscription == saved } == 1 -> Selection.matched
    active.none { it.subscription == saved } -> Selection.changed
    else -> Selection.unverified
}

/**
 * Caches active SIM choices (subscription ID, slot index and embedded flag only) per application
 * context. Refreshed on Android's [SubscriptionManager.OnSubscriptionsChangedListener], on explicit
 * readiness checks, or after [REFRESH_MILLIS]; cleared immediately on permission loss.
 */
internal class SubscriptionCache(
    context: Context,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val query: (Context) -> List<Choice>? = ::queryActiveChoices,
) {
    private val app = context.applicationContext
    private val lock = Any()
    private val version = AtomicLong(0L)
    private var cached: List<Choice>? = null
    private var cachedVersion = -1L
    private var fetchedAt = 0L
    private var listenerState = ListenerState.UNREGISTERED

    private enum class ListenerState { UNREGISTERED, PENDING, REGISTERED, UNAVAILABLE }

    fun invalidate() {
        version.incrementAndGet()
    }

    fun clear() {
        version.incrementAndGet()
        synchronized(lock) {
            cached = null
            cachedVersion = -1L
        }
    }

    fun choices(): List<Choice>? {
        ensureListener()
        val now = clock()
        val currentVersion = version.get()
        synchronized(lock) {
            val current = cached
            if (current != null && cachedVersion == currentVersion) {
                // An empty list is usually a moment between two states (a radio restart, the modem coming
                // up): read again within seconds, as SystemSimSlots does, never kept for minutes.
                val maxAge = if (listenerState == ListenerState.REGISTERED && current.isNotEmpty()) REFRESH_MILLIS
                    else FALLBACK_BURST_MILLIS
                if (now - fetchedAt in 0 until maxAge) return current
            }
        }
        val queryVersion = version.get()
        val fresh = query(app)
        synchronized(lock) {
            if (fresh == null) {
                cached = null
                cachedVersion = -1L
            } else {
                cached = fresh
                cachedVersion = queryVersion
                fetchedAt = clock()
            }
        }
        return fresh
    }

    private fun ensureListener() {
        val registerNow: Boolean
        synchronized(lock) {
            if (listenerState != ListenerState.UNREGISTERED) return
            if (Looper.myLooper() != null) {
                listenerState = ListenerState.PENDING
                registerNow = true
            } else {
                val main = Looper.getMainLooper()
                if (main == null) {
                    listenerState = ListenerState.UNAVAILABLE
                    return
                }
                listenerState = ListenerState.PENDING
                Handler(main).post(::registerOnLooper)
                registerNow = false
            }
        }
        if (registerNow) registerOnLooper()
    }

    private fun registerOnLooper() {
        val subs = app.getSystemService(SubscriptionManager::class.java)
        if (subs == null) {
            synchronized(lock) { listenerState = ListenerState.UNAVAILABLE }
            return
        }
        val registered = try {
            val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() {
                    version.incrementAndGet()
                }
            }
            subs.addOnSubscriptionsChangedListener(Runnable::run, listener)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
        synchronized(lock) {
            listenerState = if (registered) ListenerState.REGISTERED else ListenerState.UNREGISTERED
        }
    }

    companion object {
        const val REFRESH_MILLIS = 5 * 60_000L
        const val FALLBACK_BURST_MILLIS = 2_000L
        private val caches = WeakHashMap<Context, SubscriptionCache>()

        internal fun queryActiveChoices(app: Context): List<Choice>? = try {
            app.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList?.map {
                Choice(it.subscriptionId, it.simSlotIndex, it.isEmbedded)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        fun forContext(context: Context): SubscriptionCache {
            val app = context.applicationContext
            return synchronized(caches) { caches.getOrPut(app) { SubscriptionCache(app) } }
        }
    }
}

/** This process's clock for reports: it counts from the first use, through deep sleep and without. */
internal val processClock by lazy { PixelClock(SystemClock::elapsedRealtime, SystemClock::uptimeMillis) }

/** Each operation must check live, selected-subscription evidence afresh.
 * No voice or messaging runtime is started by pairing. */
internal class PixelEvidence(
    private val context: Context,
    private val subscriptions: SubscriptionCache = SubscriptionCache.forContext(context),
    private val localNetwork: LocalNetworkMonitor = LocalNetworkMonitor(context),
    /** Battery care, which owns the charge limit. None in tests that don't need it. */
    private val care: BatteryCare? = null,
    /** Link's remote control. None for evidence that never polls: then no poll lists [COMMAND_READ]. */
    private val remote: RemoteControl? = null,
    private val checkVoice: (Int) -> VoiceCheck? = { null },
) : Evidence {
    /** The root helper ran at the last check, so Link may offer reconnect. Set by the loop. */
    @Volatile var reconnect = false

    var management: PixelManagement? = null
    var standby: Standby? = null

    override fun reads(): Set<String> = buildSet {
        if (remote != null) {
            add(COMMAND_READ)
            if (reconnect) add(RECONNECT_READ)
        }
        if (management != null) add(MANAGEMENT)
    }

    override fun management(wanted: Management) =
        management?.report(wanted, watchPower(battery(), paired = true), standby?.state == StandbyState.awake)

    override fun manage(wanted: Management, pair: Pairing) {
        management?.accept(wanted, pair)
    }

    override fun command(command: Command) {
        remote?.take(command)
    }

    override fun commandResult(): CommandResult? = remote?.result()

    override fun commandReported(id: String) {
        remote?.reported(id)
    }

    /** Unlocked once since the restart. A locked screen pauses nothing. */
    override fun unlocked() = Device.unlocked(context)

    private fun allowed(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun canRead() = allowed(Manifest.permission.READ_PHONE_STATE)

    fun invalidateSubscriptions() = subscriptions.invalidate()

    /** Telephony works before the first unlock, so calls can come back by themselves. */
    fun choices(): List<Choice>? {
        if (!canRead()) {
            subscriptions.clear()
            return null
        }
        return subscriptions.choices()
    }

    /** Home Wi-Fi: a non-VPN Wi-Fi network with a private IPv4 address. Never shown. */
    internal fun localWifi(): LocalWifi = localNetwork.revalidate()

    fun wifi(): Wifi = localWifi().wifi

    override fun localNetwork() = localWifi().connected

    override fun clock(): Clock = processClock.clock()

    override fun pendingCall(): CallReport? = PixelCallDiagnostics.peekForReport(SystemClock.elapsedRealtime())

    override fun acknowledgeCall(seq: Int) = PixelCallDiagnostics.acknowledge(seq)

    override fun clearCalls() {
        PixelCallDiagnostics.clear()
        PixelMissedCalls.clear()
    }

    override fun pendingMissed(): MissedCall? = PixelMissedCalls.peekForReport(SystemClock.elapsedRealtime())

    override fun acknowledgeMissed(seq: Int) = PixelMissedCalls.acknowledge(seq)

    override fun clearMissed() = PixelMissedCalls.clear()

    override fun takeSpam(): SpamTry? = SpamLabels.reports.take()

    override fun clearSpam() = SpamLabels.reports.clear()

    /** The name set in Android's About phone, else the model. Only a plain name qualifies. */
    override fun deviceName(): String? {
        val own = try { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) } catch (_: RuntimeException) { null }
        return pixelName(own) ?: pixelName(Build.MODEL)
    }

    /** This build's versionName ("0.9.4", "0.9.4-dev" for debug). PixelGateway sends it only when Link accepts its form. */
    override fun appVersion(): String? = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) { null }

    /** Android's sticky battery broadcast. Works before the first unlock. */
    private fun batteryIntent(): Intent? = try {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (_: RuntimeException) { null }

    /** Power, charge, level and temperature now; null when Android gives no usable reading. */
    fun battery(): BatteryReading? = BatteryReading.from(batteryIntent())

    /** Link's limit from a challenge: battery care keeps it and applies it now when it changed. */
    override fun chargeLimit(limit: Int) {
        care?.instruct(limit)
    }

    /** Android's battery health and cycle count, with battery care after its own check (due ones only). */
    override fun batteryState(): Battery? {
        val state = care?.check() ?: return null
        return batteryIntent()?.let { BatteryReport.from(it, state) }
    }

    private val powerWatch = BatteryWatch()

    /** The watch as the last check or battery broadcast left it. */
    val power: PowerWatch get() = powerWatch.now

    /** Heat, power loss and drain, from this reading and the ones before it (null: none this time). */
    fun watchPower(reading: BatteryReading?, paired: Boolean): PowerWatch =
        powerWatch.update(reading, paired, care?.state?.limit)

    override fun observation(continued: Boolean): Observation? = batteryIntent()?.let { observation(continued, it) }

    internal fun observation(continued: Boolean, battery: Intent): Observation? {
        if (!unlocked()) return null
        val reading = BatteryReading.from(battery) ?: return null
        // Discharging on the charger while battery care holds the charge is reported as paused.
        val charge = reportedCharge(reading, care?.state?.limit) ?: return null
        val log = SmsRuntime.health(context).snapshot()
        val exchanged = log.lastExchanged != null && log.failingSince == null &&
            SystemClock.elapsedRealtime() - log.lastExchanged in 0 until REPORT_MILLIS
        return Observation(charge, reading.percent, reading.deciC, exchanged, log.saveFailedAt == null, continued)
    }

    override fun bind(socket: Socket) {
        val before = localWifi()
        check(before.connected)
        val target = checkNotNull(before.network)
        target.bindSocket(socket)
        val after = localWifi()
        check(after.connected && after.network == target)
    }

    private fun probe(action: () -> Signal) = try {
        action()
    } catch (_: SecurityException) {
        Signal.needs_permission
    } catch (_: RuntimeException) {
        Signal.unknown
    }

    // Register for just the initial current service state. Never keep a cached
    // "in service" callback across polls. This runs on the pairing worker.
    private fun service(subscription: Int): Signal {
        val phone = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subscription)
            ?: return Signal.unknown
        val received = CountDownLatch(1)
        val listener = object : TelephonyCallback(), TelephonyCallback.ServiceStateListener {
            @Volatile var result = Signal.unknown
            override fun onServiceStateChanged(state: ServiceState) {
                result = if (state.state == ServiceState.STATE_IN_SERVICE) Signal.ready else Signal.unavailable
                received.countDown()
            }
        }
        phone.registerTelephonyCallback(TelephonyManager.INCLUDE_LOCATION_DATA_NONE, Runnable::run, listener)
        return try {
            if (received.await(1, TimeUnit.SECONDS)) listener.result else Signal.unknown
        } finally {
            phone.unregisterTelephonyCallback(listener)
        }
    }

    override fun selection(subscription: Int) = selection(subscription, choices())

    /**
     * The selected subscription's reception now: one listener for Android's current service state,
     * signal and network kind, without location data, gone again within a second. Never kept across
     * polls. Needs no permission beyond the phone state this app already reads.
     */
    override fun radio(subscription: Int): Radio? {
        if (!canRead()) return null
        val phone = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subscription) ?: return null
        val received = CountDownLatch(3)
        val service = AtomicReference<ServiceState?>()
        val signal = AtomicReference<SignalStrength?>()
        val display = AtomicReference<TelephonyDisplayInfo?>()
        fun <T> first(into: AtomicReference<T?>, value: T) { if (into.compareAndSet(null, value)) received.countDown() }
        val listener = object : TelephonyCallback(), TelephonyCallback.ServiceStateListener,
            TelephonyCallback.SignalStrengthsListener, TelephonyCallback.DisplayInfoListener {
            override fun onServiceStateChanged(state: ServiceState) = first(service, state)
            override fun onSignalStrengthsChanged(strength: SignalStrength) = first(signal, strength)
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) = first(display, info)
        }
        phone.registerTelephonyCallback(TelephonyManager.INCLUDE_LOCATION_DATA_NONE, Runnable::run, listener)
        try {
            received.await(1, TimeUnit.SECONDS)
        } finally {
            phone.unregisterTelephonyCallback(listener)
        }
        // No service state in time: no sample this time, rather than one that reads as no service.
        val state = service.get() ?: return null
        val strength = signal.get()
        val info = display.get()
        val voice = try { phone.voiceNetworkType } catch (_: SecurityException) { TelephonyManager.NETWORK_TYPE_UNKNOWN }
        val cells = strength?.cellSignalStrengths.orEmpty()
        return RadioReading(
            state = state.state,
            roaming = state.roaming,
            level = strength?.level,
            networkType = info?.networkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN,
            overrideType = info?.overrideNetworkType ?: TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE,
            voiceType = voice,
            lte = cells.filterIsInstance<CellSignalStrengthLte>().firstOrNull()?.let { CellSignal(it.rsrp, it.rsrq, it.rssnr) },
            nr = cells.filterIsInstance<CellSignalStrengthNr>().firstOrNull()?.let { CellSignal(it.ssRsrp, it.ssRsrq, it.ssSinr) },
        ).radio()
    }

    @Suppress("DEPRECATION") // The selected-subscription query also runs on Android 14.
    fun smsAccess(subscription: Int): SmsAccess {
        val send = allowed(Manifest.permission.SEND_SMS)
        val receive = allowed(Manifest.permission.RECEIVE_SMS)
        val native = probe {
            val telephony = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subscription)
            when {
                !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING) -> Signal.unavailable
                telephony == null -> Signal.unknown
                !telephony.isSmsCapable -> Signal.unavailable
                context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(subscription)
                    ?.subscriptionId != subscription -> Signal.unavailable
                else -> Signal.ready
            }
        }
        // Ordinary SMS grants say nothing about Android's filtering of
        // protected notifications. Do not request privileged access.
        return SmsAccess(unlocked(), send, receive, native, ProtectedTexts.unknown)
    }

    /** Before the first unlock: the SIM and mobile service as usual, texts `needs_unlock`. */
    override fun sampleSms(subscription: Int): Readiness {
        // Texts wait for the first unlock whatever else is missing.
        if (!canRead()) return Readiness(network = Signal.needs_permission,
            sms = if (unlocked()) Signal.needs_permission else Signal.needs_unlock)
        val match = selection(subscription)
        if (match != Selection.matched) return Readiness(match)
        val network = probe { service(subscription) }
        val access = smsAccess(subscription)
        val sms = if (access.signal() == Signal.ready && SmsRuntime.failed) Signal.unavailable else access.signal()
        return Readiness(match, network, sms = sms, protectedTexts = access.protectedTexts)
    }

    override fun sample(subscription: Int): Readiness {
        val mobile = sampleSms(subscription)
        if (mobile.selection != Selection.matched) return mobile
        val check = try { checkVoice(subscription) } catch (_: RuntimeException) { null }
        return if (check == null) mobile else mobile.withVoice(check)
    }
}
