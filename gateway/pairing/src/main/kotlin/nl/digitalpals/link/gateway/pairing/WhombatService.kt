package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.whombat.ActionStart
import nl.digitalpals.link.gateway.whombat.PairingSecret
import nl.digitalpals.link.gateway.whombat.PhoneGuard
import nl.digitalpals.link.gateway.whombat.Readings
import nl.digitalpals.link.gateway.whombat.WhombatEndpoint
import nl.digitalpals.link.gateway.whombat.WhombatEvent
import nl.digitalpals.link.gateway.whombat.WhombatUsbService
import nl.digitalpals.link.gateway.whombat.Action as BoxAction

// Whombat over USB, end to end (gateway/WHOMBAT.md): the owner's opt-in and secret ([WhombatUsb]), the
// endpoint, its listener on the USB tethering address and the live loop's readings and actions
// ([WhombatDevice]). Independent of Link: no Link pairing, token or command takes part, and nothing here
// changes Link's routes, Wi-Fi, mobile data or the process's network binding.

/**
 * The owner turned Whombat over USB on on this Pixel: their own mark, in device-protected storage, so the
 * boot receivers can read it before the first unlock. With Start by itself it keeps Gateway's background
 * service, with or without a Link pairing. Unreadable counts as off.
 */
internal fun whombatOptedIn(context: Context): Boolean = runCatching { AndroidWhombatMarks(context).on() }.getOrDefault(false)

/** What the paired box reads of this Pixel and may ask of it: the live loop's [WhombatDevice]. */
internal interface WhombatPhone {
    fun readings(): Readings
    fun lineIdle(): Boolean
    fun action(action: BoxAction): ActionStart
}

/** The loop's device, made when the box first asks for something. */
internal fun phoneOf(device: () -> WhombatDevice) = object : WhombatPhone {
    override fun readings() = device().readings()
    override fun lineIdle() = device().lineIdle()
    override fun action(action: BoxAction) = device().action(action)
}

/** The secret of [key] for the endpoint. The copy [WhombatKey.secret] gives is wiped at once. */
internal fun secretOf(key: WhombatKey): PairingSecret {
    val bytes = key.secret()
    try {
        return PairingSecret.fromBytes(bytes)
    } finally {
        bytes.fill(0)
    }
}

/** Fixed words for the diagnostic log and Android's log: never a key, an address or a request. */
internal fun whombatLog(line: String) {
    DiagnosticLog.add(line)
    try { Log.i(WhombatUsb.TAG, line) } catch (_: RuntimeException) { /* JVM tests without Android's log */ }
}

/** Each word at most once per [everyMillis]: a box or a peer that repeats itself never fills the diagnostic log. */
internal class Throttle(private val clock: () -> Long, private val everyMillis: Long = 5 * 60_000L) {
    private val last = HashMap<String, Long>()

    @Synchronized fun due(word: String): Boolean {
        val now = clock()
        val at = last[word]
        if (at != null && now - at in 0 until everyMillis) return false
        last[word] = now
        return true
    }
}

/**
 * The Android side of the USB endpoint: the pairing from [WhombatUsb], the readings, the line and the
 * actions from the live loop ([WhombatPhone]). A callback after a reply counts only for the secret that is
 * still the active one: the active key is read again, its secret compared with the one the box used (in
 * constant time), and that key's own generation is passed on. So a reply to a code the owner has replaced
 * since never marks the new one as seen or ends it, whatever is cached.
 */
internal class PixelWhombatService(
    private val pairing: WhombatPairing,
    private val phone: WhombatPhone,
    private val log: (String) -> Unit = ::whombatLog,
    clock: () -> Long = SystemClock::elapsedRealtime,
) : WhombatUsbService {
    private class Cached(val generation: Long, val secret: PairingSecret)

    /** The active secret by its generation, so a request doesn't derive it again. Never used for a callback. */
    @Volatile private var cached: Cached? = null
    private val quiet = Throttle(clock)

    override fun handoff(wrap: (ByteArray) -> ByteArray) = pairing.handoff(wrap)

    override fun pairing(): PairingSecret? {
        val key = pairing.active()
        if (key == null) {
            cached = null
            return null
        }
        cached?.takeIf { it.generation == key.generation }?.let { return it.secret }
        return secretOf(key).also { cached = Cached(key.generation, it) }
    }

    override fun readings(): Readings = phone.readings()

    override fun lineIdle(): Boolean = phone.lineIdle()

    override fun action(action: BoxAction): ActionStart = phone.action(action)

    override fun exchanged(authenticated: PairingSecret) {
        generationOf(authenticated)?.let(pairing::exchanged)
    }

    override fun unpaired(authenticated: PairingSecret) {
        generationOf(authenticated)?.let(pairing::unpaired)
    }

    override fun event(event: WhombatEvent) {
        // Each request gives a challenge and an exchange: only what goes wrong, or ends, is worth a line.
        if (event == WhombatEvent.CHALLENGE || event == WhombatEvent.EXCHANGE) return
        val word = event.name.lowercase()
        if (quiet.due(word)) log("whombat usb: $word")
    }

    /** The active key's generation when [authenticated] is its secret; null for an old, ended or unreadable one. */
    private fun generationOf(authenticated: PairingSecret): Long? {
        val key = try { pairing.active() } catch (_: Exception) { null } ?: return null
        val current = try { secretOf(key) } catch (_: Exception) { return null }
        return key.generation.takeIf { current == authenticated }
    }
}

/** Follows [UsbControl.onChange] after whatever already follows it; closing takes [listener] out again. */
internal fun UsbControl.follow(listener: (UsbReport) -> Unit): AutoCloseable {
    val before = onChange
    val chained: (UsbReport) -> Unit = { report ->
        try { before?.invoke(report) } finally { listener(report) }
    }
    onChange = chained
    return AutoCloseable { if (onChange === chained) onChange = before }
}

/**
 * Whombat over USB while Gateway's loop runs (its screen, or its background service with Start by itself,
 * also before the first unlock): the endpoint ([WhombatEndpoint]) and its listener ([WhombatListener]) on
 * this Pixel's USB tethering address, following [WhombatPairing] and USB tethering's reports.
 *
 * - The listener runs only while the owner's opt-in has a secret that opens, and stops with the loop.
 * - Turned off, unpaired by the box or a new code: the listener closes every connection, and the
 *   endpoint drops the old pairing's challenges, slow-down and backup guard. A new code starts afresh.
 * - The first read in a new process is no change: the backup guard the box held before stays.
 * - A secret that can't be read is read again every 30 seconds while the loop runs.
 *
 * [start] and [stop] return at once, on any thread; the work runs in order on a thread of its own, never
 * on the main thread (reading the secret may use Android Keystore). Nothing here logs a key or an address.
 */
internal class WhombatBridge(
    private val pairing: WhombatPairing,
    phone: WhombatPhone,
    /** USB tethering's backup guard ([UsbControl.phoneGuard]): a box's hold counts before its reply goes out. */
    guard: PhoneGuard,
    /** Reads storage once and puts USB tethering in step with the owner's choice ([WhombatUsb.load]). */
    private val load: () -> Unit,
    /** USB tethering's last report ([UsbControl.report]). */
    private val report: () -> UsbReport,
    /** Follows USB tethering's reports (`UsbControl.follow`) until closed. */
    private val follow: ((UsbReport) -> Unit) -> AutoCloseable,
    /** The owner turned Whombat over USB on or off, or the box ended it: the background service may change. */
    private val optedIn: (Boolean) -> Unit = {},
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    listenerFor: (WhombatEndpoint) -> WhombatListener = ::WhombatListener,
    private val work: ScheduledExecutorService = shared,
    private val log: (String) -> Unit = ::whombatLog,
    private val retryMillis: Long = WhombatUsb.RETRY_MILLIS,
) {
    val service = PixelWhombatService(pairing, phone, log, elapsed)
    val endpoint = WhombatEndpoint(service, elapsed, guard = guard)
    val listener: WhombatListener = listenerFor(endpoint)
    private val quiet = Throttle(elapsed)

    /** The loop runs. */
    @Volatile private var wanted = false

    // Everything below only on [work].
    private var running = false
    private var watch: AutoCloseable? = null
    private var reports: AutoCloseable? = null
    private var retry: ScheduledFuture<*>? = null
    private var serving = false
    /** The key id of the pairing the endpoint last served: another one, or none while off, is a real change. */
    private var known: String? = null
    /** On (or on but unreadable) as last seen; null before the first read. */
    private var opted: Boolean? = null

    init {
        listener.onEvent = { event ->
            val word = event.name.lowercase()
            if (quiet.due(word)) log("whombat usb: $word")
        }
    }

    /** Gateway's loop started: listen once Whombat over USB is on with a secret. */
    fun start() {
        wanted = true
        post(::apply)
    }

    /** Gateway's loop stopped: the listener and its connections close. The endpoint's state stays. */
    fun stop() {
        wanted = false
        post(::apply)
    }

    private fun post(block: () -> Unit) {
        try {
            work.execute { try { block() } catch (_: Exception) {} }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun apply() {
        if (!wanted) return halt()
        if (!running) {
            running = true
            watch = pairing.observe { post(::check) }
            reports = try { follow { report -> listener.update(report) } } catch (_: Exception) { null }
            try { load() } catch (_: Exception) {}
        }
        check()
    }

    private fun halt() {
        if (!running) return
        running = false
        cancelRetry()
        quietly { watch?.close() }
        watch = null
        quietly { reports?.close() }
        reports = null
        if (serving) {
            serving = false
            listener.stop()
        }
    }

    /** Follows the pairing: on [work] only. */
    private fun check() {
        if (!running) return
        cancelRetry()
        val state = pairing.view().state
        noteOptIn(state)
        val current = try { service.pairing()?.keyId } catch (_: Exception) { null }
        val before = known
        // A new code, turned off or unpaired: the old pairing's challenges, slow-down and hold end with it.
        if (before != null && current != before && (current != null || state == WhombatState.off)) {
            revoke()
            endpoint.reset()
            known = null
        }
        if (current == null) {
            revoke()
            // On, but its secret can't be read yet: read it again, never in a tight loop.
            if (state != WhombatState.off) scheduleRetry()
            return
        }
        known = current
        if (!serving) {
            serving = true
            listener.start(report())
        }
    }

    private fun revoke() {
        if (!serving) return
        serving = false
        listener.revoke()
    }

    private fun noteOptIn(state: WhombatState) {
        if (state == WhombatState.loading) return
        val now = state != WhombatState.off
        val was = opted
        opted = now
        if (was != null && was != now) quietly { optedIn(now) }
    }

    private fun scheduleRetry() {
        retry = try {
            work.schedule({ try { check() } catch (_: Exception) {} }, retryMillis, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun cancelRetry() {
        retry?.cancel(false)
        retry = null
    }

    private inline fun quietly(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }

    private companion object {
        /** One thread for every bridge: reading the secret and following the pairing, in order. */
        val shared: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "link-whombat-usb").apply { isDaemon = true }
        }
    }
}
