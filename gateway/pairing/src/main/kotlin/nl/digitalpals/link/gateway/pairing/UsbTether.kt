package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.provider.Settings
import nl.digitalpals.link.gateway.whombat.GuardState
import nl.digitalpals.link.gateway.whombat.PhoneGuard

// USB tethering to a Whombat box, its backup guard and restarting this Pixel (USB.md). Logic only:
// UsbControl runs it on Android. Everything here is off until the owner turns it on on this Pixel, and
// none of it reads or changes the Link pairing.

/** What Android's tethering service uses upstream now. Read from that network itself, never from the SIM's signal. */
enum class Upstream { cellular, wifi, none, unknown }

/**
 * USB tethering as the root service read it: whether a USB interface is tethered, its name (such as
 * `ncm0`), this Pixel's private IPv4 address on it with its prefix (`192.168.42.129/24`) and the upstream.
 */
data class TetherReading(val tethered: Boolean, val iface: String?, val address: String?, val upstream: Upstream)

/** How Android's tethering service answered a start or a stop (its TETHER_ERROR_* codes, grouped). */
enum class TetherAnswer {
    ok,
    /** An earlier request of the same kind is still held. */
    duplicate,
    /** A stop found no request to withdraw. */
    notFound,
    /** Tethering isn't supported or allowed here (also no tethering service). */
    unsupported,
    /** The caller wasn't allowed. */
    refused,
    /** The carrier's tethering entitlement check failed or couldn't be done. */
    provisioning,
    failed,
    /** No answer in time. */
    noAnswer;

    companion object {
        /** Android's code ([android.net.TetheringManager]), or the root service's -1 (no answer) and -2 (no tethering service). */
        fun of(code: Int): TetherAnswer = when (code) {
            0 -> ok
            18 -> duplicate
            17 -> notFound
            3, 16, -2 -> unsupported
            14, 15 -> refused
            11, 13 -> provisioning
            -1 -> noAnswer
            else -> failed
        }
    }
}

/**
 * Gateway's root service for USB tethering and restarting the Pixel, as the app wires it: fixed
 * operations only, from one worker thread. [open] may stay open between checks; [close] lets go.
 */
interface UsbRootAccess {
    /** Opens (or keeps) the root service. [retry] asks su again after a refusal: only for the owner's own action. */
    fun open(retry: Boolean): Boolean
    /** USB tethering now, or null when it couldn't be read. */
    fun read(): TetherReading?
    fun start(): TetherAnswer
    fun stop(): TetherAnswer
    /** Asks Android to restart the Pixel. True once asked. */
    fun reboot(): Boolean
    fun close()
}

/** The USB port as Android's sticky USB state says ([UsbPort.ACTION]). */
data class UsbPort(
    /** A computer or box (a USB host) is connected for data. A charger alone isn't. */
    val connected: Boolean,
    /** The host finished setting up the port's functions. */
    val configured: Boolean,
    /** The NCM network function is on (what this Pixel tethers with). */
    val ncm: Boolean,
    /** Android debugging over USB is on the port. */
    val adb: Boolean,
) {
    companion object {
        /** UsbManager.ACTION_USB_STATE: @SystemApi, sticky, sent by the system to all users. Its extras below. */
        const val ACTION = "android.hardware.usb.action.USB_STATE"
        const val CONNECTED = "connected"
        const val CONFIGURED = "configured"
        const val NCM = "ncm"
        const val ADB = "adb"

        /** Null for anything but Android's USB state. */
        fun from(intent: android.content.Intent?): UsbPort? {
            if (intent == null || intent.action != ACTION) return null
            return UsbPort(intent.getBooleanExtra(CONNECTED, false), intent.getBooleanExtra(CONFIGURED, false),
                intent.getBooleanExtra(NCM, false), intent.getBooleanExtra(ADB, false))
        }
    }
}

/** What USB tethering does now. */
enum class UsbPhase {
    /** The owner hasn't turned it on on this Pixel (the default). */
    off,
    /** On, but Use root is off, su didn't allow Gateway, or its root service didn't start: tries again later. */
    needsRoot,
    /** On, and no computer or box is connected for data: unplugged, or a charger only. Nothing to do. */
    waitingForUsb,
    /** Android was asked to tether; waiting for the USB network to come up. */
    starting,
    /** A USB interface is tethered. */
    on,
    /** Not tethered; tries again at the report's next check. */
    waiting,
    /** Not tethered; the battery is low and not charging, so it doesn't start tethering now. */
    lowBattery,
    /** Android refused for good (not supported, not allowed, or the carrier's check): looks again in hours. */
    unsupported,
}

/** The backup guard while it holds: disruptive maintenance waits [remainingMillis]. */
data class GuardView(val remainingMillis: Long)

/** Maintenance that would cut a Whombat box off while it runs on this Pixel's connection. */
enum class Disruption {
    /** Link's reconnect: airplane mode on and off, which drops the mobile network and Wi-Fi. */
    reconnect,
    /** Gateway installing its own update, which ends its process. */
    update,
    /** Restarting the Pixel. */
    reboot,
    /** USB tethering off and on again at a box's request: the USB link drops for a few seconds. */
    repair,
}

/** Whether a restart was asked, and why not. */
enum class RebootOutcome { asked, off, busy, guarded, tooSoon, lowBattery, noRoot, failed }

/** How a box's repair of USB tethering ended: [done] once tethering read on again. */
enum class RepairOutcome { done, off, busy, guarded, noHost, noRoot, failed }

/** What a check reports. Times are milliseconds on the elapsed-realtime clock. */
data class UsbReport(
    /** The owner's choice on this Pixel. */
    val enabled: Boolean,
    val phase: UsbPhase,
    /** A computer or box is connected for data; null when Android's USB state wasn't read. */
    val host: Boolean? = null,
    val tethered: Boolean = false,
    /** The tethered USB interface, such as `ncm0`. */
    val iface: String? = null,
    /** This Pixel's address on the USB network, such as `192.168.42.129/24`. */
    val address: String? = null,
    /** What tethering uses upstream; [Upstream.none] while not tethered. */
    val upstream: Upstream = Upstream.none,
    /** Android's answer to the last start. */
    val answer: TetherAnswer? = null,
    /** Tries in a row that didn't bring tethering up: root, reading or starting. */
    val failures: Int = 0,
    /** When the next root check is due, from [checkedAt]; null: only on a USB change or a new choice. */
    val nextCheckMillis: Long? = null,
    val checkedAt: Long? = null,
    val guard: GuardView? = null,
    /**
     * Android debugging over USB is on the port now. A Pixel that can't offer both drops debugging
     * while it tethers; null when Android's USB state wasn't read.
     */
    val adb: Boolean? = null,
)

/** The owner's choice and Gateway's own marks, in device-protected storage: plain switches and times only. */
internal interface UsbStore {
    fun enabled(): Boolean
    /** Throws when it couldn't be saved. */
    fun setEnabled(on: Boolean)
    /** Gateway asked Android for the USB tethering in place, so turning off may withdraw it. */
    fun ours(): Boolean
    fun setOurs(ours: Boolean)
    /** The backup guard's end on the elapsed-realtime clock, or null. */
    fun guardUntil(): Long?
    fun setGuardUntil(until: Long?)
}

internal class AndroidUsbStore(context: Context) : UsbStore {
    private val prefs = Device.prefs(context, "usb_tether")
    // An elapsed-realtime deadline can look valid again after a quick reboot.
    private val boot by lazy {
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
    }

    override fun enabled() = prefs.getBoolean(ENABLED, false)
    override fun setEnabled(on: Boolean) = check(prefs.edit().putBoolean(ENABLED, on).commit())
    override fun ours() = prefs.getBoolean(OURS, false)
    override fun setOurs(ours: Boolean) { prefs.edit().putBoolean(OURS, ours).commit() }
    override fun guardUntil() = prefs.getLong(GUARD, -1).takeIf {
        it >= 0 && boot != null && prefs.getInt(GUARD_BOOT, -1) == boot
    }
    override fun setGuardUntil(until: Long?) {
        val number = boot
        prefs.edit().apply {
            if (until == null || number == null) remove(GUARD).remove(GUARD_BOOT)
            else putLong(GUARD, until).putInt(GUARD_BOOT, number)
        }.commit()
    }

    private companion object {
        const val ENABLED = "enabled"
        const val OURS = "tethering_by_gateway"
        const val GUARD = "backup_guard_until_elapsed"
        const val GUARD_BOOT = "backup_guard_boot"
    }
}

/**
 * The backup guard: while a Whombat box runs on this Pixel's connection, disruptive maintenance waits.
 * Bounded: each hold lasts at most [MAX_MILLIS] and ends by itself unless renewed, so a box that went
 * away can't hold maintenance back for long. It holds only while USB tethering is turned on. Kept in
 * device-protected storage so a new process keeps it; one from before a restart of the Pixel is
 * dropped using Android’s boot count. Its own lock never waits for a USB check.
 */
internal class BackupGuard(
    private val store: UsbStore,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) : PhoneGuard {
    private var until: Long? = null
    private var loaded = false
    private var maintenance = false

    // A queued reconnect or install may reach the phone after backup started.
    // Reserve the operation and reject a new hold until it returns, without
    // holding this lock across the slower Android calls.
    fun <T : Any> runMaintenance(work: () -> T): T? {
        synchronized(this) {
            if (maintenance || current(clock()) != null) return null
            maintenance = true
        }
        return try { work() } finally { synchronized(this) { maintenance = false } }
    }

    /** Holds for [millis], clamped to [MIN_MILLIS]..[MAX_MILLIS], from now. Null while USB tethering is off. */
    @Synchronized fun holdMillis(millis: Long): GuardView? {
        if (maintenance || !runCatching { store.enabled() }.getOrDefault(false)) return null
        val now = clock()
        val span = millis.coerceIn(MIN_MILLIS, MAX_MILLIS)
        if (current(now) == null) log("usb: backup guard on")
        until = now + span
        loaded = true
        runCatching { store.setGuardUntil(now + span) }
        return GuardView(span)
    }

    @Synchronized override fun hold(seconds: Int): GuardState {
        if (seconds == 0) release() else holdMillis(seconds * 1000L)
        return state()
    }

    override fun remainingMs(): Long = view()?.remainingMillis ?: 0L

    override fun state(): GuardState {
        val left = remainingMs()
        return GuardState(left > 0, ((left + 999) / 1000).toInt())
    }

    @Synchronized override fun release() {
        if (current(clock()) != null) log("usb: backup guard off")
        until = null
        loaded = true
        runCatching { store.setGuardUntil(null) }
    }

    /** The guard while it holds, or null. */
    @Synchronized fun view(): GuardView? = current(clock())

    /** False while the guard holds: [op] waits. */
    fun allows(@Suppress("UNUSED_PARAMETER") op: Disruption): Boolean = view() == null

    private fun current(now: Long): GuardView? {
        if (!loaded) {
            until = runCatching { store.guardUntil() }.getOrNull()
            loaded = true
        }
        val end = until ?: return null
        val left = end - now
        if (left in 1..MAX_MILLIS && runCatching { store.enabled() }.getOrDefault(false)) return GuardView(left)
        // Ended, from before a restart of the Pixel, or USB tethering was turned off.
        if (left <= 0) log("usb: backup guard ended")
        until = null
        runCatching { store.setGuardUntil(null) }
        return null
    }

    companion object {
        const val MIN_MILLIS = 1_000L
        const val MAX_MILLIS = 15 * 60_000L
    }
}

/**
 * USB tethering for a Whombat box: once the owner turned it on on this Pixel, Gateway asks Android to
 * tether whenever a computer or box is connected and tethering isn't up, and restores it when it stops.
 * Through the root service only, with Use root. It never toggles Wi-Fi, mobile data or airplane mode and
 * never chooses the upstream: Android does (automatic upstream). It reports what Android uses.
 *
 * Calm by design: nothing while unplugged, a fresh try at once when plugged in, then waits that grow
 * from [FIRST_RETRY_MILLIS] to [MAX_RETRY_MILLIS], and [UNSUPPORTED_MILLIS] after a refusal for good.
 * While tethered it reads the state every [CHECK_MILLIS]. Turning it off withdraws only tethering that
 * Gateway itself asked for. Not thread-safe: one worker calls it ([UsbControl]).
 */
internal class UsbTether(
    private val store: UsbStore,
    private val guard: BackupGuard,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
    /** Waits between reads during a repair; moves [clock] on in tests. */
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    /** What a check needs to know about this Pixel. */
    data class Inputs(
        /** The owner's Use root. */
        val rootConsent: Boolean,
        val usb: UsbPort?,
        val battery: BatteryReading?,
        /** A call, or texts waiting for Link: restarts wait. */
        val busy: Boolean = false,
    )

    @Volatile var report = UsbReport(enabled = false, phase = UsbPhase.off)
        private set

    private var failures = 0
    private var nextAttempt: Long? = null
    private var startedAt: Long? = null
    private var nextRootAt: Long? = null
    private var lastAnswer: TetherAnswer? = null
    private var lastUpstream: Upstream? = null
    private var refusedForGood = false
    private var lastHost: Boolean? = null
    private var lastAdb: Boolean? = null
    private var askRoot = false

    /** Saves the owner's choice. On asks su again once; off ends the guard. Throws when it couldn't be saved. */
    fun setEnabled(on: Boolean) {
        val was = runCatching { store.enabled() }.getOrDefault(false)
        store.setEnabled(on)
        if (on) askRoot = true else guard.release()
        resetRepair()
        nextRootAt = null
        if (on != was) log(if (on) "usb: tethering for a box turned on on this Pixel" else "usb: tethering for a box turned off on this Pixel")
    }

    /** The owner turned Use root on: su may be asked again, and earlier waits end. */
    fun rootAllowed() {
        askRoot = true
        resetRepair()
        nextRootAt = null
    }

    /**
     * Looks at USB and, when due or [force]d, reads tethering through root and repairs it. Root is asked
     * only with Use root, and only while a computer or box is connected (or to withdraw Gateway's own
     * tethering after it was turned off).
     */
    fun check(inputs: Inputs, access: UsbRootAccess?, force: Boolean = false): UsbReport {
        val now = clock()
        val host = inputs.usb?.connected
        if (host != null && lastHost != null && host != lastHost) {
            log(if (host) "usb: a computer or box is connected" else "usb: unplugged")
        }
        val plugged = host == true && lastHost == false
        if (host != null) lastHost = host
        lastAdb = inputs.usb?.adb
        if (!runCatching { store.enabled() }.getOrDefault(false)) return publish(off(inputs, access, host, now, force))
        // Android switches the port to tethering by connecting it afresh, which may show as a short
        // unplug: within a start's settling time that is not a new plug.
        val switching = startedAt?.let { now - it < SETTLE_MILLIS } == true
        if (!inputs.rootConsent || host != true) {
            // Without Use root nothing runs su. Unplugged or a charger only: Android drops the USB network
            // by itself, and a new plug starts afresh.
            if (!inputs.rootConsent || !switching) {
                access?.close()
                resetRepair()
            }
            nextRootAt = null
            return publish(UsbReport(true, if (inputs.rootConsent) UsbPhase.waitingForUsb else UsbPhase.needsRoot, host))
        }
        if (plugged) {
            if (!switching) resetRepair()
            nextRootAt = null
        }
        val due = nextRootAt
        if (!force && due != null && now < due) return publish(report)
        return publish(repair(inputs, access, now))
    }

    /**
     * Restarts the Pixel through root, only when USB tethering is on, nothing is under way, the backup
     * guard doesn't hold, the Pixel has run [MIN_UPTIME_MILLIS], and the battery can take it.
     */
    fun reboot(inputs: Inputs, access: UsbRootAccess?, canRun: () -> Boolean = { true }): RebootOutcome {
        val outcome = rebootOutcome(inputs, access, canRun)
        log("usb: restart ${outcome.name}")
        return outcome
    }

    private fun rebootOutcome(inputs: Inputs, access: UsbRootAccess?, canRun: () -> Boolean): RebootOutcome {
        if (!runCatching { store.enabled() }.getOrDefault(false)) return RebootOutcome.off
        if (inputs.busy) return RebootOutcome.busy
        if (!guard.allows(Disruption.reboot)) return RebootOutcome.guarded
        // Never a restart loop: a Pixel that started less than half an hour ago stays up.
        if (clock() < MIN_UPTIME_MILLIS) return RebootOutcome.tooSoon
        val battery = inputs.battery
        if (battery == null || !battery.plugged && battery.percent < REBOOT_MIN_PERCENT) return RebootOutcome.lowBattery
        if (!inputs.rootConsent || access == null) return RebootOutcome.noRoot
        if (!access.open(false)) return RebootOutcome.noRoot
        if (!canRun()) return RebootOutcome.busy
        val asked = runCatching { access.reboot() }.getOrDefault(false)
        if (!asked) access.close()
        return if (asked) RebootOutcome.asked else RebootOutcome.failed
    }

    /**
     * A box asked for USB tethering off and on again: only while turned on, with Use root, a computer
     * or box connected for data, nothing under way and the backup guard not holding (the caller holds
     * the maintenance reservation, so no guard can be taken meanwhile). Stops tethering, waits up to
     * [STOP_WAIT_MILLIS] for it to read off, asks Android to start it, and waits up to [SETTLE_MILLIS]
     * for it to read on again. Never touches Wi-Fi, mobile data or airplane mode.
     */
    fun repairNow(inputs: Inputs, access: UsbRootAccess?, canRun: () -> Boolean = { true }): RepairOutcome {
        val outcome = repairOutcome(inputs, access, canRun)
        log("usb: repair ${outcome.name}")
        return outcome
    }

    private fun repairOutcome(inputs: Inputs, access: UsbRootAccess?, canRun: () -> Boolean): RepairOutcome {
        if (!runCatching { store.enabled() }.getOrDefault(false)) return RepairOutcome.off
        if (inputs.busy) return RepairOutcome.busy
        if (!guard.allows(Disruption.repair)) return RepairOutcome.guarded
        if (inputs.usb?.connected != true) return RepairOutcome.noHost
        if (!inputs.rootConsent || access == null || !access.open(false)) return RepairOutcome.noRoot
        if (!canRun()) return RepairOutcome.busy
        ask { access.stop() }
        waitFor(STOP_WAIT_MILLIS) { access.read()?.tethered == false }
        var answer = ask { access.start() }
        if (answer == TetherAnswer.duplicate) {
            ask { access.stop() }
            answer = ask { access.start() }
        }
        lastAnswer = answer
        if (answer != TetherAnswer.ok) return RepairOutcome.failed
        runCatching { store.setOurs(true) }
        startedAt = clock()
        if (!waitFor(SETTLE_MILLIS) { access.read()?.tethered == true }) return RepairOutcome.failed
        resetRepair()
        return RepairOutcome.done
    }

    /** Reads [done] every [POLL_MILLIS] until it says yes or [limit] passed. A read that throws is a no. */
    private fun waitFor(limit: Long, done: () -> Boolean): Boolean {
        val start = clock()
        while (true) {
            if (runCatching(done).getOrDefault(false)) return true
            if (clock() - start >= limit) return false
            sleep(POLL_MILLIS)
        }
    }

    private fun off(inputs: Inputs, access: UsbRootAccess?, host: Boolean?, now: Long, force: Boolean): UsbReport {
        resetRepair()
        val ours = runCatching { store.ours() }.getOrDefault(false)
        if (!ours || access == null || !inputs.rootConsent) {
            access?.close()
            nextRootAt = null
            return UsbReport(false, UsbPhase.off, host)
        }
        // Turned off with Gateway's own tethering in place: withdraw that, once Android answers.
        val due = nextRootAt
        if (!force && due != null && now < due) return report
        nextRootAt = now + CHECK_MILLIS
        val retry = UsbReport(false, UsbPhase.off, host, nextCheckMillis = CHECK_MILLIS, checkedAt = now)
        if (!access.open(false)) return retry
        val withdrawn = try {
            when (access.stop()) {
                TetherAnswer.ok, TetherAnswer.notFound -> true
                // An Android that doesn't answer a stop: done once tethering reads off.
                else -> access.read()?.tethered == false
            }
        } catch (_: Exception) { false }
        if (!withdrawn) return retry
        runCatching { store.setOurs(false) }
        nextRootAt = null
        access.close()
        log("usb: Gateway's tethering withdrawn")
        return UsbReport(false, UsbPhase.off, host, checkedAt = now)
    }

    private fun repair(inputs: Inputs, access: UsbRootAccess?, now: Long): UsbReport {
        val was = report.phase
        fun out(phase: UsbPhase, next: Long?, reading: TetherReading? = null): UsbReport {
            nextRootAt = next
            return UsbReport(
                enabled = true, phase = phase, host = true,
                tethered = reading?.tethered == true, iface = reading?.iface, address = reading?.address,
                upstream = reading?.takeIf { it.tethered }?.upstream ?: Upstream.none,
                answer = lastAnswer, failures = failures,
                nextCheckMillis = next?.let { it - now }, checkedAt = now,
            )
        }

        if (access == null) return out(UsbPhase.needsRoot, null)
        // Su refused stays refused until the owner acts (the bridge keeps it); a root service that didn't
        // come up in time is tried again, with growing waits.
        if (!access.open(askRoot.also { askRoot = false })) return out(UsbPhase.needsRoot, failed(now))
        val reading = try { access.read() } catch (_: Exception) { null }
        if (reading == null) {
            log("usb: tethering state not read")
            return out(UsbPhase.waiting, failed(now))
        }
        if (reading.tethered) {
            if (was != UsbPhase.on) log("usb: tethering on, upstream ${reading.upstream.name}")
            else if (reading.upstream != lastUpstream) log("usb: upstream now ${reading.upstream.name}")
            lastUpstream = reading.upstream
            resetRepair()
            return out(UsbPhase.on, now + CHECK_MILLIS, reading)
        }
        lastUpstream = null
        // A computer or box is connected and nothing is tethered.
        val started = startedAt
        if (started != null && now - started < SETTLE_MILLIS) return out(UsbPhase.starting, started + SETTLE_MILLIS, reading)
        if (started != null) {
            startedAt = null
            log("usb: tethering didn't come up")
            failed(now)
        } else if (was == UsbPhase.on) {
            log("usb: tethering stopped; asking Android again")
        }
        nextAttempt?.let { if (now < it) return out(if (refusedForGood) UsbPhase.unsupported else UsbPhase.waiting, it, reading) }
        if (low(inputs.battery)) return out(UsbPhase.lowBattery, now + CHECK_MILLIS, reading)

        var answer = ask { access.start() }
        if (answer == TetherAnswer.duplicate) {
            // Android still holds an earlier request that never came up (the cable was out, or its USB
            // restarted): withdraw it and ask once more.
            ask { access.stop() }
            answer = ask { access.start() }
        }
        lastAnswer = answer
        return when (answer) {
            TetherAnswer.ok -> {
                runCatching { store.setOurs(true) }
                startedAt = now
                log("usb: asked Android to tether")
                out(UsbPhase.starting, now + SETTLE_MILLIS, reading)
            }
            TetherAnswer.unsupported, TetherAnswer.refused, TetherAnswer.provisioning -> {
                failures++
                refusedForGood = true
                nextAttempt = now + UNSUPPORTED_MILLIS
                log("usb: Android refused tethering: ${answer.name}")
                out(UsbPhase.unsupported, nextAttempt, reading)
            }
            else -> {
                log("usb: tethering not started: ${answer.name}")
                out(UsbPhase.waiting, failed(now), reading)
            }
        }
    }

    /** One more failed try: the next waits longer, up to [MAX_RETRY_MILLIS]. Returns when it is due. */
    private fun failed(now: Long): Long {
        failures++
        val wait = (FIRST_RETRY_MILLIS shl (failures - 1).coerceAtMost(16)).coerceAtMost(MAX_RETRY_MILLIS)
        return (now + wait).also { nextAttempt = it }
    }

    private fun ask(block: () -> TetherAnswer) = try { block() } catch (_: Exception) { TetherAnswer.failed }

    /** Tethering waits on a battery that is low and not on power. A missing reading doesn't hold it back. */
    private fun low(battery: BatteryReading?) = battery != null && !battery.plugged && battery.percent < LOW_BATTERY_PERCENT

    private fun resetRepair() {
        failures = 0
        nextAttempt = null
        startedAt = null
        refusedForGood = false
        lastAnswer = null
    }

    private fun publish(next: UsbReport): UsbReport = next.copy(guard = guard.view(), adb = lastAdb).also { report = it }

    companion object {
        /** While tethered: how often it reads tethering and its upstream again. */
        const val CHECK_MILLIS = 60_000L
        /** After a start: the time USB takes to come back with its network before it counts as failed. */
        const val SETTLE_MILLIS = 15_000L
        const val FIRST_RETRY_MILLIS = 30_000L
        const val MAX_RETRY_MILLIS = 30 * 60_000L
        const val UNSUPPORTED_MILLIS = 6 * 60 * 60_000L
        const val LOW_BATTERY_PERCENT = 15
        const val REBOOT_MIN_PERCENT = 30
        const val MIN_UPTIME_MILLIS = 30 * 60_000L
        /** A repair: how long tethering may take to read off after its stop, and how often it is read meanwhile. */
        const val STOP_WAIT_MILLIS = 5_000L
        const val POLL_MILLIS = 1_000L
    }
}
