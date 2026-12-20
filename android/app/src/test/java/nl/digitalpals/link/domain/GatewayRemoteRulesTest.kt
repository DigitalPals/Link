package nl.digitalpals.link.domain

import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.GatewayLogs
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewayTiming
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.StatusRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote control, Gateway logs and Call timing (contract 4.10) in plain words. */
class GatewayRemoteRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val now = Instant.parse("2033-05-18T04:00:00Z")

    private val paired = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_paired.json"))
    private val answered = LinkJson.decodeFromString(GatewayCommand.serializer(), RepoFiles.fixture("gateway_command_answered.json"))
    private val sent = LinkJson.decodeFromString(GatewayCommand.serializer(), RepoFiles.fixture("gateway_command_response.json"))
    private val expired = LinkJson.decodeFromString(GatewayCommand.serializer(), RepoFiles.fixture("gateway_command_expired.json"))
    private val timing = LinkJson.decodeFromString(GatewayTiming.serializer(), RepoFiles.fixture("gateway_timing_response.json"))
    private val logs = LinkJson.decodeFromString(GatewayLogs.serializer(), RepoFiles.fixture("gateway_logs_response.json"))

    private fun done(kind: String, outcome: String, answerMs: Long? = null, roundTripMs: Long? = null) = GatewayCommand(
        id = "1", kind = kind, state = if (GatewayRemoteRules.good(outcome)) GatewayCommand.DONE else GatewayCommand.FAILED,
        outcome = outcome, answerMs = answerMs, roundTripMs = roundTripMs, requestedAt = "2033-05-18T03:00:00Z", finishedAt = "2033-05-18T03:00:05Z",
    )

    /** contract.AllGatewayCommandOutcomes and Good(), read from the Go source. */
    @Test
    fun goodMatchesTheContract() {
        val src = RepoFiles.text("server/callsvc/contract/gateway_remote.go")
        val values = Regex("""(GatewayOutcome\w+)\s+GatewayCommandOutcome = "([a-z_]+)"""").findAll(src).associate { it.groupValues[1] to it.groupValues[2] }
        val all = Regex("""GatewayOutcome\w+""").findAll(src.substringAfter("var AllGatewayCommandOutcomes = []GatewayCommandOutcome{").substringBefore("}"))
            .map { values.getValue(it.value) }.toList()
        assertEquals(all, GatewayCommand.OUTCOMES)
        val good = Regex("""GatewayOutcome\w+""").findAll(src.substringAfter("func (o GatewayCommandOutcome) Good() bool {").substringBefore("return true"))
            .map { values.getValue(it.value) }.toSet()
        for (o in all) assertEquals(o, o in good, GatewayRemoteRules.good(o))
        assertFalse(GatewayRemoteRules.good(null))
    }

    @Test
    fun theGridShowsOnlyWhatThePixelCanDo() {
        val buttons = GatewayRemoteRules.buttons(paired.commands!!.supported, running = "0.13.4", published = "0.13.4")
        assertEquals(listOf("Test text", "Restart Gateway", "Reconnect network", "Check for update", "Send logs"), buttons.map { it.label })
        assertEquals(listOf(GatewayCommand.RESTART, GatewayCommand.RECONNECT), buttons.filter { it.confirm }.map { it.kind })
        assertEquals(emptyList<Any>(), GatewayRemoteRules.buttons(emptyList(), "0.13.4", null))
        // A kind this app doesn't know is left out.
        assertEquals(listOf("Send logs"), GatewayRemoteRules.buttons(listOf("send_logs", "format_disk"), null, null).map { it.label })
        val all = GatewayRemoteRules.buttons(GatewayCommand.KINDS, null, null)
        assertEquals(GatewayCommand.KINDS.size, all.size)
        assertEquals("Test call", all.first().label)
    }

    @Test
    fun updateNamesTheNewerVersion() {
        assertEquals("Update to 0.13.5", GatewayRemoteRules.updateLabel("0.13.4", "0.13.5"))
        assertEquals("Update to 0.14.0", GatewayRemoteRules.updateLabel("0.13.10", "0.14.0"))
        assertEquals("Check for update", GatewayRemoteRules.updateLabel("0.13.10", "0.13.9"))
        assertEquals("Check for update", GatewayRemoteRules.updateLabel("0.13.5", "0.13.5"))
        assertEquals("Check for update", GatewayRemoteRules.updateLabel(null, "0.13.5"))
        assertEquals("Check for update", GatewayRemoteRules.updateLabel("0.13.4", null))
    }

    @Test
    fun restartAndReconnectAskFirst() {
        assertEquals("Restart the Gateway?", GatewayRemoteRules.confirm(GatewayCommand.RESTART)!!.title)
        assertTrue(GatewayRemoteRules.confirm(GatewayCommand.RECONNECT)!!.body.contains("airplane mode"))
        assertNull(GatewayRemoteRules.confirm(GatewayCommand.TEST_CALL))
        assertNull(GatewayRemoteRules.confirm(GatewayCommand.SEND_LOGS))
    }

    @Test
    fun theLastCommandIsOnePlainLine() {
        assertEquals("Test call answered after 3.1 s", GatewayRemoteRules.result(answered)!!.text)
        assertEquals(Tone.GOOD, GatewayRemoteRules.result(answered)!!.tone)
        assertEquals("Test text came back after 8.4 s", GatewayRemoteRules.result(paired.commands!!.last)!!.text)
        val open = GatewayRemoteRules.result(sent)!!
        assertTrue(open.open)
        assertEquals("Test call: calling voicemail through the Pixel…", open.text)
        assertTrue(GatewayRemoteRules.result(expired.copy(kind = GatewayCommand.RESTART))!!.text.contains("didn't pick it up"))
        assertEquals("Restart done", GatewayRemoteRules.result(done(GatewayCommand.RESTART, GatewayCommand.OUTCOME_DONE))!!.text)
        assertEquals("The Pixel was busy with a call: try again", GatewayRemoteRules.result(done(GatewayCommand.RECONNECT, GatewayCommand.OUTCOME_BUSY))!!.text)
        assertEquals("Reconnect needs the Pixel's root helper", GatewayRemoteRules.result(done(GatewayCommand.RECONNECT, GatewayCommand.OUTCOME_NO_ROOT))!!.text)
        assertEquals(Tone.WARN, GatewayRemoteRules.result(done(GatewayCommand.RECONNECT, GatewayCommand.OUTCOME_NO_ROOT))!!.tone)
        assertEquals("Test call: no answer within 30 s", GatewayRemoteRules.result(done(GatewayCommand.TEST_CALL, GatewayCommand.OUTCOME_NO_ANSWER))!!.text)
        assertEquals("Update downloaded: it installs once the Pixel is idle", GatewayRemoteRules.result(done(GatewayCommand.CHECK_UPDATE, GatewayCommand.OUTCOME_UPDATE_WAITING))!!.text)
        assertEquals("The Gateway is up to date", GatewayRemoteRules.result(done(GatewayCommand.CHECK_UPDATE, GatewayCommand.OUTCOME_UP_TO_DATE))!!.text)
        assertEquals("Test call answered after 820 ms", GatewayRemoteRules.result(done(GatewayCommand.TEST_CALL, GatewayCommand.OUTCOME_ANSWERED, answerMs = 820))!!.text)
        assertNull(GatewayRemoteRules.result(null))
    }

    @Test
    fun everyKindAndOutcomeHasALine() {
        for (kind in GatewayCommand.KINDS) {
            for (state in listOf(GatewayCommand.PENDING, GatewayCommand.SENT, GatewayCommand.EXPIRED)) {
                val r = GatewayRemoteRules.result(sent.copy(kind = kind, state = state))!!
                assertEquals(state != GatewayCommand.EXPIRED, r.open)
            }
            for (outcome in GatewayCommand.OUTCOMES) {
                val r = GatewayRemoteRules.result(done(kind, outcome))!!
                assertFalse(r.open)
                assertTrue("$kind $outcome", r.text.isNotBlank())
                assertNotEquals("$kind $outcome", "Done", r.text)
            }
        }
    }

    @Test
    fun logsOpenOnlyAfterSendLogsArrived() {
        assertTrue(GatewayRemoteRules.result(done(GatewayCommand.SEND_LOGS, GatewayCommand.OUTCOME_DONE))!!.logs)
        assertFalse(GatewayRemoteRules.result(done(GatewayCommand.SEND_LOGS, GatewayCommand.OUTCOME_FAILED))!!.logs)
        assertFalse(GatewayRemoteRules.result(done(GatewayCommand.RESTART, GatewayCommand.OUTCOME_DONE))!!.logs)
    }

    @Test
    fun everyRefusalHasItsOwnWords() {
        val codes = listOf("gateway_offline", "gateway_busy", "gateway_calls_off", "gateway_sms_off", "gateway_command_unsupported", "gateway_number_unknown")
        val words = codes.map { GatewayRemoteRules.refusal(ApiException(409, it)) }
        assertEquals(codes.size, words.toSet().size)
        assertTrue(words[1].contains("try again"))
        assertEquals(GatewayRemoteRules.CANT_REACH, GatewayRemoteRules.refusal(IOException("down")))
        assertEquals("This Link server has no remote control.", GatewayRemoteRules.refusal(ApiException(404, "not_found")))
        assertTrue(GatewayRemoteRules.rereads(ApiException(409, "gateway_busy")))
        assertFalse(GatewayRemoteRules.rereads(ApiException(422, "gateway_number_unknown")))
    }

    @Test
    fun aCommandStillOpenHoldsTheGrid() {
        assertEquals("One at a time: the buttons work again when this one is done.", GatewayRemoteRules.gridNote(GatewayCommand.KINDS, open = true))
        assertTrue(GatewayRemoteRules.gridNote(emptyList(), open = false)!!.contains("offline"))
        assertNull(GatewayRemoteRules.gridNote(GatewayCommand.KINDS, open = false))
    }

    @Test
    fun callTimingInWords() {
        assertEquals("Two-way audio after 1.3 s · jitter 10 ms", GatewayRemoteRules.timingLine(timing))
        assertEquals(GatewayRemoteRules.TIMING_NONE, GatewayRemoteRules.timingLine(GatewayTiming(emptyList())))
        assertEquals("How fast calls through the Pixel connect", GatewayRemoteRules.timingLine(null))
        assertEquals(GatewayRemoteRules.Medians("1.3 s", "10 ms"), GatewayRemoteRules.medians(timing))
        assertEquals(GatewayRemoteRules.Medians("–", "–"), GatewayRemoteRules.medians(GatewayTiming(emptyList())))
        val rows = GatewayRemoteRules.callRows(timing, now, zone)
        assertEquals("Incoming · Today 05:12", rows[0].title)
        assertEquals("Rings after 820 ms · two-way audio after 1.4 s · jitter 12 ms · 2 gaps", rows[0].line)
        assertTrue(rows[0].gapsWarn)
        assertEquals("Outgoing · Today 04:58", rows[1].title)
        assertTrue(rows[1].line.endsWith("no gaps"))
        assertFalse(rows[1].inbound)
        assertEquals("Rings after 1.3 s", rows[2].line)
    }

    @Test
    fun logsHeadSaysWhenAndWhichVersion() {
        assertEquals("Received today 05:33 · Gateway 0.15.0 · 4 lines", GatewayRemoteRules.logsHead(logs, now, zone))
        assertEquals("04:10:04", GatewayRemoteRules.lineTime(logs.lines[0].at, zone))
    }
}
