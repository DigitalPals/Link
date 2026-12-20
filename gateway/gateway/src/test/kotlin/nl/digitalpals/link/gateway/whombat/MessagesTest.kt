package nl.digitalpals.link.gateway.whombat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Whombat's phone-messages.json: every valid message reads, every invalid one doesn't, here as on Whombat's side. */
class MessagesTest {
    private val file = Fixtures.json("phone-messages.json")

    /** Reads [message] as its kind and writes it back; the written form reads to the same thing. */
    private fun check(case: JsonObject): Any {
        val kind = case.getValue("kind").jsonPrimitive.content
        val bytes = Fixtures.raw(case.getValue("message"))
        return when (kind) {
            "challenge_request" -> Envelopes.readChallengeRequest(bytes).keyId.also {
                assertEquals(it, Envelopes.readChallengeRequest(Envelopes.writeChallengeRequest(it)).keyId)
            }
            "challenge_reply" -> hex(Envelopes.readChallengeReply(bytes))
            "exchange_request" -> Envelopes.readExchangeRequest(bytes).also {
                val again = Envelopes.readExchangeRequest(Envelopes.writeExchangeRequest(it.keyId, it.exchange, it.box))
                assertArrayEquals(it.box, again.box)
            }
            "exchange_reply" -> Envelopes.readExchangeReply(bytes)
            "error" -> Envelopes.readErrorReply(bytes).also {
                assertEquals(bytes.sortedJson(), Envelopes.writeErrorReply(it.error, it.retryAfterS).sortedJson())
            }
            "request" -> Request.decode(bytes).also { assertEquals(it, Request.decode(it.encode())) }
            "reply" -> {
                val op = checkNotNull(wireOf<RequestOp>(case.getValue("op").jsonPrimitive.content))
                Reply.decode(bytes, op).also { assertEquals(it, Reply.decode(it.encode(), op)) }
            }
            "report" -> Report.decode(bytes).also { assertEquals(it, Report.decode(it.encode())) }
            else -> error("unknown kind")
        }
    }

    private fun ByteArray.sortedJson(): String = Json.parseToJsonElement(decodeToString()).jsonObject.toSortedMap().toString()

    @Test fun everyValidMessageReads() {
        val valid = file.getValue("valid").jsonArray.map { it.jsonObject }
        assertTrue(valid.size >= 29)
        for (case in valid) {
            try {
                assertNotNull(check(case))
            } catch (e: Invalid) {
                fail("valid ${case.getValue("kind")}: ${e.message}")
            }
        }
    }

    @Test fun everyInvalidMessageIsRefused() {
        val invalid = file.getValue("invalid").jsonArray.map { it.jsonObject }
        assertTrue(invalid.size >= 59)
        for (case in invalid) {
            try {
                check(case)
                fail("invalid ${case.getValue("kind")} read: ${case.getValue("why")}")
            } catch (_: Invalid) {
            }
        }
    }

    @Test fun theReportsInTheFileAreWhatThisPixelWrites() {
        val report = file.getValue("valid").jsonArray.map { it.jsonObject }
            .first { it.getValue("kind").jsonPrimitive.content == "report" }
        assertEquals(Report(sampleReadings(), GuardState.RELEASED, null), Report.decode(Fixtures.raw(report.getValue("message"))))
    }

    @Test fun strictJsonRefusesWhatALenientReaderTakes() {
        // Refused when parsed, or when read as a message with one text field, op.
        fun refused(text: String) = try {
            Fields(StrictJson.parse(text.encodeToByteArray())).read { string("op") }
            false
        } catch (_: Invalid) {
            true
        }
        for (bad in listOf(
            "", " ", "[]", "\"op\"", "1", "true", "null",
            """{"op":"status"} """ + "{}",
            """{"op":"status"}x""",
            """{"op":"status","op":"status"}""",
            """{"op":"status","op":"guard"}""",
            """{"op":null}""",
            """{"op":["status"]}""",
            """{"op":"status",}""",
            """{,"op":"status"}""",
            """{'op':'status'}""",
            """{op:"status"}""",
            """{"op":"sta""" + "\n" + """tus"}""",
            """{"op":"\ud800"}""",
            """{"op":"\udc00x"}""",
            """{"op":"\x"}""",
            """{"n":01}""",
            """{"n":-}""",
            """{"n":1.}""",
            """{"n":.5}""",
            """{"n":+1}""",
            """{"n":0x10}""",
            """{"n":NaN}""",
            """{"op":"status"""",
            "{" + """"a":{""".repeat(8) + "}".repeat(9),
            "{" + """"a":[""".repeat(8) + "]".repeat(8) + "}",
            """{"op":"status","x":null}""",
            """{"op":"status","x":[]}""",
            """{"op":"status","x":1.5}""",
            """{"op":"status","x":[1,}""",
        )) {
            assertTrue(bad, refused(bad))
        }
        assertTrue(refused("﻿{}"))
        // Not UTF-8: a lone continuation byte, an overlong slash, a surrogate written in UTF-8.
        for (bytes in listOf(byteArrayOf(0x7b, 0x22, 0x80.toByte(), 0x22, 0x3a, 0x31, 0x7d),
            byteArrayOf(0x7b, 0x22, 0xc0.toByte(), 0xaf.toByte(), 0x22, 0x3a, 0x31, 0x7d),
            byteArrayOf(0x7b, 0x22, 0xed.toByte(), 0xa0.toByte(), 0x80.toByte(), 0x22, 0x3a, 0x31, 0x7d))) {
            try {
                StrictJson.parse(bytes)
                fail("read bytes that aren't UTF-8")
            } catch (_: Invalid) {}
        }
        // What strict JSON still is: whitespace, escapes, a pair, deep but not too deep.
        val ok = StrictJson.parse(" {\r\n\t\"a\\u0062\" : \"\\ud83d\\ude00\\\"\" , \"n\" : -0 } ".encodeToByteArray())
        assertEquals("😀\"", (ok.fields.getValue("ab") as JString).value)
        assertEquals(0L, (ok.fields.getValue("n") as JInt).value)
        StrictJson.parse(("{" + """"a":{""".repeat(7) + "}".repeat(8)).encodeToByteArray())
        // Another version's shape still parses, so its v can be read.
        val v2 = Fields(StrictJson.parse("""{"v":2,"list":[1,"a",{"b":null}],"n":null,"f":0.5}""".encodeToByteArray()))
        assertEquals(2L, v2.long("v", 0..9L))
        // Numbers that parse but fit no whole-number field.
        for (n in listOf("1.0", "1e2", "1E+2", "12345678901234567890")) {
            val f = Fields(StrictJson.parse("""{"n":$n}""".encodeToByteArray()))
            try {
                f.long("n", Long.MIN_VALUE..Long.MAX_VALUE)
                fail(n)
            } catch (_: Invalid) {}
        }
    }

    @Test fun invalidMessagesNameNoValue() {
        val e = try {
            Report.decode("""{"protocol":1,"uptime_s":5,"device":{"imei":"000000000000000"}}""".encodeToByteArray())
            null
        } catch (e: Invalid) {
            e
        }
        assertNotNull(e)
        assertTrue(e!!.message!!.contains("device"))
        assertTrue(!e.message!!.contains("000000000000000"))
    }

    @Test fun modelsRefuseWhatTheContractRefuses() {
        fun refused(block: () -> Unit) = try {
            block()
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue(refused { Action.ChargeLimit(true) })
        assertTrue(refused { Action.ChargeLimit(false, 80) })
        assertTrue(refused { Action.ChargeLimit(true, 100) })
        assertTrue(refused { Action.ChargeLimit(true, 82) })
        assertTrue(refused { Action.Switches() })
        assertTrue(refused { ActionResult(ActionOutcome.ACCEPTED) })
        assertTrue(refused { ActionResult(ActionOutcome.BUSY_CALL, "0f1e2d3c4b5a6978") })
        assertTrue(refused { ActionResult(ActionOutcome.ACCEPTED, "0F1E2D3C4B5A6978") })
        assertTrue(refused { GuardState(false, 1) })
        assertTrue(refused { GuardState(true, 901) })
        assertTrue(refused { Request.Guard(901) })
        assertTrue(refused { LastAction("0f1e2d3c4b5a6978", ActionKind.PHONE_REBOOT, ActionState.DONE, ActionEnd.UP_TO_DATE, 1) })
        assertTrue(refused { LastAction("0f1e2d3c4b5a6978", ActionKind.UPDATE_CHECK, ActionState.RUNNING, ActionEnd.DONE, 1) })
        assertTrue(refused { Device("<Pixel>", "17", "2026-12-05", SystemUpdate.UNKNOWN) })
        assertTrue(refused { Device("Pixel", "CP4A.261205.008", "2026-12-05", SystemUpdate.UNKNOWN) })
        assertTrue(refused { Device("Pixel", "17", "2026-02-30", SystemUpdate.UNKNOWN) })
        assertTrue(refused { GatewayInfo("0.19.0-RC1", GatewayUpdate.UNKNOWN, false) })
        assertTrue(refused { Memory(10, 11) })
        assertTrue(refused { Storage(16_777_217, 0) })
        assertTrue(refused { sampleReadings().radio.copy(operator = "Example\nMobile") })
        assertTrue(refused { sampleReadings().radio.copy(operator = "A&B") })
        assertTrue(refused { sampleReadings().radio.copy(operator = "x".repeat(33)) })
        assertTrue(refused { sampleReadings().radio.copy(operator = "\ud83d") })
        assertTrue(refused { sampleReadings().radio.copy(rsrp = -20) })
        assertTrue(refused { sampleReadings().battery.copy(care = Care.OFF) })
        assertTrue(refused { sampleReadings().copy(uptimeS = -1) })
        // 32 characters, counted as Whombat counts them: an emoji is one.
        sampleReadings().radio.copy(operator = "😀".repeat(32))
        sampleReadings().radio.copy(operator = "Example \"Mobile\" \\ é  ")
        Device("Pixel 9 Pro XL (2)+_-.", "17.1.2", "2024-02-29", SystemUpdate.UNKNOWN)
    }

    @Test fun clampMakesAndroidReadingsFit() {
        assertEquals(100, Clamp.percent(101))
        assertEquals(-500, Clamp.tempDeciC(-900))
        assertNull(Clamp.cycles(-1))
        assertEquals(4, Clamp.level(5))
        assertNull(Clamp.rsrp(Clamp.UNAVAILABLE))
        assertEquals(-31, Clamp.rsrp(-3))
        assertEquals(80, Clamp.careLimit(83))
        assertEquals(95, Clamp.careLimit(100))
        assertEquals(Memory(1, 1), Clamp.memory(1L shl 20, 5L shl 20))
        assertEquals("Pixel 9 Pro XL", Clamp.model("Pixel 9 Pro XL"))
        assertEquals("Pixel 9 Pro", Clamp.model("<Pixel> 9™ Pro"))
        assertNull(Clamp.model("™"))
        assertEquals("17", Clamp.android("17"))
        assertEquals("17", Clamp.android("17 QPR1 Beta 2"))
        assertNull(Clamp.android("CP4A.261205"))
        assertNull(Clamp.android("171"))
        assertNull(Clamp.patch("2026-02-30"))
        assertEquals("0.19.0-debug", Clamp.version("0.19.0-debug"))
        assertNull(Clamp.version("0.19.0-Debug"))
        assertEquals("ExampleMobile", Clamp.operator("Example<b>&\nMobile".replace("<b>", "")))
        assertNull(Clamp.operator(" \n "))
        assertEquals(32, Clamp.operator("😀".repeat(40))!!.codePointCount(0, 64))
        Radio(RadioService.IN, Clamp.operator("x".repeat(99)), Rat.LTE, 2, null, null, null, roaming = false, mobileData = true)
    }
}
