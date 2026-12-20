package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateRules
import nl.digitalpals.link.gateway.UpdateState
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.NO_CHARGE_LIMIT
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Service
import nl.digitalpals.link.gateway.contract.SettingState
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.contract.validCareLimit
import nl.digitalpals.link.gateway.whombat.ActionCompletion
import nl.digitalpals.link.gateway.whombat.ActionEnd
import nl.digitalpals.link.gateway.whombat.ActionKind
import nl.digitalpals.link.gateway.whombat.ActionOutcome
import nl.digitalpals.link.gateway.whombat.ActionStart
import nl.digitalpals.link.gateway.whombat.AudioState
import nl.digitalpals.link.gateway.whombat.Clamp
import nl.digitalpals.link.gateway.whombat.DeviceSwitches
import nl.digitalpals.link.gateway.whombat.GatewayInfo
import nl.digitalpals.link.gateway.whombat.GatewayUpdate
import nl.digitalpals.link.gateway.whombat.LineState
import nl.digitalpals.link.gateway.whombat.LinkState
import nl.digitalpals.link.gateway.whombat.PhoneGuard
import nl.digitalpals.link.gateway.whombat.Plugged
import nl.digitalpals.link.gateway.whombat.RadioService
import nl.digitalpals.link.gateway.whombat.Readings
import nl.digitalpals.link.gateway.whombat.RouteState
import nl.digitalpals.link.gateway.whombat.ServerState
import nl.digitalpals.link.gateway.whombat.SwitchState
import nl.digitalpals.link.gateway.whombat.SystemUpdate
import nl.digitalpals.link.gateway.whombat.Tether
import nl.digitalpals.link.gateway.whombat.TetherState
import nl.digitalpals.link.gateway.contract.Radio as LinkRadio
import nl.digitalpals.link.gateway.contract.Rat as LinkRat
import nl.digitalpals.link.gateway.whombat.Action as BoxAction
import nl.digitalpals.link.gateway.whombat.Battery as BoxBattery
import nl.digitalpals.link.gateway.whombat.BatteryHealth as BoxHealth
import nl.digitalpals.link.gateway.whombat.Care as BoxCare
import nl.digitalpals.link.gateway.whombat.Charge as BoxCharge
import nl.digitalpals.link.gateway.whombat.Device as BoxDevice
import nl.digitalpals.link.gateway.whombat.Memory as BoxMemory
import nl.digitalpals.link.gateway.whombat.Radio as BoxRadio
import nl.digitalpals.link.gateway.whombat.Rat as BoxRat
import nl.digitalpals.link.gateway.whombat.Storage as BoxStorage
import nl.digitalpals.link.gateway.whombat.Upstream as BoxUpstream

/*
 * Whombat over USB, the phone side (WHOMBAT.md, Whombat's docs/link-gateway-protocol.md 2.7–2.10):
 * what the paired Whombat box reads of this Pixel and the seven fixed things it may ask. Real
 * readings and real actions only, independent of the Link server: no shell, no ADB, no command
 * or value from the box beyond the action's own fixed fields. Nothing here is reachable except
 * through the authenticated endpoint ([nl.digitalpals.link.gateway.whombat.WhombatEndpoint]).
 */

/**
 * One piece of maintenance at a time on this Pixel, whoever asked: Link's restart, reconnect and
 * update check, and every Whombat action. In memory, one per process.
 */
internal class MaintenanceSlot {
    enum class Holder { link, whombat }

    /** Proof of holding the slot: only its own token gives it back. */
    class Token internal constructor(val holder: Holder)

    private var token: Token? = null

    /** Takes the slot, or null while someone holds it. */
    @Synchronized fun take(holder: Holder): Token? {
        if (token != null) return null
        return Token(holder).also { token = it }
    }

    /** Gives the slot back; a token that no longer holds it changes nothing. */
    @Synchronized fun release(token: Token) {
        if (this.token === token) this.token = null
    }

    /** Who holds the slot now, or null. */
    @Synchronized fun holder(): Holder? = token?.holder

    companion object {
        /** The process's slot: the live loop and every listener share it. */
        val process = MaintenanceSlot()
    }
}

/** Runs a block later, on a thread of its own: never on the endpoint's connection or the main thread. */
internal fun interface Later {
    fun run(delayMillis: Long, block: () -> Unit)

    companion object {
        private fun thread(name: String) = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, name).apply { isDaemon = true }
        }
        private val work = thread("link-whombat")
        private val timers = thread("link-whombat-timer")

        /** The box's work: one action step or one radio sample at a time. */
        val whombat = Later { delay, block -> work.schedule({ runCatching(block) }, delay, TimeUnit.MILLISECONDS) }
        /** Deadlines only, so a stuck step still ends its action. */
        val timer = Later { delay, block -> timers.schedule({ runCatching(block) }, delay, TimeUnit.MILLISECONDS) }
    }
}

/** What the loop's last check with Link found: fixed states only. [at] on the elapsed-realtime clock. */
internal data class LinkSeen(
    val state: State,
    /** Link's switches for this pairing, as last told; null when never told. */
    val requested: Routes?,
    /** The routes that work now. */
    val eligible: Routes,
    val audio: Signal,
    val at: Long,
)

/** What only the live loop knows or does. Each method is quick and safe on any thread. */
internal interface WhombatLoop {
    /** The loop runs: its screen or its background service. */
    fun running(): Boolean
    /** Texts waiting for Link: false before the first unlock (nothing can move then), null when unreadable. */
    fun textsWaiting(): Boolean?
    fun link(): LinkSeen?
    /** This build's versionName. */
    fun versionName(): String?
    fun updateState(): UpdateState?
    /** Unlocked once since the restart. */
    fun unlocked(): Boolean
    /** Link's restart: routes off and calls started again in this process. [done] gets whether it ran. */
    fun restartCalls(canRun: () -> Boolean, done: (Boolean) -> Unit)
    /** Link's check_update: one check now, installing only when quiet. [done] runs once, on any thread. */
    fun checkUpdate(done: (CommandOutcome) -> Unit)
    /** The SIM registered afresh: check with Link again soon. */
    fun reconnected()
}

/**
 * The paired Whombat box's view of this Pixel and its fixed actions, for the USB listener's
 * [nl.digitalpals.link.gateway.whombat.WhombatUsbService]: [readings], [lineIdle] and [action] are
 * quick, read cached or local state only, never block on the network or a person and are safe on
 * the endpoint's connection threads. Each action's work runs after the reply on threads of its own.
 * Unknown fails closed: the line counts as busy, an upstream not read recently as unknown, a
 * missing permission or root as a refusal. Everything works before the first unlock, except what
 * needs credential-protected storage (the texts journal, the update download), which says so.
 */
internal class WhombatDevice(
    private val app: Context,
    private val voice: VoiceOwner?,
    private val usb: UsbControl,
    private val care: BatteryCare,
    private val management: PixelManagement,
    private val loop: WhombatLoop,
    /** One fresh sample of a subscription's reception (Link's own, [PixelEvidence.radio]); blocks up to a second. */
    private val radioSample: (Int) -> LinkRadio?,
    private val slot: MaintenanceSlot = MaintenanceSlot.process,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val wall: () -> Long = System::currentTimeMillis,
    private val later: Later = Later.whombat,
    private val timer: Later = Later.timer,
    private val generation: () -> Long? = { WhombatUsb.get(app).view().takeIf { it.on }?.generation },
    private val log: (String) -> Unit = { line ->
        DiagnosticLog.add(line)
        try { Log.i(TAG, line) } catch (_: RuntimeException) { /* JVM tests without Android's log */ }
    },
) {
    /** The guard the endpoint holds for the box: the same one Link's reconnect and Gateway's updates obey. */
    val guard: PhoneGuard get() = usb.phoneGuard

    // ---- Readings -----------------------------------------------------------------------------

    private class Sample(val subscription: Int, val radio: LinkRadio?, val at: Long)

    @Volatile private var sample: Sample? = null
    private val sampling = AtomicBoolean()

    /**
     * This Pixel now, for a status: each value clamped to its range, `unknown` where it can't be read
     * or isn't recent. Throws when Android gives no battery reading, release or patch level at all.
     */
    fun readings(): Readings {
        val now = clock()
        usb.freshen(TETHER_REFRESH_MILLIS)
        return Readings(
            uptimeS = Clamp.uptimeS(now),
            device = device(),
            gateway = GatewayInfo(version(loop.versionName()), gatewayUpdate(loop.updateState(), loop.link(), now, wall()),
                runCatching { voice?.rootRunning() == true }.getOrDefault(false)),
            battery = battery(batteryIntent(), care.state),
            memory = memory(),
            storage = storage(),
            radio = radio(now),
            tether = tether(usb.report, now),
            link = linkState(loop.link(), now, line()),
            switches = switches(management.switches()),
        )
    }

    /** Whether the line is idle: no call, nothing ringing, no texts waiting for Link. Unknown is busy. */
    fun lineIdle(): Boolean = line() == LineState.IDLE

    internal fun line(): LineState = try {
        when {
            voice?.inCall() == true -> LineState.CALL
            app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED -> LineState.UNKNOWN
            else -> {
                val telecom = app.getSystemService(TelecomManager::class.java)
                // Telecom counts any call, ringing ones too, on any SIM or app; the default SIM tells ringing apart.
                val ringing = app.getSystemService(TelephonyManager::class.java)?.callStateForSubscription ==
                    TelephonyManager.CALL_STATE_RINGING
                when {
                    telecom == null -> LineState.UNKNOWN
                    ringing -> LineState.RINGING
                    telecom.isInCall -> LineState.CALL
                    else -> when (loop.textsWaiting()) {
                        false -> LineState.IDLE
                        true -> LineState.TEXTING
                        null -> LineState.UNKNOWN
                    }
                }
            }
        }
    } catch (_: Exception) {
        LineState.UNKNOWN
    }

    private fun device() = BoxDevice(
        Clamp.model(Build.MODEL) ?: "Android",
        checkNotNull(Clamp.android(Build.VERSION.RELEASE)) { "no Android release" },
        checkNotNull(Clamp.patch(Build.VERSION.SECURITY_PATCH)) { "no security patch level" },
        // Android's system update state needs a privileged permission: never guessed.
        SystemUpdate.UNKNOWN,
    )

    private fun batteryIntent(): Intent? = try {
        app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (_: RuntimeException) { null }

    private fun memory(): BoxMemory {
        val info = ActivityManager.MemoryInfo()
        checkNotNull(app.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        return Clamp.memory(info.totalMem, info.availMem)
    }

    private fun storage(): BoxStorage {
        val stat = StatFs(Environment.getDataDirectory().path)
        return Clamp.storage(stat.totalBytes, stat.availableBytes)
    }

    /**
     * The data subscription's reception: service, kind and signal from a sample kept up to
     * [RADIO_MAX_AGE_MILLIS] and taken again in the background after [RADIO_REFRESH_MILLIS]; the
     * network's name, roaming and the mobile data switch read now.
     */
    private fun radio(now: Long): BoxRadio {
        val subscription = dataSubscription()
        val phone = subscription?.let { id ->
            runCatching { app.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id) }.getOrNull()
        }
        val kept = sample
        if (subscription != null && (kept == null || kept.subscription != subscription || now - kept.at !in 0 until RADIO_REFRESH_MILLIS)) {
            sampleRadio(subscription)
        }
        val fresh = sample?.takeIf { it.subscription == subscription && now - it.at in 0..RADIO_MAX_AGE_MILLIS }?.radio
        // Fail closed: mobile data counts as off when it can't be read.
        val mobileData = phone?.let {
            try { it.isDataEnabled } catch (_: SecurityException) { false } catch (_: RuntimeException) { false }
        } ?: false
        val roaming = fresh?.roaming ?: phone?.let { runCatching { it.isNetworkRoaming }.getOrNull() } ?: false
        val operator = phone?.let { runCatching { Clamp.operator(it.networkOperatorName) }.getOrNull() }
        return radio(fresh, operator, roaming, mobileData)
    }

    private fun sampleRadio(subscription: Int) {
        if (!sampling.compareAndSet(false, true)) return
        try {
            later.run(0) {
                try {
                    val radio = try { radioSample(subscription) } catch (_: Exception) { null }
                    sample = Sample(subscription, radio, clock())
                } finally {
                    sampling.set(false)
                }
            }
        } catch (_: Exception) {
            sampling.set(false)
        }
    }

    private fun dataSubscription(): Int? = try {
        SubscriptionManager.getDefaultDataSubscriptionId().takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
            ?: SubscriptionManager.getDefaultSubscriptionId().takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
    } catch (_: Exception) { null }

    // ---- Actions ------------------------------------------------------------------------------

    /**
     * This Pixel's own rules for [action] before anything starts. The endpoint has already checked
     * that the line is idle, that the guard allows it and that no other Whombat action runs. Every
     * accepted action runs after the reply, checks the line (and, when it cuts mobile data or the
     * USB link, the guard) again right before it acts, and ends with what really happened.
     */
    fun action(action: BoxAction): ActionStart {
        // One of Link's own commands runs now.
        if (slot.holder() != null) return ActionStart.Refuse(ActionOutcome.BUSY_ACTION)
        val refusal = try { refusal(action) } catch (_: Exception) { ActionOutcome.FAILED }
        if (refusal != null) return ActionStart.Refuse(refusal)
        val pairing = generation() ?: return ActionStart.Refuse(ActionOutcome.FAILED)
        return ActionStart.Accept { completion -> begin(action, pairing, completion) }
    }

    private fun refusal(action: BoxAction): ActionOutcome? = when (action) {
        BoxAction.GatewayRestart -> ActionOutcome.FAILED.takeUnless { loop.running() }
        BoxAction.PhoneReboot -> usbRefusal() ?: when {
            // Never a restart loop, and never on a battery that might not last.
            clock() < UsbTether.MIN_UPTIME_MILLIS -> ActionOutcome.FAILED
            lowBattery() -> ActionOutcome.FAILED
            else -> null
        }
        BoxAction.UpdateCheck -> when {
            loop.updateState()?.automatic != true -> ActionOutcome.UNSUPPORTED
            // The download and its marks live in credential-protected storage.
            !loop.unlocked() -> ActionOutcome.FAILED
            else -> null
        }
        is BoxAction.ChargeLimit -> when {
            !care.supported -> ActionOutcome.UNSUPPORTED
            !rootRunning() -> ActionOutcome.NO_ROOT
            else -> null
        }
        is BoxAction.Switches -> when (management.control()) {
            Control.allowed -> null
            Control.noRoot -> ActionOutcome.NO_ROOT
            Control.noConsent -> ActionOutcome.UNSUPPORTED
        }
        BoxAction.MobileReconnect -> ActionOutcome.NO_ROOT.takeUnless { rootRunning() }
        BoxAction.TetherRepair -> usbRefusal() ?: ActionOutcome.FAILED.takeIf { usb.report.host == false }
    }

    /** Restarts and repairs go through USB tethering's own root service, turned on by the owner. */
    private fun usbRefusal(): ActionOutcome? = when {
        !usb.enabled() -> ActionOutcome.UNSUPPORTED
        usb.report.phase == UsbPhase.needsRoot -> ActionOutcome.NO_ROOT
        else -> null
    }

    private fun rootRunning() = runCatching { voice?.rootRunning() == true }.getOrDefault(false)

    private fun lowBattery(): Boolean {
        val reading = BatteryReading.from(batteryIntent()) ?: return true
        return !reading.plugged && reading.percent < UsbTether.REBOOT_MIN_PERCENT
    }

    /** After the reply: takes the maintenance slot, runs the action and ends it once, slot given back. */
    private fun begin(action: BoxAction, pairing: Long, completion: ActionCompletion) {
        val kind = action.kind
        val token = slot.take(MaintenanceSlot.Holder.whombat)
        if (token == null) {
            // One of Link's commands started meanwhile.
            log("whombat: ${kind.wire} failed")
            completion.finish(ActionEnd.FAILED)
            return
        }
        val once = AtomicBoolean()
        val acceptedAt = clock()
        // The worker, main thread or root helper can still be queued when the timer fires.
        val canRun = {
            !once.get() && lineIdle() && generation() == pairing &&
                clock() - acceptedAt in 0 until deadline(kind) && !once.get()
        }
        val end: (ActionEnd) -> Unit = { result ->
            if (once.compareAndSet(false, true)) {
                slot.release(token)
                log("whombat: ${kind.wire} ${result.wire}")
                completion.finish(result)
            }
        }
        log("whombat: ${kind.wire} started")
        try {
            // A step that never answers still ends the action and frees the slot.
            timer.run(deadline(kind)) { end(ActionEnd.FAILED) }
            later.run(if (kind == ActionKind.PHONE_REBOOT) REBOOT_DELAY_MILLIS else 0L) {
                try { run(action, canRun, end) } catch (_: Exception) { end(ActionEnd.FAILED) }
            }
        } catch (_: Exception) {
            end(ActionEnd.FAILED)
        }
    }

    private fun run(action: BoxAction, canRun: () -> Boolean, end: (ActionEnd) -> Unit) {
        // Every action is idle-only: the line again, right before it acts.
        if (!canRun()) return end(ActionEnd.FAILED)
        when (action) {
            BoxAction.GatewayRestart -> loop.restartCalls(canRun) { ran -> end(if (ran) ActionEnd.DONE else ActionEnd.FAILED) }
            // USB tethering's own rules again (idle, guard, uptime, battery, root), under the maintenance reservation.
            BoxAction.PhoneReboot -> usb.reboot(canRun) { outcome -> end(rebootEnd(outcome)) }
            BoxAction.UpdateCheck -> loop.checkUpdate { outcome -> end(updateEnd(outcome)) }
            is BoxAction.ChargeLimit -> {
                val limit = if (action.care) checkNotNull(action.limitPercent) else NO_CHARGE_LIMIT
                val state = care.choose(limit)
                end(when {
                    state == CareState(if (action.care) Care.on else Care.off, action.limitPercent) -> ActionEnd.DONE
                    !rootRunning() -> ActionEnd.NO_ROOT
                    else -> ActionEnd.FAILED
                })
            }
            is BoxAction.Switches -> {
                val change = buildMap {
                    action.silent?.let { put(Profile.silent, it) }
                    action.reduceWakes?.let { put(Profile.screen, it) }
                    action.muteMedia?.let { put(Profile.media, it) }
                }
                management.choose(change) { result -> end(switchesEnd(result, change)) }
            }
            BoxAction.MobileReconnect -> {
                val owner = voice ?: return end(ActionEnd.NO_ROOT)
                // Null: the guard holds, or other maintenance runs. Airplane mode only when idle, checked once more.
                val result = usb.runMaintenance {
                    when {
                        !canRun() -> ActionEnd.FAILED
                        !owner.rootRunning() -> ActionEnd.NO_ROOT
                        owner.reconnectMobileNetwork() -> ActionEnd.DONE
                        else -> ActionEnd.FAILED
                    }
                } ?: ActionEnd.FAILED
                if (result == ActionEnd.DONE) runCatching { loop.reconnected() }
                end(result)
            }
            BoxAction.TetherRepair -> usb.repair(canRun) { outcome -> end(repairEnd(outcome)) }
        }
    }

    companion object {
        const val TAG = "LinkWhombat"
        /** A box asking for a status: the upstream is read again when the last read is this old. */
        const val TETHER_REFRESH_MILLIS = 20_000L
        /** No upstream from a read older than this: USB tethering reads it every minute. */
        const val TETHER_MAX_AGE_MILLIS = UsbTether.CHECK_MILLIS + 30_000L
        const val RADIO_REFRESH_MILLIS = 10_000L
        const val RADIO_MAX_AGE_MILLIS = 90_000L
        /** Link's state from a check older than this is unknown: a paired Gateway checks every few seconds to a minute. */
        const val LINK_MAX_AGE_MILLIS = 3 * 60_000L
        /** A Gateway update check older than this says nothing about now. */
        const val UPDATE_FRESH_MILLIS = 2 * UpdateRules.CHECK_MS
        /** A restart waits this long after the reply. */
        const val REBOOT_DELAY_MILLIS = 2_000L

        /** The longest each action may take before it counts as failed and frees the slot. */
        fun deadline(kind: ActionKind): Long = when (kind) {
            ActionKind.GATEWAY_RESTART -> 30_000L
            ActionKind.PHONE_REBOOT -> REBOOT_DELAY_MILLIS + 60_000L
            // A download may take minutes; the endpoint's own limit is 15.
            ActionKind.UPDATE_CHECK -> 14 * 60_000L
            ActionKind.CHARGE_LIMIT -> 60_000L
            ActionKind.SWITCHES -> 2 * 60_000L
            ActionKind.MOBILE_RECONNECT -> 60_000L
            ActionKind.TETHER_REPAIR -> 2 * 60_000L
        }
    }
}

// ---- Pure mappings, tested on their own ---------------------------------------------------------

/** Link Gateway's version as the report takes it: the release part of a longer name, never invented. */
internal fun version(raw: String?): String =
    Clamp.version(raw) ?: raw?.let { Regex("^[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}").find(it)?.value }
        ?: error("no Gateway version")

/**
 * Gateway's own update: waiting or installing from its updater; up to date only after a check that
 * reached a paired Link within [WhombatDevice.UPDATE_FRESH_MILLIS] and found nothing newer.
 */
internal fun gatewayUpdate(state: UpdateState?, link: LinkSeen?, now: Long, wall: Long): GatewayUpdate {
    if (state == null || !state.automatic) return GatewayUpdate.UNKNOWN
    return when (state.phase) {
        is UpdatePhase.Installing -> GatewayUpdate.UPDATE_INSTALLING
        is UpdatePhase.Ready, is UpdatePhase.NeedsPermission, is UpdatePhase.NeedsYou -> GatewayUpdate.UPDATE_WAITING
        UpdatePhase.Idle -> {
            val checked = state.checkedMs
            val recent = checked != null && wall - checked in 0..WhombatDevice.UPDATE_FRESH_MILLIS
            if (recent && state.reached == true && linkState(link, now, LineState.UNKNOWN).server != ServerState.UNPAIRED) {
                GatewayUpdate.UP_TO_DATE
            } else GatewayUpdate.UNKNOWN
        }
        is UpdatePhase.Downloading, is UpdatePhase.Failed -> GatewayUpdate.UNKNOWN
    }
}

/**
 * Android's battery broadcast and battery care's state as the report's battery. Throws without a
 * broadcast that says a battery is present with its level and temperature: no invented numbers.
 */
internal fun battery(intent: Intent?, care: CareState): BoxBattery {
    checkNotNull(intent) { "no battery broadcast" }
    check(intent.action == Intent.ACTION_BATTERY_CHANGED && intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false))
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    val temperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
    check(scale > 0 && level in 0..scale && temperature != Int.MIN_VALUE)
    val plugged = when (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
        0 -> Plugged.NONE
        BatteryManager.BATTERY_PLUGGED_AC -> Plugged.AC
        BatteryManager.BATTERY_PLUGGED_USB -> Plugged.USB
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> Plugged.WIRELESS
        BatteryManager.BATTERY_PLUGGED_DOCK -> Plugged.DOCK
        else -> Plugged.UNKNOWN
    }
    val limit = care.limit
    val charge = BatteryReading.from(intent)?.let { reportedCharge(it, limit) }?.let { charge ->
        when (charge) {
            nl.digitalpals.link.gateway.contract.Charge.charging -> BoxCharge.CHARGING
            nl.digitalpals.link.gateway.contract.Charge.full -> BoxCharge.FULL
            nl.digitalpals.link.gateway.contract.Charge.paused -> BoxCharge.PAUSED
            nl.digitalpals.link.gateway.contract.Charge.unplugged -> BoxCharge.UNPLUGGED
        }
    } ?: if (plugged == Plugged.NONE) BoxCharge.UNPLUGGED else BoxCharge.UNKNOWN
    val health = when (intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
        BatteryManager.BATTERY_HEALTH_GOOD -> BoxHealth.GOOD
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> BoxHealth.OVERHEAT
        BatteryManager.BATTERY_HEALTH_DEAD -> BoxHealth.DEAD
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BoxHealth.OVER_VOLTAGE
        BatteryManager.BATTERY_HEALTH_COLD -> BoxHealth.COLD
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> BoxHealth.FAILURE
        else -> BoxHealth.UNKNOWN
    }
    val (boxCare, careLimit) = when (care.care) {
        Care.on -> if (limit != null && validCareLimit(limit)) BoxCare.ON to limit else BoxCare.UNAVAILABLE to null
        Care.off -> BoxCare.OFF to null
        Care.unavailable -> BoxCare.UNAVAILABLE to null
    }
    return BoxBattery(
        percent = Clamp.percent((level * 100L / scale).toInt()),
        charge = charge,
        plugged = plugged,
        tempDeciC = Clamp.tempDeciC(temperature),
        health = health,
        cycles = Clamp.cycles(intent.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)),
        care = boxCare,
        careLimitPercent = careLimit,
    )
}

/** Link's own reception sample (null: none recent) with the readings taken now. */
internal fun radio(sample: LinkRadio?, operator: String?, roaming: Boolean, mobileData: Boolean): BoxRadio {
    if (sample == null) return BoxRadio(RadioService.UNKNOWN, operator, BoxRat.UNKNOWN, 0, null, null, null, roaming, mobileData)
    val service = when (sample.service) {
        Service.inService -> RadioService.IN
        Service.out -> RadioService.OUT
        Service.emergency -> RadioService.EMERGENCY
        Service.off -> RadioService.OFF
        Service.unknown -> RadioService.UNKNOWN
    }
    val rat = when (sample.rat) {
        LinkRat.nr -> BoxRat.NR
        LinkRat.nr_nsa -> BoxRat.NR_NSA
        LinkRat.lte -> BoxRat.LTE
        LinkRat.umts -> BoxRat.UMTS
        LinkRat.gsm -> BoxRat.GSM
        LinkRat.none -> BoxRat.NONE
        LinkRat.unknown -> BoxRat.UNKNOWN
    }
    // Signal numbers only on 4G and 5G, as the contract has them.
    val cellular = rat == BoxRat.NR || rat == BoxRat.NR_NSA || rat == BoxRat.LTE
    return BoxRadio(
        service, operator, rat, Clamp.level(sample.level),
        sample.rsrp?.takeIf { cellular }?.let(Clamp::rsrp),
        sample.rsrq?.takeIf { cellular }?.let(Clamp::rsrq),
        sample.sinr?.takeIf { cellular }?.let(Clamp::sinr),
        roaming, mobileData,
    )
}

/**
 * USB tethering for the report. The upstream only from a read within
 * [WhombatDevice.TETHER_MAX_AGE_MILLIS], so the box never qualifies the Pixel on an old one; while
 * Gateway doesn't watch tethering (turned off, or no root) it isn't known.
 */
internal fun tether(report: UsbReport, now: Long): Tether {
    if (!report.enabled) return Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN)
    val fresh = report.checkedAt?.let { now - it in 0..WhombatDevice.TETHER_MAX_AGE_MILLIS } == true
    return when (report.phase) {
        UsbPhase.on -> when {
            !fresh -> Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN)
            !report.tethered -> Tether(TetherState.OFF, BoxUpstream.NONE)
            else -> Tether(TetherState.ON, when (report.upstream) {
                Upstream.cellular -> BoxUpstream.CELLULAR
                Upstream.wifi -> BoxUpstream.WIFI
                Upstream.none -> BoxUpstream.NONE
                Upstream.unknown -> BoxUpstream.UNKNOWN
            })
        }
        UsbPhase.starting, UsbPhase.lowBattery, UsbPhase.waitingForUsb -> Tether(TetherState.OFF, BoxUpstream.NONE)
        UsbPhase.waiting -> Tether(if (report.failures > 0) TetherState.FAILED else TetherState.OFF, BoxUpstream.NONE)
        UsbPhase.unsupported -> Tether(TetherState.FAILED, BoxUpstream.NONE)
        UsbPhase.needsRoot, UsbPhase.off -> Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN)
    }
}

/** Link Gateway's own side from the loop's last check with Link, if recent; [line] as read now. */
internal fun linkState(seen: LinkSeen?, now: Long, line: LineState): LinkState {
    val fresh = seen?.takeIf { now - it.at in 0..WhombatDevice.LINK_MAX_AGE_MILLIS }
    val server = when (fresh?.state) {
        null, State.needsUnlock, State.storageError -> ServerState.UNKNOWN
        State.paired -> ServerState.CONNECTED
        State.retry -> ServerState.OFFLINE
        State.empty, State.rejected, State.changed, State.pending, State.invalidInvite, State.missingSim -> ServerState.UNPAIRED
    }
    fun route(requested: Boolean?, eligible: Boolean): RouteState = when (server) {
        ServerState.CONNECTED -> when {
            requested == false -> RouteState.OFF
            eligible -> RouteState.READY
            else -> RouteState.NOT_READY
        }
        // Nothing works through Link while it can't be reached.
        ServerState.OFFLINE -> when (requested) {
            false -> RouteState.OFF
            true -> RouteState.NOT_READY
            null -> RouteState.UNKNOWN
        }
        ServerState.UNPAIRED -> RouteState.OFF
        ServerState.UNKNOWN -> RouteState.UNKNOWN
    }
    val audio = when (fresh?.audio) {
        Signal.ready -> AudioState.READY
        Signal.needs_permission -> AudioState.NEEDS_PERMISSION
        else -> AudioState.UNKNOWN
    }
    return LinkState(server, route(fresh?.requested?.calls, fresh?.eligible?.calls == true),
        route(fresh?.requested?.sms, fresh?.eligible?.sms == true), audio, line)
}

/** Link's three switches for the report. */
internal fun switches(states: Map<Profile, SettingState>): DeviceSwitches {
    fun state(profile: Profile) = when (states[profile]) {
        SettingState.off -> SwitchState.OFF
        SettingState.applied -> SwitchState.APPLIED
        SettingState.pending -> SwitchState.PENDING
        SettingState.changed -> SwitchState.CHANGED
        SettingState.unavailable, null -> SwitchState.UNAVAILABLE
    }
    return DeviceSwitches(state(Profile.silent), state(Profile.screen), state(Profile.media))
}

internal fun rebootEnd(outcome: RebootOutcome) = when (outcome) {
    RebootOutcome.asked -> ActionEnd.DONE
    RebootOutcome.noRoot -> ActionEnd.NO_ROOT
    RebootOutcome.off -> ActionEnd.UNSUPPORTED
    RebootOutcome.busy, RebootOutcome.guarded, RebootOutcome.tooSoon, RebootOutcome.lowBattery,
    RebootOutcome.failed -> ActionEnd.FAILED
}

internal fun repairEnd(outcome: RepairOutcome) = when (outcome) {
    RepairOutcome.done -> ActionEnd.DONE
    RepairOutcome.noRoot -> ActionEnd.NO_ROOT
    RepairOutcome.off -> ActionEnd.UNSUPPORTED
    RepairOutcome.busy, RepairOutcome.guarded, RepairOutcome.noHost, RepairOutcome.failed -> ActionEnd.FAILED
}

internal fun updateEnd(outcome: CommandOutcome) = when (outcome) {
    CommandOutcome.up_to_date -> ActionEnd.UP_TO_DATE
    CommandOutcome.update_waiting -> ActionEnd.UPDATE_WAITING
    CommandOutcome.update_installing -> ActionEnd.UPDATE_INSTALLING
    CommandOutcome.unsupported -> ActionEnd.UNSUPPORTED
    CommandOutcome.no_root -> ActionEnd.NO_ROOT
    CommandOutcome.done, CommandOutcome.busy, CommandOutcome.failed -> ActionEnd.FAILED
}

/** Done only when every switch asked for reads what was asked: applied when on, off when off. */
internal fun switchesEnd(result: SwitchChange, change: Map<Profile, Boolean>): ActionEnd = when (result) {
    SwitchChange.NotAllowed -> ActionEnd.UNSUPPORTED
    SwitchChange.NoRoot -> ActionEnd.NO_ROOT
    is SwitchChange.Applied -> {
        val states = result.states
        when {
            states == null -> ActionEnd.FAILED
            change.all { (profile, on) -> states[profile] == if (on) SettingState.applied else SettingState.off } -> ActionEnd.DONE
            !result.opened && change.keys.any { states[it] == SettingState.unavailable } -> ActionEnd.NO_ROOT
            else -> ActionEnd.FAILED
        }
    }
}
