package nl.digitalpals.link.gateway.pairing

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import nl.digitalpals.link.gateway.whombat.Action
import nl.digitalpals.link.gateway.whombat.ActionOutcome
import nl.digitalpals.link.gateway.whombat.ActionStart
import nl.digitalpals.link.gateway.whombat.PairingSecret
import nl.digitalpals.link.gateway.whombat.Readings
import nl.digitalpals.link.gateway.whombat.WhombatUsbService

// Made-up networks: Android's default USB tethering subnet for this Pixel, documentation ranges for the rest.
internal const val PIXEL_USB = "192.168.42.129/24"
internal const val BOX = "192.168.42.10"

/** An IPv4 literal; never a name lookup. */
internal fun v4(literal: String): Inet4Address {
    require(literal.matches(Regex("""[0-9.]+""")))
    return InetAddress.getByName(literal) as Inet4Address
}

internal fun usbReport(
    tethered: Boolean = true,
    host: Boolean? = true,
    iface: String? = "ncm0",
    address: String? = PIXEL_USB,
) = UsbReport(
    enabled = true,
    phase = if (tethered) UsbPhase.on else UsbPhase.waitingForUsb,
    host = host,
    tethered = tethered,
    iface = iface.takeIf { tethered },
    address = address.takeIf { tethered },
    upstream = if (tethered) Upstream.cellular else Upstream.none,
)

internal fun iface(
    name: String,
    cidr: String,
    index: Int = 7,
    up: Boolean = true,
    loopback: Boolean = false,
    pointToPoint: Boolean = false,
): UsbIface {
    val (address, prefix) = cidr.split('/')
    return UsbIface(name, index, up, loopback, pointToPoint, listOf(v4(address) to prefix.toInt()))
}

internal val USB_IFACE = iface("ncm0", PIXEL_USB, index = 7)
internal val WIFI = iface("wlan0", "10.100.0.42/16", index = 3)
internal val LOOPBACK = iface("lo", "127.0.0.1/8", index = 1, loopback = true)
internal val MOBILE = iface("rmnet_data0", "198.51.100.6/30", index = 9, pointToPoint = true)

/** The interfaces a test sets; null reads as unreadable. */
internal class FakeInterfaces(@Volatile var now: List<UsbIface>? = listOf(LOOPBACK, WIFI, MOBILE, USB_IFACE)) : UsbInterfaces {
    val reads = AtomicInteger()
    override fun snapshot(): List<UsbIface>? {
        reads.incrementAndGet()
        return now
    }
}

/**
 * Real sockets on loopback that say what the kernel would on the Pixel: each accepted connection
 * arrived at the binding's address and port from [peer]. One [Opened] per socket opened.
 */
internal class LoopbackSockets : UsbSockets {
    class Opened(val binding: UsbBinding, val server: ServerSocket) {
        val port get() = server.localPort
    }

    val opened = CopyOnWriteArrayList<Opened>()
    /** The peer the next connections claim. */
    @Volatile var peer: InetAddress = v4(BOX)
    /** The local address the next connections claim; null: the binding's. */
    @Volatile var local: InetSocketAddress? = null
    /** This many listens fail before one works. */
    val failListens = AtomicInteger()
    @Volatile var refuseInterface = false
    /** This many accepts fail (the socket stays open) before they work again. */
    val failAccepts = AtomicInteger()
    /** Set: each listen waits for it first. */
    @Volatile var gate: CountDownLatch? = null
    val listens = AtomicInteger()

    override fun listen(binding: UsbBinding, port: Int, backlog: Int): UsbServer {
        listens.incrementAndGet()
        gate?.await(10, TimeUnit.SECONDS)
        if (refuseInterface) throw InterfaceBindingRefused(SocketException("EPERM"))
        if (failListens.getAndUpdate { maxOf(0, it - 1) } > 0) throw SocketException("EADDRNOTAVAIL")
        val server = ServerSocket()
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), backlog)
        opened += Opened(binding, server)
        return object : UsbServer {
            override fun accept(): UsbAccepted {
                if (failAccepts.getAndUpdate { maxOf(0, it - 1) } > 0) throw IOException("EMFILE")
                val s = server.accept()
                return UsbAccepted(s, local ?: InetSocketAddress(binding.address, port), InetSocketAddress(peer, s.port))
            }

            override fun close() = server.close()
        }
    }

    fun last() = opened.last()
}

/** Waits for [condition], up to [ms]. */
internal fun eventually(ms: Long = 5_000, what: String = "condition", condition: () -> Boolean) {
    val deadline = System.nanoTime() + ms * 1_000_000
    while (!condition()) {
        if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $what")
        Thread.sleep(5)
    }
}

/** Connects to a loopback port and reads what comes back until the end, within [ms]. */
internal fun exchange(port: Int, request: ByteArray?, ms: Int = 5_000): String = Socket().use { s ->
    s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), ms)
    s.soTimeout = ms
    if (request != null) s.getOutputStream().apply { write(request); flush() }
    String(s.getInputStream().readBytes(), Charsets.ISO_8859_1)
}

/** Whether the peer ended the connection without a byte, within [ms]. */
internal fun closedUnread(socket: Socket, ms: Int = 5_000): Boolean {
    socket.soTimeout = ms
    return try {
        socket.getInputStream().read() == -1
    } catch (_: SocketException) {
        true // reset
    }
}

internal fun post(path: String, json: String): ByteArray {
    val body = json.toByteArray()
    return ("POST $path HTTP/1.1\r\nHost: pixel\r\nContent-Type: application/json\r\n" +
        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1) + body
}

/** Whombat over USB on with [pairing]; nothing else answers. */
internal class PairedService(private val pairing: PairingSecret) : WhombatUsbService {
    override fun pairing() = pairing
    override fun readings(): Readings = throw IllegalStateException("not read in these tests")
    override fun lineIdle() = false
    override fun action(action: Action): ActionStart = ActionStart.Refuse(ActionOutcome.UNSUPPORTED)
    override fun unpaired(authenticated: PairingSecret) {}
}
