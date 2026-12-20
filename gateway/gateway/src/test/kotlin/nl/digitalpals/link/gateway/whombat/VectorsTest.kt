package nl.digitalpals.link.gateway.whombat

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Whombat's vectors.json, byte for byte: the codes, the keys, the boxes and the boxes that must not open. */
class VectorsTest {
    private val vectors = Fixtures.json("vectors.json")
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun pairing(code: String) = checkNotNull(PairingSecret.parse(code))
    private fun exchange(v: JsonObject) = Exchange(unhexAny(v.text("challenge")), unhexAny(v.text("nonce")))
    private val exchanges = vectors.getValue("exchanges").jsonArray.map { it.jsonObject }

    @Test fun codesParseToTheirSecretAndKeyId() {
        val codes = vectors.getValue("codes").jsonObject
        for (c in codes.getValue("valid").jsonArray.map { it.jsonObject }) {
            val s = pairing(c.text("input"))
            assertEquals(c.text("secret"), hex(s.export()))
            assertEquals(c.text("code"), s.code())
            assertEquals(c.text("key_id"), s.keyId)
            assertEquals(s, PairingSecret.fromBytes(s.export()))
        }
        for (input in codes.getValue("invalid").jsonArray.map { it.jsonPrimitive.content }) {
            assertNull(input, PairingSecret.parse(input))
        }
    }

    @Test fun keysAdditionalDataAndBoxesMatch() {
        assertEquals(4, exchanges.size)
        for (v in exchanges) {
            val s = pairing(v.text("secret"))
            val ex = exchange(v)
            assertEquals(v.text("key_id"), s.keyId)
            assertEquals(v.text("request_key"), hex(s.key(Direction.TO_PHONE, ex)))
            assertEquals(v.text("reply_key"), hex(s.key(Direction.TO_DAEMON, ex)))
            assertEquals(v.text("request_aad"), Boxes.additionalData(s.keyId, Direction.TO_PHONE, ex).decodeToString())
            assertEquals(v.text("reply_aad"), Boxes.additionalData(s.keyId, Direction.TO_DAEMON, ex).decodeToString())
            for ((dir, box, plain) in listOf(
                Triple(Direction.TO_PHONE, v.text("request_box"), v.text("request")),
                Triple(Direction.TO_DAEMON, v.text("reply_box"), v.text("reply")),
            )) {
                val bytes = Base64.getDecoder().decode(box)
                assertEquals(plain, s.open(dir, ex, bytes)?.decodeToString())
                assertArrayEquals(bytes, s.seal(dir, ex, plain.encodeToByteArray()))
            }
        }
    }

    @Test fun boxesThatMustNotOpenDont() {
        val closed = vectors.getValue("must_not_open").jsonArray.map { it.jsonObject }
        assertTrue(closed.size >= 9)
        for (c in closed) {
            val dir = when (c.text("direction")) {
                "request" -> Direction.TO_PHONE
                "response" -> Direction.TO_DAEMON
                else -> error("direction")
            }
            val box = Base64.getDecoder().decode(c.text("box"))
            assertNull(c.text("name"), pairing(c.text("secret")).open(dir, exchange(c), box))
        }
    }

    @Test fun requestsAndRepliesAreTheSameBytesAsWhombats() {
        for (v in exchanges) {
            val request = v.text("request").encodeToByteArray()
            val parsed = try {
                Request.decode(request)
            } catch (_: UnsupportedOp) {
                assertEquals("refused", v.text("name"))
                continue
            }
            assertArrayEquals(request, parsed.encode())
            val reply = v.text("reply").encodeToByteArray()
            assertArrayEquals(reply, Reply.decode(reply, parsed.op).encode())
        }
    }

    /**
     * The real endpoint, given each vector's challenge (and action id), answers each of Whombat's
     * sealed requests with exactly Whombat's sealed reply: the same JSON bytes, the same key, the
     * same box.
     */
    @Test fun theEndpointAnswersEachVectorWithItsReplyBox() {
        for (v in exchanges) {
            val s = pairing(v.text("secret"))
            val ex = exchange(v)
            val chunks = mutableListOf(ex.challenge)
            if (v.text("name") == "charge limit") chunks += unhexAny("0f1e2d3c4b5a6978")
            val service = FakeService(s)
            val endpoint = WhombatEndpoint(service, FakeClock()::now, ScriptedRandom(*chunks.toTypedArray()), HttpLimits())
            val post = direct(endpoint)
            val got = post(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(s.keyId))
            assertArrayEquals(ex.challenge, Envelopes.readChallengeReply(got.body))
            val body = Envelopes.writeExchangeRequest(s.keyId, ex, Base64.getDecoder().decode(v.text("request_box")))
            val answer = post(WhombatUsb.PATH_EXCHANGE, body)
            assertEquals(v.text("name"), 200, answer.status)
            assertEquals(v.text("name"), v.text("reply_box"), b64(Envelopes.readExchangeReply(answer.body)))
            // The guard vector holds the guard: the service heard of it after the reply.
            if (v.text("name") == "guard") assertEquals(listOf(GuardState(true, 180)), service.guards)
        }
    }

    @Test fun theSampleReportIsWhombatsSampleReport() {
        val status = exchanges.first { it.text("name") == "status" }
        val report = Report(sampleReadings(), GuardState.RELEASED, null)
        assertEquals(status.text("reply"), Reply.OfStatus(report).encode().decodeToString())
        val back = Reply.decode(status.text("reply").encodeToByteArray(), RequestOp.STATUS) as Reply.OfStatus
        assertEquals(report, back.report)
    }

    @Test fun aSecretNeverShowsInText() {
        val s = pairing(exchanges.first().text("secret"))
        val shown = listOf(s, Exchange(ByteArray(16), ByteArray(16))).toString()
        assertFalse(shown.contains(hex(s.export())))
        assertEquals("PairingSecret(…)", s.toString())
        try {
            PairingSecret.fromBytes(ByteArray(15))
            fail("a short secret")
        } catch (_: IllegalArgumentException) {}
        // Every code a new secret shows parses back to it.
        repeat(50) {
            val made = PairingSecret.generate()
            assertEquals(made, PairingSecret.parse(made.code()))
            assertTrue(Regex("([0-9a-f]{4} ){7}[0-9a-f]{4}").matches(made.code()))
        }
    }
}
