package nl.digitalpals.link.gateway.pairing

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.whombat.PhoneGuard

/**
 * USB tethering for a Whombat box, its backup guard and restarting this Pixel: the one entry point for
 * Gateway's screen, its commands and a monitor (USB.md, "Android interface"). Off until the owner turns
 * it on on this Pixel; it never reads or changes the Link pairing. One per process.
 *
 * It runs while Gateway's loop runs (its screen, or its background service from boot with Start by
 * itself), also before the first unlock: everything it keeps is in device-protected storage. Its work
 * runs on a thread of its own, never on the main thread or the loop's worker. It listens to Android's
 * USB state and looks again when the last check asked for it.
 */
class UsbControl internal constructor(
    private val app: Context,
    private val store: UsbStore,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = { line ->
        DiagnosticLog.add(line)
        try { Log.i(TAG, line) } catch (_: RuntimeException) { /* JVM tests without Android's log */ }
    },
    /** The app's root service ([VoiceOwner.usbAccess]); null without one. */
    private val access: UsbRootAccess? = (app.applicationContext as? VoiceOwner)?.usbAccess,
) {
    private val guardKeeper = BackupGuard(store, clock, log)
    /** Inject this into the USB endpoint so a hold is enforced before its reply goes out. */
    internal val phoneGuard: PhoneGuard = guardKeeper
    private val tether = UsbTether(store, guardKeeper, clock, log)

    /** A call, or texts waiting for Link, as the loop sees it. Unknown counts as busy. */
    @Volatile private var busy: () -> Boolean = { true }
    @Volatile private var started = false
    @Volatile private var port: UsbPort? = null
    private var next: ScheduledFuture<*>? = null
    /** When the scheduled check is due on [clock], or null when none is. */
    @Volatile private var dueAt: Long? = null

    /** Called on the USB thread after each check whose report changed. */
    @Volatile var onChange: ((UsbReport) -> Unit)? = null

    // A reconnect may reuse the very same interface and address. Invalidate before debouncing USB events.
    private val attachment = AtomicLong()

    internal fun pairingAttachment(): Long? {
        val token = attachment.get()
        val usb = port ?: return null
        val current = tether.report
        if (!started || !usb.connected || !usb.configured || !usb.ncm ||
            !current.enabled || !current.tethered || current.phase != UsbPhase.on) return null
        val keyguard = app.getSystemService(KeyguardManager::class.java) ?: return null
        if (keyguard.isKeyguardLocked || keyguard.isDeviceLocked ||
            app.getSystemService(PowerManager::class.java)?.isInteractive != true) return null
        return token.takeIf { it == attachment.get() }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                attachment.incrementAndGet()
                return
            }
            val now = UsbPort.from(intent)
            if (now == port) return
            port = now
            attachment.incrementAndGet()
            // A burst of USB states (the port switching functions) gets one check.
            schedule(SETTLE_DELAY_MILLIS, force = true)
        }
    }

    // ---- For the screen, commands and a monitor ---------------------------------------------------

    /** The owner's choice on this Pixel. Off by default. Any thread. */
    fun enabled(): Boolean = runCatching { store.enabled() }.getOrDefault(false)

    /**
     * Saves the owner's choice and looks at once. Turning it on lets su be asked again after a refusal;
     * turning it off ends the backup guard and withdraws only tethering Gateway itself asked for. [done]
     * gets whether it was saved, on the USB thread.
     */
    fun setEnabled(on: Boolean, done: (Boolean) -> Unit = {}) = work {
        if (!on) attachment.incrementAndGet()
        val saved = runCatching { tether.setEnabled(on) }.isSuccess
        runCheck(force = true)
        done(saved)
    }

    /** The last report, with the guard as it is now. Any thread; does no work. */
    val report: UsbReport get() = tether.report.copy(guard = guardKeeper.view())

    /** Look now: USB, and through root when a computer or box is connected. */
    fun checkNow() = schedule(0, force = true)

    /**
     * Holds the backup guard for [millis] (1 second to 15 minutes) while a box runs on this Pixel's
     * connection: Link's reconnect, Gateway's updates and restarts wait. Renew it before it ends. Null
     * while USB tethering is off. Any thread.
     */
    fun holdBackup(millis: Long): GuardView? = guardKeeper.holdMillis(millis)

    /** Ends the backup guard at once. Any thread. */
    fun releaseBackup() = guardKeeper.release()

    /** The backup guard while it holds, or null. Any thread. */
    fun guard(): GuardView? = guardKeeper.view()

    internal fun <T : Any> runMaintenance(work: () -> T): T? = guardKeeper.runMaintenance(work)

    /** Whether [op] may run now: false while the backup guard holds. Any thread, cheap. */
    fun allows(op: Disruption): Boolean = guardKeeper.allows(op)

    /**
     * Restarts the Pixel through root when it may now: USB tethering on, no call or texts waiting, the
     * guard not holding, up for half an hour, enough battery. [done] gets the outcome on the USB thread.
     */
    fun reboot(canRun: () -> Boolean, done: (RebootOutcome) -> Unit) = work {
        done(runMaintenance { tether.reboot(inputs(withBusy = true), access, canRun) } ?: RebootOutcome.guarded)
    }

    /**
     * USB tethering off and on again for the paired box, when it may now: turned on, a box connected,
     * no call or texts waiting and the guard not holding, all checked again right before. The USB link
     * drops for a few seconds. [done] gets the outcome on the USB thread, after a fresh look.
     */
    internal fun repair(canRun: () -> Boolean, done: (RepairOutcome) -> Unit) = work {
        val outcome = try {
            attachment.incrementAndGet()
            runMaintenance { tether.repairNow(inputs(withBusy = true), access, canRun) } ?: RepairOutcome.guarded
        } catch (_: Exception) {
            RepairOutcome.failed
        }
        try { runCheck(force = true) } finally { done(outcome) }
    }

    /**
     * The box reads the upstream: look again when tethered and the last look is older than
     * [maxAgeMillis], unless one is due within a second. Never while it waits on root or a retry,
     * so a box asking often never makes su or Android's tethering service work harder. Any thread.
     */
    internal fun freshen(maxAgeMillis: Long) {
        if (!started) return
        val last = tether.report
        val at = last.checkedAt ?: return
        val now = clock()
        if (last.phase != UsbPhase.on || !last.tethered || now - at < maxAgeMillis) return
        val due = dueAt
        if (due != null && due - now <= SOON_MILLIS) return
        schedule(0, force = true)
    }

    // ---- For the loop -----------------------------------------------------------------------------

    /** The loop started watching: listen to USB and look now. [busy] is the loop's own test. */
    internal fun start(busy: () -> Boolean) {
        this.busy = busy
        if (started) return
        started = true
        port = UsbPort.from(runCatching {
            app.registerReceiver(receiver, IntentFilter(UsbPort.ACTION).apply { addAction(Intent.ACTION_SCREEN_OFF) }, Context.RECEIVER_NOT_EXPORTED)
        }.getOrNull())
        schedule(0, force = true)
    }

    /** The loop stopped: no more checks until it starts again. Tethering itself stays as Android holds it. */
    internal fun stop() {
        if (!started) return
        started = false
        attachment.incrementAndGet()
        busy = { true }
        runCatching { app.unregisterReceiver(receiver) }
        synchronized(this) { next?.cancel(false); next = null }
        work { access?.close() }
    }

    /**
     * Each loop check: looks again when a check was due and didn't run (the device slept through its
     * timer). Never does the work here.
     */
    internal fun tick() {
        if (!started) return
        val due = dueAt
        if (due == null || clock() >= due + LATE_MILLIS) schedule(0, force = false)
    }

    /** Use root was turned on: su may be asked again. */
    internal fun rootAllowed() = work {
        tether.rootAllowed()
        runCheck(force = true)
    }

    // ---- Work -------------------------------------------------------------------------------------

    private fun schedule(delay: Long, force: Boolean) {
        synchronized(this) {
            next?.cancel(false)
            dueAt = clock() + delay
            next = usbWork.schedule({ runCheck(force) }, delay, TimeUnit.MILLISECONDS)
        }
    }

    private fun work(block: () -> Unit) {
        usbWork.execute { runCatching(block) }
    }

    /** On the USB thread only. */
    private fun runCheck(force: Boolean) {
        if (!started && !force) return
        synchronized(this) { dueAt = null }
        val before = tether.report
        // Off, with nothing of Gateway's to withdraw: no settings, battery or root to read.
        val idle = !enabled() && !runCatching { store.ours() }.getOrDefault(false)
        val now = if (idle) UsbTether.Inputs(rootConsent = false, usb = port, battery = null) else inputs()
        val after = runCatching { tether.check(now, access, force) }.getOrNull() ?: return
        if (!started) {
            // A look while the loop doesn't run (the screen asked): nothing stays open after it.
            access?.close()
        } else {
            val checkedAt = after.checkedAt
            val wait = after.nextCheckMillis
            if (checkedAt != null && wait != null) schedule((checkedAt + wait - clock()).coerceAtLeast(MIN_DELAY_MILLIS), force = false)
        }
        if (!after.tethered || before.iface != after.iface || before.address != after.address) attachment.incrementAndGet()
        if (after.copy(checkedAt = null, nextCheckMillis = null, guard = null) !=
            before.copy(checkedAt = null, nextCheckMillis = null, guard = null)) {
            runCatching { onChange?.invoke(after) }
        }
    }

    /** The busy test reads Link's text journal: only a restart needs it. */
    private fun inputs(withBusy: Boolean = false) = UsbTether.Inputs(
        rootConsent = runCatching { AndroidSettings(app).read().rootAudio }.getOrDefault(false),
        usb = port ?: UsbPort.from(runCatching {
            app.registerReceiver(null, IntentFilter(UsbPort.ACTION), Context.RECEIVER_NOT_EXPORTED)
        }.getOrNull()),
        battery = BatteryReading.from(runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()),
        busy = withBusy && runCatching { busy() }.getOrDefault(true),
    )

    companion object {
        const val TAG = "LinkUsb"
        /** USB settles in about a second after a change; one check after the burst. */
        const val SETTLE_DELAY_MILLIS = 1_500L
        private const val MIN_DELAY_MILLIS = 1_000L
        /** A check due this soon needs no extra one. */
        private const val SOON_MILLIS = 1_000L
        /** A check this late counts as missed: the loop's own check runs it. */
        private const val LATE_MILLIS = 5_000L

        /** One thread for every UsbControl: root calls may wait up to 20 seconds and never hold up a check. */
        private val usbWork = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "link-usb").apply { isDaemon = true }
        }

        @Volatile private var instance: UsbControl? = null

        /** One per process: Gateway's screen, service and a monitor share it. */
        fun get(context: Context): UsbControl {
            val app = context.applicationContext
            instance?.takeIf { it.app === app }?.let { return it }
            return synchronized(this) {
                instance?.takeIf { it.app === app } ?: UsbControl(app, AndroidUsbStore(app)).also { instance = it }
            }
        }
    }
}
