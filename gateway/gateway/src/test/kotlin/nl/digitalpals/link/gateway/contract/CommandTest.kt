package nl.digitalpals.link.gateway.contract

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Remote control on the wire: the same fixtures and vectors as Link's command_test.go. */
class CommandTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/$name")).readText().removeSuffix("\n")

    private inline fun <reified T : Message> message(name: String): T =
        checkNotNull(decode<T>(fixture("$name.json").toByteArray()))

    /** Plain cells only: the vectors have no quoted commas. */
    private fun rows(name: String) = fixture(name).lines().drop(1).map { it.split(',') }

    private fun quote(value: String) = Json.encodeToString(JsonPrimitive(value))

    @Test fun challengeCommandIsTheLastFieldAndFollowsTheVectors() {
        assertEquals("command", COMMAND_READ)
        assertEquals("reconnect", RECONNECT_READ)
        assertEquals("/gateway/v1/logs", LOGS_PATH)
        val raw = fixture("challenge-command.json")
        val command = ""","command":{"id":"0f1e2d3c4b5a6978","kind":"restart"}"""
        assertEquals(fixture("challenge-charge-limit.json").removeSuffix("}") + command + "}", raw)
        val challenge = message<Challenge>("challenge-command")
        assertEquals("0f1e2d3c4b5a6978", challenge.command?.id)
        assertEquals(CommandKind.restart, challenge.command?.kind)
        assertEquals(80, challenge.chargeLimit)
        assertEquals(raw, encode(challenge).decodeToString())
        // Without a charge limit, and without a command (an older Link) it is the older challenge.
        val alone = fixture("challenge.json").removeSuffix("}") + command + "}"
        assertNotNull(decode<Challenge>(alone.encodeToByteArray())?.command)
        assertNull(message<Challenge>("challenge-charge-limit").command)
        for (bad in listOf(
            raw.replace(command, ""","command":null"""), raw.replace(command, ""","command":{}"""),
            raw.replace(""""chargeLimit":80$command""", command.drop(1) + ""","chargeLimit":80"""),
            raw.replace(""""kind":"restart"}""", """"kind":"restart","extra":1}"""),
            raw.replace("""{"id":"0f1e2d3c4b5a6978","kind":"restart"}""", """{"kind":"restart","id":"0f1e2d3c4b5a6978"}"""),
            raw.replace(""""kind":"restart"""", """"kind":"test_call""""),
        )) assertNull(bad, decode<Challenge>(bad.encodeToByteArray()))
        for ((field, value, valid) in rows("commands.csv")) {
            val text = when (field) {
                "id" -> raw.replace(""""id":"0f1e2d3c4b5a6978"""", "\"id\":${quote(value)}")
                "kind" -> raw.replace(""""kind":"restart"""", "\"kind\":${quote(value)}")
                else -> continue
            }
            assertEquals("$field $value", valid == "true", decode<Challenge>(text.encodeToByteArray()) != null)
            if (field == "id") assertEquals(value, valid == "true", commandId(value))
        }
    }

    @Test fun reportCommandIsTheLastFieldAndFollowsTheVectors() {
        assertEquals("command", COMMAND_FIELD)
        val raw = fixture("report-command.json")
        val result = ""","command":{"id":"0f1e2d3c4b5a6978","outcome":"done"}"""
        assertEquals(fixture("report-battery.json").removeSuffix("}") + result + "}", raw)
        val report = message<Report>("report-command")
        assertEquals(CommandOutcome.done, report.command?.outcome)
        assertEquals(raw, encode(report).decodeToString())
        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4", clock = report.clock, radio = report.radio, battery = report.battery,
            command = CommandResult("0f1e2d3c4b5a6978", CommandOutcome.done))
        assertEquals(raw, encode(sent).decodeToString())
        for (text in listOf(fixture("report.json").removeSuffix("}") + result + "}", fixture("report-flow.json").removeSuffix("}") + result + "}")) {
            val decoded = checkNotNull(decode<Report>(text.encodeToByteArray())) { text }
            assertEquals(text, encode(decoded).decodeToString())
        }
        val battery = ""","battery":{"health":"good","cycles":312,"care":"on","limit":80}"""
        for (bad in listOf(
            raw.replace(battery + result, result + battery), raw.replace(result, ""","command":null"""),
            raw.replace(result, ""","command":{}"""), raw.replace(""""outcome":"done"}""", """"outcome":"done","detail":"x"}"""),
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        var outcomes = 0
        for ((field, value, valid) in rows("commands.csv")) {
            val text = when (field) {
                "id" -> raw.replace(""""id":"0f1e2d3c4b5a6978"""", "\"id\":${quote(value)}")
                "outcome" -> raw.replace(""""outcome":"done"""", "\"outcome\":${quote(value)}")
                else -> continue
            }
            assertEquals("$field $value", valid == "true", decode<Report>(text.encodeToByteArray()) != null)
            if (field == "outcome" && valid == "true") outcomes++
        }
        assertEquals(CommandOutcome.entries.size, outcomes)
        assertEquals(rows("commands.csv").count { it[0] == "kind" && it[2] == "true" }, CommandKind.entries.size)
        // The longest outcome fits beside every other field at its bounds but a call's.
        val longest = Report(report.nonce, Selection.unverified, Signal.needs_permission, Signal.needs_permission,
            Signal.needs_permission, Signal.needs_permission, Observation(Charge.unplugged, 100, -500, false, false, false),
            "999.999.999-abcdefgh", Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS),
            radio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false),
            battery = Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95),
            command = CommandResult("0f1e2d3c4b5a6978", CommandOutcome.update_installing))
        assertTrue(encode(longest).size <= MAX_BYTES)
    }

    /**
     * Every character [logText] accepts is written the same by this encoder and Link's Go one,
     * which also escapes `<`, `>` and `&` as six-character escapes: Link's canonical check would
     * refuse an upload holding one, so [logText] refuses them.
     */
    @Test fun acceptedLogTextEncodesAsLinkDoes() {
        for (code in 0x20..0x7e) {
            val text = "a" + code.toChar()
            val link = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            if (code.toChar() in "<>&") assertFalse(text, logText(text))
            if (logText(text)) assertEquals(text, link, quote(text))
        }
        for (number in listOf("+31 6 1234 5678", "06-1234 5678", "(06) 12.34.56.78", "06/12345678", "+316 1234567")) {
            assertFalse(number, logText("from $number"))
        }
        assertTrue(logText("codes 123 4567"))
    }

    @Test fun logsFollowTheVectorsAndFitTheirLimit() {
        val raw = fixture("logs.json")
        val logs = message<Logs>("logs")
        assertEquals(message<Poll>("poll").binding, logs.binding)
        assertEquals("0.15.0", logs.version)
        assertEquals(3, logs.lines.size)
        assertEquals(raw, encode(logs).decodeToString())
        assertNotNull(decode<Logs>(raw.replace(""","version":"0.15.0"""", "").encodeToByteArray()))
        for (bad in listOf(
            raw.replace(""""version":"0.15.0"""", """"version":"0.15""""),
            raw.replace(""""at":1796936645123""", """"at":253402300800000"""),
            raw.replace(""""lines":[""", """"lines":[{"at":0,"text":"a"},"""),
            """{"binding":"${logs.binding}","lines":[]}""",
            raw.replace("]}", """],"extra":1}"""),
        )) assertNull(bad, decode<Logs>(bad.encodeToByteArray()))
        val vectors = fixture("log-lines.csv").lines().drop(1)
        assertTrue(vectors.size >= 10)
        for (row in vectors) {
            val cut = row.lastIndexOf(',')
            val text = row.substring(0, cut)
            assertEquals(text, row.substring(cut + 1) == "true", logText(text))
        }
        // The newest lines that fit: 300 short ones, and fewer long ones.
        val short = List(400) { LogLine(1796936645123L + it, "link=paired") }
        val kept = checkNotNull(Logs.fitting(logs.binding, "0.15.0", short))
        assertEquals(MAX_LOG_LINES, kept.lines.size)
        assertEquals(short.last().at, kept.lines.last().at)
        val long = List(MAX_LOG_LINES) { LogLine(MAX_LOG_AT, "a".repeat(MAX_LOG_TEXT)) }
        val fitted = checkNotNull(Logs.fitting(logs.binding, "999.999.999-abcdefgh", long))
        assertTrue(fitted.lines.size < MAX_LOG_LINES)
        assertTrue(encode(fitted).size <= MAX_LOGS_BYTES)
        assertNotNull(decode<Logs>(encode(fitted)))
        assertNull(Logs.fitting(logs.binding, null, emptyList()))
    }
}
