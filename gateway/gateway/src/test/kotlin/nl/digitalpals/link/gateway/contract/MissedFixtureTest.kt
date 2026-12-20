package nl.digitalpals.link.gateway.contract

import org.junit.Assert.*
import org.junit.Test

/**
 * The missed field on the wire: the same fixture Link's missed_test.go decodes, byte for byte. It ends
 * with a command's outcome, a spam label and the missed call, the order of every field.
 */
class MissedFixtureTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/$name")).readText().removeSuffix("\n")

    @Test fun reportMissedFixtureRoundTripsAndIsLast() {
        assertEquals("missed", MISSED_FIELD)
        val raw = fixture("report-missed.json")
        val field = ""","missed":{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}"""
        // The spam fixture's label, as it follows the battery there.
        val spam = fixture("report-spam.json").removePrefix(fixture("report-battery.json").removeSuffix("}")).removeSuffix("}")
        assertEquals(""","spam":{"sipCallId":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"}""", spam)
        assertEquals(fixture("report-command.json").removeSuffix("}") + spam + field + "}", raw)

        val report = checkNotNull(decode<Report>(raw.encodeToByteArray()))
        val missed = checkNotNull(report.missed)
        assertEquals(3, missed.seq)
        assertEquals(MissedEnd.missed, missed.end)
        assertEquals("not_admitted", missed.reason)
        assertEquals(24300L, missed.ringMs)
        assertEquals(5200L, missed.agoMs)
        assertEquals("3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c", report.spam?.sipCallId)
        assertNotNull(report.command)
        assertEquals(raw, encode(report).decodeToString())

        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4", clock = report.clock, radio = report.radio, battery = report.battery,
            command = report.command, spam = Spam("3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"),
            missed = MissedCall(3, MissedEnd.missed, "not_admitted", 24300, 5200))
        assertEquals(raw, encode(sent).decodeToString())
        // Missed before the label, or the label after it, is refused.
        val label = ""","spam":{"sipCallId":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"}"""
        assertNull(decode<Report>(raw.replace(label + field, field + label).encodeToByteArray()))
    }
}
