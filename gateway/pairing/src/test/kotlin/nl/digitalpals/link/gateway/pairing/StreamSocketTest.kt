package nl.digitalpals.link.gateway.pairing

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import nl.digitalpals.link.gateway.whombat.PairingSecret
import nl.digitalpals.link.gateway.whombat.WhombatEndpoint
import nl.digitalpals.link.gateway.whombat.WhombatUsb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The Socket the Android sockets hand to the endpoint, over a real loopback connection, and its shared descriptor. */
class StreamSocketTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val server = ServerSocket(0, 4, loopback)
    private val local = InetSocketAddress(v4("192.168.42.129"), WhombatUsb.PORT)
    private val peer = InetSocketAddress(v4(BOX), 40_000)

    @After fun end() = server.close()

    /** A connected pair: the client, and the accepted side as a [StreamSocket]. */
    private fun pair(): Triple<Socket, StreamSocket, LoopbackStream> {
        val client = Socket(loopback, server.localPort)
        val raw = LoopbackStream(server.accept())
        return Triple(client, StreamSocket(raw, local, peer), raw)
    }

    /** A connected socket as the descriptor would serve it. */
    private class LoopbackStream(val socket: Socket) : RawStream {
        val closes = AtomicInteger()
        @Volatile var noDelayAsked = false
        override fun read(buffer: ByteArray, offset: Int, length: Int) = socket.getInputStream().read(buffer, offset, length)
        override fun write(buffer: ByteArray, offset: Int, length: Int): Int {
            socket.getOutputStream().write(buffer, offset, length)
            return length
        }
        override fun setReadTimeout(millis: Int) { socket.soTimeout = millis }
        override fun setNoDelay(on: Boolean) {
            socket.tcpNoDelay = on
            noDelayAsked = on
        }
        override fun shutdownOutput() = socket.shutdownOutput()
        override fun close() {
            closes.incrementAndGet()
            socket.close()
        }
    }

    @Test fun theEndpointServesOverIt() {
        val pairing = PairingSecret.generate()
        val endpoint = WhombatEndpoint(PairedService(pairing), { System.nanoTime() / 1_000_000 })
        val (client, socket, raw) = pair()
        val done = CountDownLatch(1)
        Thread { endpoint.serve(socket); done.countDown() }.start()
        client.use {
            it.soTimeout = 5_000
            it.getOutputStream().write(post(WhombatUsb.PATH_CHALLENGE, """{"v":1,"key_id":"${pairing.keyId}"}"""))
            val reply = String(it.getInputStream().readBytes(), Charsets.ISO_8859_1)
            assertTrue(reply, reply.startsWith("HTTP/1.1 200 "))
            assertTrue(reply, reply.contains("\"challenge\":\""))
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(socket.isClosed)
        assertTrue(raw.noDelayAsked)
        assertEquals(1, raw.closes.get())
    }

    @Test fun closingFromAnotherThreadEndsABlockedRead() {
        val (client, socket, raw) = pair()
        val failed = AtomicReference<Throwable?>()
        val reading = CountDownLatch(1)
        val ended = CountDownLatch(1)
        Thread {
            try {
                reading.countDown()
                socket.getInputStream().read()
            } catch (e: Throwable) {
                failed.set(e)
            } finally {
                ended.countDown()
            }
        }.start()
        reading.await()
        socket.close()
        socket.close()
        assertTrue(ended.await(5, TimeUnit.SECONDS))
        assertTrue(failed.get() is IOException)
        assertEquals(1, raw.closes.get())
        assertTrue(closedUnread(client))
        for (call in listOf<() -> Unit>({ socket.getInputStream() }, { socket.getOutputStream() }, { socket.soTimeout = 1 })) {
            try { call(); fail("open after close") } catch (_: SocketException) {}
        }
    }

    @Test fun aQuietPeerTimesOutAndTheConnectionStaysUsable() {
        val (client, socket, _) = pair()
        socket.soTimeout = 50
        assertEquals(50, socket.soTimeout)
        try {
            socket.getInputStream().read()
            fail("no timeout")
        } catch (_: SocketTimeoutException) {
        }
        client.getOutputStream().write(7)
        socket.soTimeout = 5_000
        assertEquals(7, socket.getInputStream().read())
        socket.shutdownOutput()
        assertTrue(socket.isOutputShutdown)
        assertTrue(closedUnread(client))
        client.close()
        assertEquals(-1, socket.getInputStream().read())
        socket.close()
    }

    @Test fun itNeverOpensASocketOfItsOwnOrNamesAnAddress() {
        val (client, socket, _) = pair()
        client.use {
            assertTrue(socket.isConnected)
            assertEquals(peer.address, socket.inetAddress)
            assertEquals(local, socket.localSocketAddress)
            assertEquals("StreamSocket", socket.toString())
            val refused = listOf<() -> Unit>(
                { socket.connect(InetSocketAddress(loopback, server.localPort)) },
                { socket.bind(null) },
                { socket.keepAlive = true },
                { socket.reuseAddress = true },
                { socket.setSoLinger(true, 1) },
                { socket.sendUrgentData(1) },
            )
            for (call in refused) {
                try { call(); fail("supported") } catch (_: SocketException) {}
            }
            socket.close()
        }
    }

    @Test fun aSharedDescriptorIsReleasedOnceAfterItsLastCall() {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val handle = SharedHandle("fd", shutdown = { order += "shutdown" }, release = { order += "release" })
        val inside = CountDownLatch(2)
        val leave = CountDownLatch(1)
        val threads = (1..2).map {
            Thread { handle.use { inside.countDown(); leave.await(5, TimeUnit.SECONDS) } }.apply { start() }
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        handle.close()
        handle.close()
        // Shut down at once, so a blocked call wakes; released only once both calls are out.
        assertEquals(listOf("shutdown"), order.toList())
        assertTrue(handle.closed)
        try { handle.use { fail("used after close") } } catch (_: SocketException) {}
        leave.countDown()
        threads.forEach { it.join(5_000) }
        assertFalse(threads.any { it.isAlive })
        assertEquals(listOf("shutdown", "release"), order.toList())

        // Idle: shut down, then released at once.
        order.clear()
        val idle = SharedHandle(1, shutdown = { order += "shutdown" }, release = { order += "release" })
        assertEquals(1, idle.use { it })
        idle.close()
        assertEquals(listOf("shutdown", "release"), order.toList())

        // A call that ends while the shutdown still runs never releases under it.
        order.clear()
        val entered = CountDownLatch(1)
        val shutting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val racing = SharedHandle(2, shutdown = { shutting.countDown(); finish.await(5, TimeUnit.SECONDS); order += "shutdown" },
            release = { order += "release" })
        val user = Thread { racing.use { entered.countDown(); shutting.await(5, TimeUnit.SECONDS) } }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val closer = Thread { racing.close() }.apply { start() }
        user.join(5_000)
        assertEquals(emptyList<String>(), order.toList())
        finish.countDown()
        closer.join(5_000)
        assertEquals(listOf("shutdown", "release"), order.toList())
    }
}
