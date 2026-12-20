package nl.digitalpals.link.gateway.pairing

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import nl.digitalpals.link.gateway.whombat.PairingSecret
import nl.digitalpals.link.gateway.whombat.WhombatEndpoint
import nl.digitalpals.link.gateway.whombat.WhombatUsb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The listener over real loopback sockets, with the USB interfaces and the kernel's addresses injected. */
class WhombatListenerTest {
    private val interfaces = FakeInterfaces()
    private val sockets = LoopbackSockets()
    private val timing = ListenerTiming(firstRetryMs = 10, maxRetryMs = 40, recheckMs = 50)
    private val events = CopyOnWriteArrayList<ListenerEvent>()
    private val states = CopyOnWriteArrayList<ListenerState>()
    private val made = CopyOnWriteArrayList<WhombatListener>()
    private val loopback = InetAddress.getLoopbackAddress()

    @After fun end() = made.forEach { it.close() }

    private fun listener(serve: (Socket) -> Unit) =
        WhombatListener(serve, sockets, interfaces, timing, WhombatUsb.PORT).also {
            it.onEvent = { e -> events += e }
            it.onState = { s -> states += s }
            made += it
        }

    private fun WhombatListener.awaitState(phase: ListenerPhase, why: UsbRefusal? = null) =
        eventually(what = "$phase $why") { state == ListenerState(phase, why) }

    private fun connect(port: Int = sockets.last().port) = Socket(loopback, port)

    /** Holds each connection until [release]; counts them. */
    private class Holding {
        val release = CountDownLatch(1)
        val total = AtomicInteger()
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val ended = AtomicInteger()

        fun serve(socket: Socket) {
            total.incrementAndGet()
            peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                // Blocks like the endpoint's read: ends when released or when the socket is closed under it.
                socket.soTimeout = 10_000
                while (release.count > 0) {
                    if (socket.getInputStream().read() < 0) break
                }
            } catch (_: IOException) {
            } finally {
                running.decrementAndGet()
                ended.incrementAndGet()
                socket.close()
            }
        }
    }

    private fun threads(name: String) = Thread.getAllStackTraces().keys.count { it.name == name && it.isAlive }

    @Test fun theBoxReachesTheEndpointOnTheUsbAddress() {
        val pairing = PairingSecret.generate()
        val endpoint = WhombatEndpoint(PairedService(pairing), { System.nanoTime() / 1_000_000 })
        val listener = listener(endpoint::serve)
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        assertEquals(UsbBinding("ncm0", 7, v4("192.168.42.129"), 24), sockets.last().binding)

        val reply = exchange(sockets.last().port, post(WhombatUsb.PATH_CHALLENGE, """{"v":1,"key_id":"${pairing.keyId}"}"""))
        assertTrue(reply, reply.startsWith("HTTP/1.1 200 "))
        assertTrue(reply, reply.contains("\"challenge\":\""))
        eventually { events == listOf(ListenerEvent.LISTENING) }
    }

    @Test fun aConnectionFromAnotherNetworkIsClosedUnread() {
        val served = AtomicInteger()
        val listener = listener { served.incrementAndGet(); it.close() }
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        // Home Wi-Fi, the next subnet, loopback, the Pixel itself, the subnet's broadcast and network addresses, IPv6.
        val peers = listOf("10.100.0.5", "192.168.43.10", "127.0.0.1", "192.168.42.129", "192.168.42.255", "192.168.42.0")
            .map { v4(it) } + InetAddress.getByName("fe80::1")
        for (peer in peers) {
            sockets.peer = peer
            connect().use { assertTrue(closedUnread(it)) }
        }
        // From the box, but to the Pixel's Wi-Fi address, or to another port.
        sockets.peer = v4(BOX)
        for (local in listOf(InetSocketAddress(v4("10.100.0.42"), WhombatUsb.PORT), InetSocketAddress(v4("192.168.42.129"), 8080))) {
            sockets.local = local
            connect().use { assertTrue(closedUnread(it)) }
        }
        assertEquals(0, served.get())
        eventually { events.count { it == ListenerEvent.FOREIGN_PEER } == peers.size + 2 }

        sockets.local = null
        connect().use { assertTrue(closedUnread(it)) }
        eventually { served.get() == 1 }
    }

    @Test fun atMostFourAtOnceAndOneMoreIsClosedAtOnce() {
        val holding = Holding()
        val listener = listener(holding::serve)
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        val held = (1..WhombatUsb.MAX_CONNECTIONS).map { connect() }
        eventually { holding.running.get() == WhombatUsb.MAX_CONNECTIONS }

        connect().use { assertTrue(closedUnread(it)) }
        eventually { ListenerEvent.BUSY in events }
        assertEquals(WhombatUsb.MAX_CONNECTIONS, holding.total.get())
        assertEquals(WhombatUsb.MAX_CONNECTIONS, holding.peak.get())
        eventually(what = "four connection threads") { threads("whombat-usb-connection") == WhombatUsb.MAX_CONNECTIONS }
        eventually(what = "one accepting thread") { threads("whombat-usb-accept") == 1 }

        // A slot that frees takes the next connection.
        held.first().close()
        eventually { holding.ended.get() == 1 && threads("whombat-usb-connection") == WhombatUsb.MAX_CONNECTIONS - 1 }
        val next = connect()
        eventually { holding.total.get() == WhombatUsb.MAX_CONNECTIONS + 1 }
        holding.release.countDown()
        (held + next).forEach { it.close() }
        eventually { threads("whombat-usb-connection") == 0 }
    }

    @Test fun stopClosesTheSocketAndEveryConnection() {
        val holding = Holding()
        val listener = listener(holding::serve)
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        val opened = sockets.last()
        val clients = (1..3).map { connect() }
        eventually { holding.running.get() == 3 }

        listener.stop()
        assertEquals(ListenerState(ListenerPhase.off), listener.state)
        assertTrue(opened.server.isClosed)
        clients.forEach { assertTrue(closedUnread(it)) }
        eventually { holding.ended.get() == 3 }
        assertRefused(opened.port)
        eventually { ListenerEvent.CLOSED in events }

        // Reports while off change nothing.
        listener.update(usbReport(address = "192.168.42.77/24"))
        assertEquals(ListenerState(ListenerPhase.off), listener.state)
        assertEquals(1, sockets.listens.get())
        clients.forEach { it.close() }
    }

    @Test fun revokeClosesEverythingAndAStartListensAgain() {
        val holding = Holding()
        val listener = listener(holding::serve)
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        val first = sockets.last()
        val client = connect()
        eventually { holding.running.get() == 1 }

        listener.revoke()
        assertEquals(ListenerState(ListenerPhase.off), listener.state)
        assertTrue(first.server.isClosed)
        assertTrue(closedUnread(client))

        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        assertEquals(2, sockets.opened.size)
        connect().use { eventually { holding.total.get() == 2 } }
        holding.release.countDown()
    }

    @Test fun hostLossAndAddressChangesCloseTheOldSocket() {
        val holding = Holding()
        val listener = listener(holding::serve)
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        val first = sockets.last()
        val client = connect()
        eventually { holding.running.get() == 1 }

        listener.update(usbReport(host = false))
        assertTrue(first.server.isClosed)
        assertTrue(closedUnread(client))
        listener.awaitState(ListenerPhase.waiting, UsbRefusal.noUsb)

        // Plugged in again with another address: a new socket there.
        interfaces.now = listOf(LOOPBACK, WIFI, iface("ncm0", "192.168.42.77/24", index = 8))
        listener.update(usbReport(address = "192.168.42.77/24"))
        listener.awaitState(ListenerPhase.listening)
        val second = sockets.last()
        assertEquals(UsbBinding("ncm0", 8, v4("192.168.42.77"), 24), second.binding)

        // The same network in a newer report (another check time) keeps the socket as it is.
        listener.update(usbReport(address = "192.168.42.77/24").copy(checkedAt = 123_456L, nextCheckMillis = 60_000L))
        assertEquals(ListenerState(ListenerPhase.listening), listener.state)

        // The address changes under it, straight from one to the next.
        interfaces.now = listOf(LOOPBACK, WIFI, iface("ncm0", "10.200.0.1/24", index = 8))
        listener.update(usbReport(address = "10.200.0.1/24"))
        assertTrue(second.server.isClosed)
        listener.awaitState(ListenerPhase.listening)
        assertEquals(v4("10.200.0.1"), sockets.last().binding.address)
        assertEquals(3, sockets.opened.size)
        assertEquals(2, sockets.opened.count { it.server.isClosed })
        holding.release.countDown()
    }

    @Test fun networksItMayNotUseNeverOpenASocket() {
        val listener = listener { it.close() }
        listener.start(usbReport(iface = "wlan0", address = "10.100.0.42/16"))
        listener.awaitState(ListenerPhase.refused, UsbRefusal.notUsb)
        listener.update(usbReport(address = "203.0.113.7/24"))
        listener.awaitState(ListenerPhase.refused, UsbRefusal.badAddress)
        listener.update(usbReport(address = "0.0.0.0/24"))
        listener.awaitState(ListenerPhase.refused, UsbRefusal.badAddress)
        // Home Wi-Fi in the same subnet as the USB network.
        interfaces.now = listOf(LOOPBACK, iface("wlan0", "192.168.42.7/24", index = 3), USB_IFACE)
        listener.update(usbReport())
        listener.awaitState(ListenerPhase.refused, UsbRefusal.overlap)
        assertEquals(0, sockets.listens.get())

        // Wi-Fi moves to another network: it listens without waiting for a new report.
        interfaces.now = listOf(LOOPBACK, WIFI, USB_IFACE)
        listener.awaitState(ListenerPhase.listening)
    }

    @Test fun itWaitsForTheInterfaceToShowTheAddress() {
        interfaces.now = listOf(LOOPBACK, WIFI)
        val listener = listener { it.close() }
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.waiting, UsbRefusal.notPresent)
        interfaces.now = null
        listener.awaitState(ListenerPhase.waiting, UsbRefusal.unreadable)
        interfaces.now = listOf(LOOPBACK, WIFI, USB_IFACE)
        listener.awaitState(ListenerPhase.listening)
        assertEquals(1, sockets.listens.get())
    }

    @Test fun theLiveCheckClosesASocketWhoseNetworkChanged() {
        val listener = listener { it.close() }
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        val first = sockets.last()

        // The interface went without a report saying so.
        interfaces.now = listOf(LOOPBACK, WIFI)
        listener.awaitState(ListenerPhase.waiting, UsbRefusal.notPresent)
        assertTrue(first.server.isClosed)
        interfaces.now = listOf(LOOPBACK, WIFI, USB_IFACE)
        listener.awaitState(ListenerPhase.listening)

        // Wi-Fi joined a network in the USB subnet.
        val second = sockets.last()
        interfaces.now = listOf(LOOPBACK, iface("wlan0", "192.168.42.50/24", index = 3), USB_IFACE)
        listener.awaitState(ListenerPhase.refused, UsbRefusal.overlap)
        assertTrue(second.server.isClosed)

        // Interfaces that can't be read once leave a working socket alone.
        interfaces.now = listOf(LOOPBACK, WIFI, USB_IFACE)
        listener.awaitState(ListenerPhase.listening)
        val third = sockets.last()
        interfaces.now = null
        val reads = interfaces.reads.get()
        eventually { interfaces.reads.get() >= reads + 2 }
        assertEquals(ListenerState(ListenerPhase.listening), listener.state)
        assertFalse(third.server.isClosed)
    }

    @Test fun aSocketThatWontOpenIsTriedAgain() {
        sockets.failListens.set(3)
        val listener = listener { it.close() }
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        assertEquals(4, sockets.listens.get())
        eventually { events.count { it == ListenerEvent.OPEN_FAILED } == 3 && ListenerEvent.LISTENING in events }
        assertTrue(ListenerState(ListenerPhase.retrying) in states)
    }

    @Test fun anInterfaceBindingTheKernelRefusesListensNowhere() {
        sockets.refuseInterface = true
        val listener = listener { it.close() }
        listener.start(usbReport())
        eventually { events.count { it == ListenerEvent.INTERFACE_BINDING_REFUSED } >= 2 }
        assertEquals(ListenerState(ListenerPhase.retrying), listener.state)
        assertTrue(sockets.opened.isEmpty())
        sockets.refuseInterface = false
        listener.awaitState(ListenerPhase.listening)
    }

    @Test fun aSocketThatStopsAcceptingIsOpenedAgain() {
        sockets.failAccepts.set(1)
        val served = AtomicInteger()
        val listener = listener { served.incrementAndGet(); it.close() }
        listener.start(usbReport())
        eventually { sockets.opened.size == 2 && listener.state.phase == ListenerPhase.listening }
        assertTrue(sockets.opened.first().server.isClosed)
        eventually { ListenerEvent.ACCEPT_FAILED in events }
        connect().use { assertTrue(closedUnread(it)) }
        eventually { served.get() == 1 }
    }

    @Test fun aSocketOpenedForAnEarlierStateClosesAtOnce() {
        val gate = CountDownLatch(1)
        sockets.gate = gate
        val listener = listener { it.close() }
        listener.start(usbReport())
        eventually { sockets.listens.get() == 1 }
        listener.stop()
        gate.countDown()
        eventually { sockets.opened.size == 1 && sockets.last().server.isClosed }
        assertEquals(ListenerState(ListenerPhase.off), listener.state)
        assertFalse(ListenerEvent.LISTENING in events)

        // Changed while opening: the first socket closes, the new address gets the one that stays.
        val second = CountDownLatch(1)
        sockets.gate = second
        listener.start(usbReport())
        eventually { sockets.listens.get() == 2 }
        interfaces.now = listOf(LOOPBACK, WIFI, iface("ncm0", "192.168.42.77/24", index = 8))
        listener.update(usbReport(address = "192.168.42.77/24"))
        second.countDown()
        listener.awaitState(ListenerPhase.listening)
        eventually { sockets.opened.size == 3 }
        assertTrue(sockets.opened[1].server.isClosed)
        assertEquals(v4("192.168.42.77"), sockets.last().binding.address)
        assertFalse(sockets.last().server.isClosed)
    }

    @Test fun closeEndsEveryThread() {
        val holding = Holding()
        val listener = listener(holding::serve)
        listener.start(usbReport())
        listener.awaitState(ListenerPhase.listening)
        val client = connect()
        eventually { holding.running.get() == 1 }
        listener.close()
        assertTrue(closedUnread(client))
        eventually(what = "no listener threads") {
            threads("whombat-usb-accept") + threads("whombat-usb-connection") + threads("whombat-usb-listener") == 0
        }
        listener.start(usbReport())
        assertEquals(ListenerState(ListenerPhase.off), listener.state)
        assertEquals(1, sockets.listens.get())
    }

    private fun assertRefused(port: Int) {
        try {
            Socket().use { it.connect(InetSocketAddress(loopback, port), 2_000) }
            fail("still listening")
        } catch (_: ConnectException) {
        }
    }
}
