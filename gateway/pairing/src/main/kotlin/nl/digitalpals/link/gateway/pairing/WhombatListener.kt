package nl.digitalpals.link.gateway.pairing

import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import nl.digitalpals.link.gateway.whombat.WhombatEndpoint
import nl.digitalpals.link.gateway.whombat.WhombatUsb

/** What the listener does now. */
enum class ListenerPhase {
    /** Not started, or stopped: Whombat over USB is off, or its pairing ended. */
    off,
    /** Started, without a USB network to listen on yet; [ListenerState.why] says what it waits for (null: looking). */
    waiting,
    /**
     * The report's network isn't one it may listen on; [ListenerState.why] says why. An overlap with
     * another network is checked again every 30 s, anything else at the next report that changes it.
     */
    refused,
    /** Opening the socket or accepting failed: it tries again after a wait that grows. */
    retrying,
    /** Listening on this Pixel's USB address only. */
    listening,
}

/** The listener's state in fixed words: never an address, an interface name or a peer. */
data class ListenerState(val phase: ListenerPhase, val why: UsbRefusal? = null)

/** What happened, in fixed words only, for the diagnostic log. */
enum class ListenerEvent {
    /** A listening socket opened on the USB address. */
    LISTENING,
    /** The listening socket and its connections closed (stopped, revoked, USB gone or changed). */
    CLOSED,
    /** The socket couldn't be opened; tries again. */
    OPEN_FAILED,
    /** The kernel refused to bind the socket to the USB interface; nothing listens, tries again. */
    INTERFACE_BINDING_REFUSED,
    /** Accepting failed; the socket is opened again. */
    ACCEPT_FAILED,
    /** A connection from outside the USB subnet, or to another address, was closed unread. */
    FOREIGN_PEER,
    /** A connection beyond the limit was closed at once. */
    BUSY,
}

/** The listener's waits and limits; tests shorten them. */
internal class ListenerTiming(
    val firstRetryMs: Long = 1_000,
    val maxRetryMs: Long = 60_000,
    /** While listening, or refused: how often the live interfaces are checked again. */
    val recheckMs: Long = 30_000,
    val backlog: Int = 8,
    val maxConnections: Int = WhombatUsb.MAX_CONNECTIONS,
)

/**
 * Whombat over USB's listener (Whombat's docs/link-gateway-protocol.md 2.1): listens on this
 * Pixel's own USB tethering address and port [WhombatUsb.PORT] only, accepts connections only from
 * that interface's subnet, and hands each one to [WhombatEndpoint.serve] on a thread of its own.
 * Never on Wi-Fi, mobile data, loopback or the wildcard address. It never changes the process's
 * network binding, Wi-Fi, mobile data or tethering ([AndroidUsbSockets] says how it copes with
 * Link binding the process to Wi-Fi).
 *
 * - At most [WhombatUsb.MAX_CONNECTIONS] connections at once, each on its own thread; one more is
 *   closed at once, unread. No queue, no pool that grows.
 * - It follows the [UsbReport]s: it listens while one shows a tethered USB interface with this
 *   Pixel's own address and the kernel shows that interface up with exactly that address and no
 *   other interface in its subnet ([UsbNetwork.resolve]); it checks again every 30 s.
 * - When the USB host goes, tethering stops or the interface or address changes, it closes the
 *   listening socket and every connection, and opens a new socket for the new address. A socket
 *   opened for an earlier state is closed as soon as it opens.
 * - A socket that can't be opened, or stops accepting, is opened again after 1 s, then after waits
 *   that double up to a minute.
 *
 * Every call returns at once and is safe on any thread. [onState] and [onEvent] run in order on the
 * listener's own thread: keep them quick. Nothing here logs, and nothing it reports holds an address,
 * an interface name, a key or a request.
 *
 * Wiring it, one per process, next to [UsbControl]:
 * ```
 * val listener = WhombatListener(endpoint)
 * listener.onEvent = { log("whombat usb: ${it.name}") }
 * // Whombat over USB on, with a pairing:
 * listener.start(usb.report)
 * // In UsbControl.onChange (chained with any other listener of it):
 * listener.update(report)
 * // Whombat over USB off:            listener.stop(); endpoint.reset()
 * // The box unpaired or a new code:  listener.revoke(); endpoint.reset(); start(report) again once paired
 * ```
 * It needs UsbControl's reports with tethering read (USB.md): while Gateway's USB tethering is off,
 * reports carry no address and nothing listens.
 */
class WhombatListener internal constructor(
    private val serve: (Socket) -> Unit,
    private val sockets: UsbSockets,
    private val interfaces: UsbInterfaces,
    private val timing: ListenerTiming,
    private val port: Int,
) {
    constructor(endpoint: WhombatEndpoint) :
        this(endpoint::serve, AndroidUsbSockets, SystemUsbInterfaces, ListenerTiming(), WhombatUsb.PORT)

    /** After every change of [state], in order, on the listener's thread. */
    @Volatile var onState: ((ListenerState) -> Unit)? = null
    /** Each [ListenerEvent], in order, on the listener's thread. */
    @Volatile var onEvent: ((ListenerEvent) -> Unit)? = null

    private val lock = Any()
    private val control = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "whombat-usb-listener").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
        // No thread while there is nothing to do (off, or waiting for a report).
        setKeepAliveTime(30, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    private var started = false
    private var ended = false
    private var report: UsbReport? = null
    /** Bumped by every change that makes an opening socket or a scheduled look stale. */
    private var generation = 0L
    private var pending: ScheduledFuture<*>? = null
    private var active: Active? = null
    private var failures = 0
    /** Connection threads alive, across every socket: never more than the limit. */
    private var workers = 0
    private var current = ListenerState(ListenerPhase.off)

    /** One open listening socket and the connections it accepted. */
    private class Active(val binding: UsbBinding, val server: UsbServer) {
        val connections = HashSet<Socket>()
        var closed = false
    }

    val state: ListenerState get() = synchronized(lock) { current }

    /** Whombat over USB is on with a pairing: listen whenever the reports allow it, starting with [report]. */
    fun start(report: UsbReport) {
        synchronized(lock) {
            if (ended) return
            if (started) return update(report)
            started = true
            this.report = report
            failures = 0
            restart()
        }
    }

    /** A new report (UsbControl.onChange). Only tethering, the host, the interface and the address count. */
    fun update(report: UsbReport) {
        synchronized(lock) {
            val before = this.report
            this.report = report
            if (!started || ended) return
            if (before != null && same(before, report)) return
            failures = 0
            restart()
        }
    }

    /** Whombat over USB turned off: closes the socket and every connection now. Reports are ignored until [start]. */
    fun stop() = halt()

    /**
     * The pairing ended (the box unpaired, or the owner made a new code): closes the socket and every
     * connection now, as [stop]. Call [start] again once a new pairing is on.
     */
    fun revoke() = halt()

    /** For good: as [stop], and the listener's thread ends. */
    fun close() {
        synchronized(lock) {
            if (ended) return
            halt()
            ended = true
        }
        control.shutdownNow()
    }

    private fun halt() {
        synchronized(lock) {
            if (!started) return
            started = false
            generation++
            cancelPending()
            closeActive()
            failures = 0
            setState(ListenerState(ListenerPhase.off))
        }
    }

    private fun same(a: UsbReport, b: UsbReport) =
        a.tethered == b.tethered && (a.host == false) == (b.host == false) && a.iface == b.iface && a.address == b.address

    /** Under the lock: drops what was open and looks afresh. */
    private fun restart() {
        generation++
        cancelPending()
        closeActive()
        setState(ListenerState(ListenerPhase.waiting))
        schedule(0, ::look)
    }

    private fun cancelPending() {
        pending?.cancel(false)
        pending = null
    }

    /** Under the lock. */
    private fun schedule(delayMs: Long, task: (Long) -> Unit) {
        val gen = generation
        pending = try {
            control.schedule({ task(gen) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    /** Under the lock: the next wait after one more failure. */
    private fun backoff(): Long {
        failures++
        val shift = (failures - 1).coerceIn(0, 20)
        return (timing.firstRetryMs shl shift).coerceAtMost(timing.maxRetryMs)
    }

    /** On the listener's thread: whether the report and the interfaces allow listening, and opens when they do. */
    private fun look(gen: Long) {
        val report = synchronized(lock) {
            if (gen != generation || !started) return
            pending = null
            this.report
        } ?: return
        when (val found = UsbNetwork.resolve(report, snapshot())) {
            is UsbResolution.Unusable -> synchronized(lock) {
                if (gen != generation) return
                when {
                    found.why == UsbRefusal.noUsb -> setState(ListenerState(ListenerPhase.waiting, found.why))
                    found.transient -> {
                        setState(ListenerState(ListenerPhase.waiting, found.why))
                        schedule(backoff(), ::look)
                    }
                    else -> {
                        setState(ListenerState(ListenerPhase.refused, found.why))
                        // A Wi-Fi network in the same subnet may leave: look again. Anything else needs a new report.
                        if (found.why == UsbRefusal.overlap) schedule(timing.recheckMs, ::look)
                    }
                }
            }
            is UsbResolution.Usable -> open(gen, found.binding)
        }
    }

    private fun open(gen: Long, binding: UsbBinding) {
        val server = try {
            sockets.listen(binding, port, timing.backlog)
        } catch (e: Exception) {
            synchronized(lock) {
                if (gen != generation) return
                emit(if (e is InterfaceBindingRefused) ListenerEvent.INTERFACE_BINDING_REFUSED else ListenerEvent.OPEN_FAILED)
                setState(ListenerState(ListenerPhase.retrying))
                schedule(backoff(), ::look)
            }
            return
        }
        val opened = synchronized(lock) {
            if (gen != generation || !started) {
                null
            } else {
                Active(binding, server).also {
                    active = it
                    emit(ListenerEvent.LISTENING)
                    setState(ListenerState(ListenerPhase.listening))
                    schedule(timing.recheckMs, ::recheck)
                }
            }
        }
        if (opened == null) {
            // Stopped or changed while it opened: never a stale socket.
            quietly { server.close() }
            return
        }
        val accepting = Thread({ acceptAll(opened) }, "whombat-usb-accept").apply { isDaemon = true }
        try {
            accepting.start()
        } catch (_: Throwable) {
            failed(opened, ListenerEvent.OPEN_FAILED)
        }
    }

    /** On the listener's thread, while listening: the interface still shows the same address and nothing overlaps. */
    private fun recheck(gen: Long) {
        val (report, opened) = synchronized(lock) {
            if (gen != generation || !started) return
            pending = null
            (this.report ?: return) to (active ?: return)
        }
        val found = UsbNetwork.resolve(report, snapshot())
        synchronized(lock) {
            if (gen != generation || active !== opened) return
            val still = found is UsbResolution.Usable && found.binding == opened.binding
            // Interfaces that couldn't be read this once don't end a socket that works.
            val unread = found is UsbResolution.Unusable && found.why == UsbRefusal.unreadable
            if (still || unread) schedule(timing.recheckMs, ::recheck) else restart()
        }
    }

    private fun snapshot(): List<UsbIface>? = try { interfaces.snapshot() } catch (_: Exception) { null }

    private fun acceptAll(opened: Active) {
        while (true) {
            val got = try {
                opened.server.accept()
            } catch (_: Throwable) {
                failed(opened, ListenerEvent.ACCEPT_FAILED)
                return
            }
            try {
                take(opened, got)
            } catch (_: Throwable) {
                quietly { got.socket.close() }
            }
        }
    }

    /** A socket that failed while in use: closed, and opened again after a wait. One closed on purpose stays closed. */
    private fun failed(opened: Active, event: ListenerEvent) {
        synchronized(lock) {
            if (active !== opened || opened.closed) return
            emit(event)
            generation++
            cancelPending()
            closeActive()
            setState(ListenerState(ListenerPhase.retrying))
            schedule(backoff(), ::look)
        }
    }

    private fun take(opened: Active, got: UsbAccepted) {
        val socket = got.socket
        val local = got.local
        val refusal: ListenerEvent? = synchronized(lock) {
            val binding = opened.binding
            when {
                active !== opened || opened.closed -> ListenerEvent.CLOSED
                // Bound to the address and interface already; checked again, as cheaply as it is.
                local == null || local.address != binding.address || local.port != port ||
                    !binding.accepts(got.peer?.address) -> ListenerEvent.FOREIGN_PEER
                workers >= timing.maxConnections -> ListenerEvent.BUSY
                else -> {
                    workers++
                    opened.connections += socket
                    failures = 0
                    null
                }
            }
        }
        if (refusal != null) {
            quietly { socket.close() }
            if (refusal != ListenerEvent.CLOSED) synchronized(lock) { emit(refusal) }
            return
        }
        val worker = Thread({ serveOne(opened, socket) }, "whombat-usb-connection").apply { isDaemon = true }
        try {
            worker.start()
        } catch (_: Throwable) {
            done(opened, socket)
            synchronized(lock) { emit(ListenerEvent.BUSY) }
        }
    }

    private fun serveOne(opened: Active, socket: Socket) {
        try {
            serve(socket)
        } catch (_: Exception) {
        } finally {
            done(opened, socket)
        }
    }

    private fun done(opened: Active, socket: Socket) {
        quietly { socket.close() }
        synchronized(lock) {
            if (opened.connections.remove(socket)) workers--
        }
    }

    /** Under the lock: closes the socket and every connection it accepted; their threads end on their own. */
    private fun closeActive() {
        val opened = active ?: return
        active = null
        opened.closed = true
        quietly { opened.server.close() }
        for (s in opened.connections.toList()) quietly { s.close() }
        emit(ListenerEvent.CLOSED)
    }

    /** Under the lock, so states go out in the order they happened. */
    private fun setState(state: ListenerState) {
        if (state == current) return
        current = state
        post { onState?.invoke(state) }
    }

    /** Under the lock. */
    private fun emit(event: ListenerEvent) = post { onEvent?.invoke(event) }

    private fun post(block: () -> Unit) {
        try {
            control.execute { quietly(block) }
        } catch (_: RejectedExecutionException) {
        }
    }

    private inline fun quietly(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }
}
