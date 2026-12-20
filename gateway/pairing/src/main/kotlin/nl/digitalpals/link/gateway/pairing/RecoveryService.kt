package nl.digitalpals.link.gateway.pairing

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import nl.digitalpals.link.gateway.Pairing
import nl.digitalpals.link.gateway.PairingLocked
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.contract.Routes

internal enum class BootAction { resume, locked, manual, pairAgain, missing, pending }

/** Start by itself, as this Pixel saved it. Unreadable counts as off. */
internal fun startByItself(app: Context) = runCatching { AndroidSettings(app).read().automatic }.getOrDefault(false)

/**
 * What a start-up does with the saved pairing and Start by itself ([automatic]). The pairing is
 * readable from boot; only one kept from before 0.10.0 waits for the first unlock ([BootAction.locked]).
 * [automatic] is asked after [read]: reading a kept pairing carries its choices over to this Pixel.
 */
internal fun decide(automatic: () -> Boolean, read: () -> Pairing?): BootAction {
    val pair = try {
        read()
    } catch (_: PairingLocked) {
        return BootAction.locked
    } catch (_: Exception) {
        return BootAction.manual
    } ?: return BootAction.missing
    return when {
        pair.changed -> BootAction.pairAgain
        pair.pending -> BootAction.pending
        automatic() -> BootAction.resume
        else -> BootAction.manual
    }
}

/**
 * Whombat over USB with Start by itself: the service starts for it whatever the Link pairing's state, which
 * the service's own checks then tell as usual. Link's routes stay as Link's own check finds them.
 */
internal fun startsForWhombat(app: Context, whombat: Boolean) = whombat && startByItself(app)

/**
 * BOOT_COMPLETED (after the first unlock) and MY_PACKAGE_REPLACED (after an in-place update).
 * Reading the pairing here also moves one kept from 0.8.0 or 0.9.x. Starts the service unless it runs.
 */
class AfterUnlock : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // An update can also reopen the activity behind the lock screen. It may stop before its first poll.
        val replaced = action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (RecoveryService.running || (!replaced && GatewayLoop.visible())) return
        val link = Notices.pairingExists(context)
        if (!link && !whombatOptedIn(context)) return
        val app = context.applicationContext
        val result = goAsync()
        SmsRuntime.receipts.execute {
            try {
                handle(app, replaced, link) { SmsRuntime.pairing(app).read() }
            } finally { result?.finish() }
        }
    }

    /** [link]: a Link pairing may exist; [whombat]: Whombat over USB is on. */
    internal fun handle(app: Context, replaced: Boolean = false, link: Boolean = true,
                        whombat: Boolean = whombatOptedIn(app), read: () -> Pairing?) {
        val action = if (link) decide({ startByItself(app) }, read) else null
        val trigger = if (replaced) BootLog.Trigger.replaced else BootLog.Trigger.boot
        if (action != BootAction.resume && startsForWhombat(app, whombat)) {
            if (action == BootAction.missing) Notices.remember(app, false)
            RecoveryService.start(app, trigger)
            return
        }
        when (action) {
            BootAction.resume -> RecoveryService.start(app, trigger)
            BootAction.locked -> if (replaced) Notices.closed(app) else Notices.restarted(app)
            BootAction.pending -> if (!replaced) Notices.restarted(app)
            BootAction.manual -> Notices.closed(app)
            BootAction.pairAgain -> Notices.pairAgain(app)
            BootAction.missing -> {
                Notices.remember(app, false)
                Notices.clear(app)
            }
            null -> {}
        }
    }
}

/**
 * The single background poller, from boot when Start by itself is on. No commands, saved work or
 * redelivered intents. On process loss Android may restart this service with a null intent. The
 * loop checks consent before each background poll and starts with neither route admitted.
 */
class RecoveryService : Service() {
    private val loop by lazy { GatewayLoop.get(this) }
    private var attached = false
    private var shown: Running? = null
    /** An ended or unreadable Link pairing was told while the service stays for Whombat over USB. */
    private var told = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (attached) {
            loop.refresh(force = true)
            return START_STICKY
        }
        try {
            foreground(Running.checking)
        } catch (_: RuntimeException) {
            takeTrigger()
            stopSelf(startId)
            if (!GatewayLoop.visible()) Notices.closed(this)
            return START_NOT_STICKY
        }
        Notices.clear(this)
        attached = true
        running = true
        BootLog.started(takeTrigger() ?: BootLog.Trigger.restarted, !Device.unlocked(this))
        loop.attach(this)
        return START_STICKY
    }

    internal fun report(facts: Facts, visible: Boolean) {
        // Rejection erases the pairing before the loop reads local state. A network
        // change can supersede that poll, leaving only its setup note.
        val ended = facts.state == State.rejected || facts.state == State.changed || facts.saved == Saved.changed ||
            facts.saved == Saved.none && (facts.note == SetupNote.ended || facts.note == SetupNote.simChanged)
        if (ended || !facts.locked && (facts.saved != Saved.paired || !facts.recovery.automatic || facts.damaged)) {
            if (!visible && !told) {
                if (ended) Notices.pairAgain(this)
                else if (facts.damaged) Notices.closed(this)
            }
            // Whombat over USB keeps running with Start by itself; Link's routes stay off as its check found them.
            if (!facts.whombat || !facts.recovery.automatic) {
                stopSelf()
                return
            }
            // Told once while it stays: a dismissed reminder doesn't come back with every check.
            if (!visible && (ended || facts.damaged)) told = true
            foreground(if (facts.saved == Saved.pending) Running.whombatPending else Running.whombat)
            return
        }
        told = false
        foreground(running(facts))
    }

    private fun foreground(kind: Running) {
        if (shown == kind) return
        startForeground(2, Notices.monitor(this, kind), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        shown = kind
    }

    override fun onDestroy() {
        if (attached) loop.detach(this)
        running = false
        super.onDestroy()
    }

    internal companion object {
        /** The service runs in this process. */
        @Volatile var running = false
            private set
        /** Who asked for the next start. Never sent in the intent: the service reads none. */
        private var trigger: BootLog.Trigger? = null

        @Synchronized fun takeTrigger(): BootLog.Trigger? = trigger.also { trigger = null }

        /** A launch behind the keyguard may never resume. Read only local state, even if the activity stops. */
        fun lockedLaunch(app: Context) {
            if (running) return
            SmsRuntime.receipts.execute {
                val action = decide({ startByItself(app) }) { SmsRuntime.pairing(app).read() }
                if (action == BootAction.resume || startsForWhombat(app, whombatOptedIn(app))) {
                    start(app, BootLog.Trigger.screen)
                }
            }
        }

        // The launcher, the update receiver and the screen can all arrive before Android delivers the first start.
        @Synchronized fun start(app: Context, why: BootLog.Trigger) {
            if (running || trigger != null) return
            trigger = why
            try {
                checkNotNull(app.startForegroundService(Intent(app, RecoveryService::class.java)))
            } catch (_: RuntimeException) {
                // Android may restrict background starts. Keep the manual path.
                trigger = null
                Notices.closed(app)
            }
        }

        /**
         * How long after the service starts a root helper that is still on its way counts as starting
         * rather than needing the owner: su's prompt and the helper's start have 20 s each, then the
         * first voice check and SIP sign-in. After that it needs the owner like any other pause.
         */
        const val STARTING_MILLIS = 2 * 60_000L

        /** The ongoing notice for these facts (design 5.6). */
        internal fun running(facts: Facts): Running = when {
            facts.locked -> Running.locked
            facts.offline -> Running.waiting
            facts.text.saveFailedAt != null || facts.text.failingSince != null -> Running.needsYou
            facts.requested == Routes.OFF -> Running.offAtLink
            // Texts can't work before the first unlock: only calls say whether something needs the owner.
            facts.beforeUnlock -> when {
                !facts.calls -> power(facts) ?: Running.beforeUnlockTexts
                facts.eligible.calls -> power(facts) ?: Running.beforeUnlock
                !facts.recovery.rootAudio -> Running.beforeUnlockShizuku
                facts.helper == Helper.rootFailed -> Running.beforeUnlockHelper
                starting(facts) -> Running.beforeUnlockStarting
                facts.reachable -> Running.needsYou
                else -> Running.checking
            }
            facts.texts && !facts.eligible.sms -> Running.needsYou
            facts.calls && !facts.eligible.calls -> when {
                facts.helper == Helper.rootFailed -> Running.helperFailed
                starting(facts) -> Running.checking
                else -> Running.needsYou
            }
            facts.reachable -> power(facts) ?: Running.working
            else -> power(facts) ?: Running.checking
        }

        /**
         * Heat, power loss or drain, once the routes need nothing else: a route problem says more and
         * Recovery lists both. Advice only: Gateway changes no charging setting.
         */
        private fun power(facts: Facts): Running? = when (facts.battery.alert) {
            PowerAlert.hot -> Running.powerHot
            PowerAlert.unplugged -> Running.powerUnplugged
            PowerAlert.draining -> Running.powerDraining
            null -> null
        }

        /**
         * The root helper is on its way after a restart, an update or a start from the screen: not
         * started yet, or waiting for su or its first connection, for at most [STARTING_MILLIS].
         */
        private fun starting(facts: Facts): Boolean {
            if (facts.helper != Helper.starting && facts.helper != Helper.rootReady) return false
            val start = facts.boot ?: return false
            return facts.now - start.at in 0 until STARTING_MILLIS
        }
    }
}
