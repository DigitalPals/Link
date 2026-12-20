package io.github.sparkcyf.voicesipagent.privileged

import android.content.Context
import android.os.SystemClock

/**
 * The one privileged helper the app talks to, above the shared [IPrivilegedService] interface.
 * With the owner's consent and an su on the phone it runs the helper as root through libsu
 * ([RootConnector]); otherwise, or when su refuses or the root helper never starts, it uses
 * Shizuku ([ShizukuConnector]): unrooted shell, or Shizuku's own root only with the same consent.
 *
 * All Shizuku and su checks the app needs go through here. [status], [rootAvailable] and
 * [rootNeeded] only read: they never prompt, bind or start anything.
 */
class HelperConnection internal constructor(
    private val root: RootConnector,
    private val shizuku: ShizukuConnector,
    private val clock: () -> Long,
    /** Whether airplane mode is on: true, false, or null when not known. */
    private val airplaneOn: () -> Boolean? = { false },
    /** Link's own airplane mode from a reconnect ([MobileReconnect.Mark]). */
    private val reconnectMark: MobileReconnect.Mark = MemoryMark(),
    /** Runs work off the connect callback's thread. */
    private val background: (() -> Unit) -> Unit = { work -> Thread({ work() }, "link-reconnect-end").start() },
    private val log: (String) -> Unit,
) {
    constructor(context: Context, log: (String) -> Unit) :
        this(RootConnector(context, log), ShizukuConnector(context, log), SystemClock::elapsedRealtime,
            MobileReconnect.airplaneMode(context), MobileReconnect.DeviceMark(context), log = log)

    private class MemoryMark : MobileReconnect.Mark {
        @Volatile private var set = false
        override fun isSet() = set
        override fun set() { set = true }
        override fun clear() { set = false }
    }

    /** Held across a reconnect and its end, never with this object's own monitor. */
    private val reconnectLock = Any()

    enum class Mode { ROOT, SHIZUKU }

    enum class State { STOPPED, WAITING, PERMISSION_REQUIRED, PERMISSION_DENIED, BINDING, CONNECTED, ERROR }

    /**
     * What a screen can say about the helper. [ROOT_RUNNING], [ROOT_READY], [STARTING] and
     * [ROOT_FAILED] are root only: the root helper is connected, root is enabled and ready to start
     * when calls are on, the root manager may be asking, or root didn't start the helper (refused,
     * never answered, or stopped) and only the owner can ask again.
     */
    enum class Status { RUNNING, ROOT_RUNNING, ROOT_READY, STARTING, NOT_RUNNING, NEEDS_OK, REFUSED, NOT_RESPONDING, ROOT_FAILED }

    /** Called when either helper transitions to CONNECTED. Never holds work on the callback thread. */
    @Volatile var onConnected: (() -> Unit)? = null

    init {
        root.onConnected = {
            if (started && mode == Mode.ROOT) {
                onConnected?.invoke()
                endCutOffReconnectLater()
            }
        }
        shizuku.addListener { s, _ ->
            if (s == ShizukuConnector.State.CONNECTED && started && mode == Mode.SHIZUKU) {
                onConnected?.invoke()
                endCutOffReconnectLater()
            }
        }
    }

    @Volatile var mode: Mode? = null; private set
    @Volatile private var started = false
    @Volatile private var rootAllowed = false
    private var setupAt: Long? = null

    val service: IPrivilegedService?
        get() = when (mode) {
            Mode.ROOT -> root.service
            Mode.SHIZUKU -> shizuku.service
            null -> null
        }

    val state: State
        get() = when (mode) {
            Mode.ROOT -> when (root.state) {
                RootConnector.State.STOPPED -> State.STOPPED
                RootConnector.State.ASKING, RootConnector.State.BINDING -> State.BINDING
                RootConnector.State.CONNECTED -> State.CONNECTED
                // The next refresh moves to Shizuku.
                RootConnector.State.REFUSED, RootConnector.State.FAILED -> State.WAITING
                RootConnector.State.LOST -> State.ERROR
            }
            Mode.SHIZUKU -> when (shizuku.state) {
                ShizukuConnector.State.STOPPED -> State.STOPPED
                ShizukuConnector.State.SHIZUKU_NOT_RUNNING -> State.WAITING
                ShizukuConnector.State.PERMISSION_REQUIRED -> State.PERMISSION_REQUIRED
                ShizukuConnector.State.PERMISSION_DENIED -> State.PERMISSION_DENIED
                ShizukuConnector.State.BINDING -> State.BINDING
                ShizukuConnector.State.CONNECTED -> State.CONNECTED
                ShizukuConnector.State.ERROR -> State.ERROR
            }
            null -> State.STOPPED
        }

    /**
     * The app may start a helper with this root consent: never where only root could carry calls
     * and the owner hasn't allowed it. The app's own start check. Reads only.
     */
    fun admits(rootAllowed: Boolean): Boolean = rootAllowed || !rootNeeded()

    /**
     * Starts one helper. [rootAllowed] is the owner's consent to root: without it su is never run
     * (so no prompt) and rooted Shizuku is refused. A start never asks su again after a refusal or
     * a failed root start in this process: only the owner does, through [rootConsent] or [requestAccess].
     */
    @Synchronized
    fun start(rootAllowed: Boolean) {
        if (started) return
        started = true
        this.rootAllowed = rootAllowed
        if (rootAllowed && root.usable()) useRoot()
        else useShizuku(when {
            !rootAllowed -> "root not allowed"
            root.suPresent() -> "root refused or failed earlier"
            else -> "no su"
        })
    }

    /**
     * The owner just saved root consent. Turning it on forgets an earlier su refusal or failed root
     * start: su is asked again at the next start, or now when a helper already runs on the Shizuku
     * fallback. Turning it off needs nothing here: the app restarts its helper without root.
     */
    @Synchronized
    fun rootConsent(allowed: Boolean) {
        if (allowed) retryRoot("root turned on")
    }

    /** Rechecks the active helper, and moves to Shizuku once root has refused or failed. */
    @Synchronized
    fun refresh() {
        if (!started) return
        when (mode) {
            Mode.ROOT -> if (root.gaveUp) {
                val why = root.detail
                root.stop()
                useShizuku("root: $why")
            } else root.refresh()
            Mode.SHIZUKU -> shizuku.refresh()
            null -> Unit
        }
    }

    @Synchronized
    fun stop() {
        if (!started && mode == null) return
        started = false
        setupAt = null
        root.stop()
        shizuku.stop()
        mode = null
    }

    /** The active helper still has its grant: a connected root helper, or Shizuku's permission. */
    fun authorized(): Boolean = when (mode) {
        Mode.ROOT -> rootAllowed && root.state == RootConnector.State.CONNECTED
        Mode.SHIZUKU -> shizuku.authorized(rootAllowed)
        null -> false
    }

    /** Authorized and waiting for the helper to connect. A root prompt does not count. */
    fun waitingForHelper(): Boolean = when (mode) {
        Mode.ROOT -> root.state == RootConnector.State.BINDING
        Mode.SHIZUKU -> shizuku.service == null && shizuku.authorized(rootAllowed)
        null -> false
    }

    /** Root only, read only: whether the SIM asks for its PIN at start-up ([SimLock]). Unknown without the root helper. */
    fun simLock(subscription: Int): Int {
        val svc = service ?: return SimLock.UNKNOWN
        if (mode != Mode.ROOT || !authorized() || !verified(svc)) return SimLock.UNKNOWN
        return runCatching { svc.simLock(subscription) }.getOrDefault(SimLock.UNKNOWN)
            .takeIf { it == SimLock.ON || it == SimLock.OFF } ?: SimLock.UNKNOWN
    }

    /** Root only: the charger's [stop, start] levels ([ChargeLevels]), or null without the root helper or the nodes. */
    fun chargeLevels(): IntArray? {
        val svc = rootHelper() ?: return null
        return runCatching { svc.chargeLevels() }.getOrNull()
            ?.takeIf { it.size == 2 && ChargeLevels.valid(it[0], it[1]) }
    }

    /** Root only: writes the charger's two levels. False without the root helper, or when they didn't take. */
    fun setChargeLevels(stop: Int, start: Int): Boolean {
        if (!ChargeLevels.valid(stop, start)) return false
        val svc = rootHelper() ?: return false
        return runCatching { svc.setChargeLevels(stop, start) }.getOrDefault(false)
    }

    /** Root only: whether the root helper runs now and answers as root, so Link's reconnect could work. Starts nothing. */
    fun rootRunning(): Boolean = rootHelper() != null

    /**
     * Root only: airplane mode on for about three seconds and off again ([MobileReconnect]). Blocks
     * for those seconds. False without the root helper, or when it didn't go on and off again.
     *
     * Only from off: an airplane mode the owner turned on, or one that can't be read, is left alone.
     * The mark is saved before the helper is asked and cleared once airplane mode reads off, so a
     * helper or app that dies during the pause leaves it set for [endCutOffReconnect]. Airplane mode
     * that the mark shows is Link's own is turned off first, and the reconnect goes on.
     */
    fun reconnectMobileNetwork(): Boolean = synchronized(reconnectLock) {
        val svc = rootHelper() ?: return false
        if (reconnectMark.isSet() && !endReconnect(svc)) return false
        if (airplaneOn() != false) return false
        if (runCatching { reconnectMark.set() }.isFailure) {
            log("helper: reconnect not started: its mark could not be saved")
            return false
        }
        val done = runCatching { svc.reconnectMobileNetwork() }.getOrDefault(false)
        if (done || airplaneOn() == false) reconnectMark.clear()
        else log("helper: reconnect left airplane mode on; turning it off at the helper's next start")
        done
    }

    /**
     * A reconnect was cut off with airplane mode on (its mark is set): turn it off with the helper
     * that runs now, root or Shizuku, and clear the mark once it reads off. Nothing without the mark.
     */
    fun endCutOffReconnect() = synchronized(reconnectLock) {
        if (!reconnectMark.isSet()) return
        val svc = service?.takeIf { authorized() && verified(it) } ?: return
        if (endReconnect(svc)) log("helper: airplane mode from a cut-off reconnect is off")
    }

    private fun endCutOffReconnectLater() {
        if (reconnectMark.isSet()) background { runCatching { endCutOffReconnect() } }
    }

    /** With the mark set: airplane mode off, then the mark cleared. True once it reads off. */
    private fun endReconnect(svc: IPrivilegedService): Boolean {
        val off = airplaneOn() == false || runCatching { svc.endMobileReconnect() }.getOrDefault(false)
        if (off) reconnectMark.clear()
        return off
    }

    private fun rootHelper(): IPrivilegedService? {
        val svc = service ?: return null
        return svc.takeIf { mode == Mode.ROOT && authorized() && verified(it) }
    }

    /** [svc] runs as the identity the active path promised: UID 0 for root, Shizuku's own UID otherwise. */
    fun verified(svc: IPrivilegedService): Boolean {
        val uid = runCatching { svc.uid }.getOrNull() ?: return false
        return when (mode) {
            Mode.ROOT -> rootAllowed && uid == RootConnector.ROOT_UID
            Mode.SHIZUKU -> uid == shizuku.serverUid() && ShizukuConnector.allowedHelper(uid, rootAllowed)
            null -> false
        }
    }

    /**
     * The helper as a screen should describe it, for the given consent. Reads only. With consent and
     * su, a root helper is [Status.STARTING] until it connects, [Status.ROOT_RUNNING] once
     * connected, and [Status.ROOT_READY] when usable before a voice session starts; once root has
     * refused, failed or stopped it is [Status.ROOT_FAILED] unless Shizuku carries calls instead.
     */
    fun status(rootAllowed: Boolean): Status {
        val presence = shizuku.presence()
        if (!rootAllowed || !root.suPresent()) return shizukuStatus(presence)
        if (started && mode == Mode.ROOT) when (root.state) {
            RootConnector.State.ASKING, RootConnector.State.BINDING -> return Status.STARTING
            RootConnector.State.CONNECTED -> return Status.ROOT_RUNNING
            RootConnector.State.LOST -> return Status.ROOT_FAILED
            RootConnector.State.STOPPED, RootConnector.State.REFUSED, RootConnector.State.FAILED -> Unit
        }
        if (root.usable()) return Status.ROOT_READY
        val shizukuUsable = presence == ShizukuConnector.Presence.SHELL || presence == ShizukuConnector.Presence.ROOT
        return if (shizukuUsable) shizukuStatus(presence) else Status.ROOT_FAILED
    }

    private fun shizukuStatus(presence: ShizukuConnector.Presence) = when (presence) {
        ShizukuConnector.Presence.NOT_RUNNING -> Status.NOT_RUNNING
        ShizukuConnector.Presence.UNSUPPORTED -> Status.NOT_RESPONDING
        ShizukuConnector.Presence.NEEDS_OK -> Status.NEEDS_OK
        ShizukuConnector.Presence.REFUSED -> Status.REFUSED
        ShizukuConnector.Presence.SHELL, ShizukuConnector.Presence.ROOT, ShizukuConnector.Presence.OTHER ->
            if (started && mode == Mode.SHIZUKU && shizuku.state == ShizukuConnector.State.ERROR) Status.NOT_RESPONDING
            else Status.RUNNING
    }

    /** Root could run the helper here: su is present, or Shizuku itself runs as root. Reads only. */
    fun rootAvailable(): Boolean = root.suPresent() || shizuku.serverUid() == RootConnector.ROOT_UID

    /** Calls need root consent: root is available and unrooted Shizuku isn't running and allowed. */
    fun rootNeeded(): Boolean = rootAvailable() && shizuku.presence() != ShizukuConnector.Presence.SHELL

    /**
     * The owner asked to allow the helper. With root consent ([allowRoot], as the screen showed it)
     * and su: ask su again after a refusal, or start a root helper that never started or stopped.
     * Otherwise show Shizuku's own prompt. Never grants anything, and never interrupts a root prompt
     * or a connected root helper.
     */
    @Synchronized
    fun requestAccess(allowRoot: Boolean) {
        if (allowRoot && root.suPresent()) retryRoot("root asked again") else shizuku.prompt()
    }

    /** Forgets a root refusal or failure, and moves a running helper back to root when it has none. */
    private fun retryRoot(why: String) {
        root.retry()
        if (!started || !rootAllowed || !root.usable()) return
        val withoutRoot = mode == Mode.SHIZUKU || root.gaveUp || root.state == RootConnector.State.LOST
        if (!withoutRoot) return
        log("helper: $why")
        shizuku.stop()
        root.stop()
        useRoot()
    }

    /**
     * With root and consent, sets up call control and the Telecom companion entry when the helper
     * reports either [missing] (for example after a restart cleared the entry). Never during a call,
     * never through Shizuku, and at most once a minute. Returns null when nothing was attempted.
     */
    fun ensureCallAccess(svc: IPrivilegedService, packageName: String, missing: Boolean, busy: Boolean): CallAccessResult? {
        synchronized(this) {
            if (!started || mode != Mode.ROOT || !rootAllowed || !missing || busy ||
                root.state != RootConnector.State.CONNECTED || svc !== root.service) return null
            val now = clock()
            setupAt?.let { if (now - it in 0 until SETUP_INTERVAL_MILLIS) return null }
            setupAt = now
        }
        // The helper runs a few short commands: keep the lock free meanwhile.
        return runCatching { CallAccessResult.fromBundle(svc.setUpCallAccess(packageName)) }
            .onSuccess { log("helper: call access ${it.summary()}") }
            .onFailure { log("helper: call access setup failed: ${it.message}") }
            .getOrNull()
    }

    private fun useRoot() {
        mode = Mode.ROOT
        log("helper: root")
        root.start()
    }

    private fun useShizuku(why: String) {
        mode = Mode.SHIZUKU
        log("helper: Shizuku ($why)")
        shizuku.start(rootAllowed)
    }

    companion object {
        const val SETUP_INTERVAL_MILLIS = 60_000L
    }
}
