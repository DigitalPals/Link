package nl.digitalpals.link.gateway.whombat

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The endpoint on real sockets: HTTP/1.1 framing, keep-alive, limits, deadlines and the connection cap. */
class HttpTest {
    private val pairing = PairingSecret.generate()
    private val clock = FakeClock()
    private val service = FakeService(pairing)
    // Short deadlines keep the test quick; the idle one leaves the connection-cap test time to fill all four.
    private val limits = HttpLimits(idleMs = 1_500, requestMs = 400, lingerMs = 100)
    private val endpoint = WhombatEndpoint(service, clock::now, ScriptedRandom(), limits)
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    private val serving = AtomicInteger()

    init {
        // The Android side's part, in its simplest form: one thread per accepted socket.
        Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                Thread {
                    serving.incrementAndGet()
                    try { endpoint.serve(socket) } finally { serving.decrementAndGet() }
                }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    @After fun close() = server.close()

    private fun connect() = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 3_000 }

    private class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun request(path: String, body: ByteArray, extra: String = "") =
        ("POST $path HTTP/1.1\r\nHost: 10.100.0.1:48620\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\n$extra\r\n").encodeToByteArray() + body

    private fun read(input: InputStream): Response? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return null
            head.append(b.toChar())
        }
        val lines = head.trim().split("\r\n")
        val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = input.readNBytes(headers.getValue("content-length").toInt())
        return Response(lines[0].split(' ')[1].toInt(), headers, body)
    }

    /** The daemon over one kept-alive connection. */
    private fun daemonOn(socket: Socket) = Daemon(pairing, { path, body ->
        socket.getOutputStream().write(request(path, body))
        val r = checkNotNull(read(socket.getInputStream()))
        Got(r.status, r.body)
    })

    private fun closedByPeer(socket: Socket): Boolean = try {
        socket.getInputStream().read() < 0
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: java.io.IOException) {
        true
    }

    @Test fun pairUsesStrictSpkiAndOaepWithSha256ForBothHashes() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = b64(keys.public.encoded)
        val valid = """{"v":1,"public_key":"$key"}"""
        fun post(body: String) = connect().use { socket ->
            socket.getOutputStream().write(request("/whombat/v1/pair", body.encodeToByteArray()))
            checkNotNull(read(socket.getInputStream()))
        }
        fun refused() {
            val reply = post(valid)
            assertEquals(403, reply.status)
            assertEquals(PhoneError.NOT_ENABLED, Envelopes.readErrorReply(reply.body).error)
        }
        refused()
        service.allowPairing = true
        val wrongExponent = b64(keys.public.encoded.apply { this[lastIndex] = 3 })
        for (bad in listOf(valid + "x", valid.replace("1,", "1,\"v\":1,"), valid.replace("1,", "1,\"extra\":1,"),
            valid.replace("1,", "2,"), valid.replace(key, key.dropLast(1)), valid.replace(key, "!".repeat(392)),
            valid.replace(key, wrongExponent), valid.replace(key, "A".repeat(392)))) {
            val reply = post(bad)
            assertEquals(400, reply.status)
            assertEquals(PhoneError.BAD_REQUEST, Envelopes.readErrorReply(reply.body).error)
        }
        val reply = post(valid)
        assertEquals(200, reply.status)
        assertEquals("no-store", reply.headers["cache-control"])
        val fields = Fields(StrictJson.parse(reply.body))
        fields.int("v", 1..1)
        val wrapped = fields.string("wrapped")
        fields.done()
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(Cipher.DECRYPT_MODE, keys.private,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        val encrypted = Base64.getDecoder().decode(wrapped)
        assertEquals(wrapped, b64(encrypted))
        assertTrue(pairing.export().contentEquals(cipher.doFinal(encrypted)))
        refused()
        assertTrue(service.events.isEmpty())
    }

    @Test fun exchangesOnOneKeptAliveConnection() {
        connect().use { s ->
            val daemon = daemonOn(s)
            assertEquals(Report(sampleReadings(), GuardState.RELEASED, null), daemon.status())
            assertEquals(GuardState(true, 180), daemon.guard(180))
            assertEquals(ActionOutcome.ACCEPTED, daemon.action(Action.UpdateCheck).outcome)
            assertEquals(GuardState(true, 180), daemon.status().guard)
        }
    }

    @Test fun theReplyIsPlainJsonWithItsLength() {
        connect().use { s ->
            s.getOutputStream().write(request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId)))
            val r = checkNotNull(read(s.getInputStream()))
            assertEquals(200, r.status)
            assertEquals("application/json", r.headers["content-type"])
            assertEquals("no-store", r.headers["cache-control"])
            assertEquals(32, hex(Envelopes.readChallengeReply(r.body)).length)
            assertTrue(r.body.size <= WhombatUsb.MAX_CHALLENGE_REPLY)
        }
    }

    @Test fun pipelinedRequestsAreAnsweredInOrderAndCloseIsHonoured() {
        connect().use { s ->
            val one = request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId))
            val two = request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId), "Connection: close\r\n")
            s.getOutputStream().write(one + two)
            assertEquals(200, read(s.getInputStream())!!.status)
            val last = read(s.getInputStream())!!
            assertEquals(200, last.status)
            assertEquals("close", last.headers["connection"])
            assertTrue(closedByPeer(s))
        }
    }

    @Test fun anythingButTheSmallHttpTheBoxSpeaksGetsA400AndTheConnectionEnds() {
        val challenge = Envelopes.writeChallengeRequest(pairing.keyId)
        val head = "Host: x\r\nContent-Type: application/json\r\n"
        for (raw in listOf(
            "GET ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\nHost: x\r\n\r\n",
            "POST /whombat/v1/other HTTP/1.1\r\n${head}Content-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE}?x=1 HTTP/1.1\r\n${head}Content-Length: 2\r\n\r\n{}",
            "POST http://10.100.0.1${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Content-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.0\r\n${head}Content-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Transfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Content-Length: 2\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Content-Length: +2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\nHost: x\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Expect: 100-continue\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}X-Folded: a\r\n b\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Bad Name: a\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\n${head}Content-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}Content-Length: ${WhombatUsb.MAX_CHALLENGE_REQUEST + 1}\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_EXCHANGE} HTTP/1.1\r\n${head}Content-Length: ${WhombatUsb.MAX_EXCHANGE_REQUEST + 1}\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}X-Long: ${"a".repeat(WhombatUsb.MAX_HEADER_BYTES)}\r\nContent-Length: 2\r\n\r\n{}",
            "POST ${WhombatUsb.PATH_CHALLENGE} HTTP/1.1\r\n${head}X-Text: café\r\nContent-Length: 2\r\n\r\n{}",
        )) {
            connect().use { s ->
                s.getOutputStream().write(raw.encodeToByteArray())
                val r = read(s.getInputStream())
                assertEquals(raw, 400, r?.status)
                assertEquals(raw, "close", r!!.headers["connection"])
                assertEquals(PhoneError.BAD_REQUEST, Envelopes.readErrorReply(r.body).error)
                assertTrue(raw, closedByPeer(s))
            }
        }
        // A request that is well framed but not valid keeps the connection.
        connect().use { s ->
            s.getOutputStream().write(request(WhombatUsb.PATH_CHALLENGE, "{}".encodeToByteArray()))
            assertEquals(400, read(s.getInputStream())!!.status)
            s.getOutputStream().write(request(WhombatUsb.PATH_CHALLENGE, challenge))
            assertEquals(200, read(s.getInputStream())!!.status)
        }
    }

    @Test fun anIdleConnectionAndASlowRequestAreClosed() {
        connect().use { s ->
            val started = System.nanoTime()
            assertTrue(closedByPeer(s))
            assertTrue((System.nanoTime() - started) / 1_000_000 in 1_200..2_900)
        }
        connect().use { s ->
            // Half a request, then nothing: closed at the request's deadline without an answer.
            val full = request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId))
            s.getOutputStream().write(full.copyOf(full.size - 5))
            val started = System.nanoTime()
            assertEquals(null, read(s.getInputStream()))
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_500)
        }
        connect().use { s ->
            // A byte at a time, each in time, still has one deadline for the whole request.
            val full = request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId))
            val out = s.getOutputStream()
            val started = System.nanoTime()
            var cut = false
            for (b in full) {
                try {
                    out.write(b.toInt())
                    out.flush()
                } catch (_: java.io.IOException) {
                    cut = true
                    break
                }
                Thread.sleep(20)
                if ((System.nanoTime() - started) / 1_000_000 > 1_500) break
            }
            assertTrue(cut || try { read(s.getInputStream()) == null } catch (_: java.io.IOException) { true })
        }
    }

    @Test fun aFifthConnectionAtOnceIsClosedAtOnce() {
        val four = List(WhombatUsb.MAX_CONNECTIONS) { connect() }
        try {
            // Each of the four is served: a challenge proves it.
            for (s in four) {
                s.getOutputStream().write(request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId)))
                assertEquals(200, read(s.getInputStream())!!.status)
            }
            connect().use { fifth ->
                fifth.getOutputStream().write(request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId)))
                assertEquals(null, try { read(fifth.getInputStream()) } catch (_: java.io.IOException) { null })
            }
            assertTrue(WhombatEvent.TOO_MANY_CONNECTIONS in service.events)
        } finally {
            four.forEach(Socket::close)
        }
        // Once they are gone, a new one is served.
        val until = System.nanoTime() + 3_000_000_000L
        while (serving.get() > 0 && System.nanoTime() < until) Thread.sleep(10)
        connect().use { s ->
            s.getOutputStream().write(request(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(pairing.keyId)))
            assertEquals(200, read(s.getInputStream())!!.status)
        }
    }

    @Test fun anUnpairIsAnsweredBeforeThePairingIsForgotten() {
        connect().use { s ->
            val daemon = daemonOn(s)
            assertEquals(Reply.OfUnpair, daemon.request(Request.Unpair))
            // The work after the reply ran on the connection's thread right after the reply.
            val until = System.nanoTime() + 2_000_000_000L
            while (service.unpairs.get() == 0 && System.nanoTime() < until) Thread.sleep(5)
            assertEquals(1, service.unpairs.get())
            assertEquals(PhoneError.NOT_ENABLED, daemon.challenge().error)
        }
    }
}
