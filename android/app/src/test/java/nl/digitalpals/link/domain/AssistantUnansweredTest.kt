package nl.digitalpals.link.domain

import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.HistoryAssistant
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An assistant call that ends in `assistant_failed` (contract 4.16): without assistant data the
 * assistant never answered, so the caller got busy and it is a missed call; with it, the
 * assistant answered and then stopped working. The shared fixtures, then the live words.
 */
class AssistantUnansweredTest {
    private val zone = ZoneId.of("Europe/Amsterdam")

    @Test
    fun anAssistantThatCouldNotAnswerIsAMissedCallNotAFailure() {
        val entry = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_assistant_unanswered.json")).entries.single()
        val row = RecentsRules.row(entry, "self", null, zone, LocalDate.of(2026, 12, 10))
        assertTrue(row.missed)
        assertEquals("Missed · 22:04 · assistant couldn't answer", row.subtitle)
        // Said once: the open row adds only when it was.
        assertEquals("Today, 22:04", row.detail)
        assertEquals(1, Regex("couldn't answer").findAll(row.subtitle + " " + row.detail).count())
        assertEquals("Withheld number", row.title)
        assertNull(row.callBack)
        assertEquals("22:04 · the assistant couldn't answer", RecentsRules.callLine(entry, zone))
        // Nothing promises the caller reached voicemail.
        assertFalse("voicemail" in row.subtitle + row.detail)
        // After it answered, the assistant's own outcome says it stopped working.
        val after = entry.copy(
            outcome = "assistant",
            device = "assistant",
            assistant = HistoryAssistant(answeredAt = "2026-12-10T21:04:10Z", outcome = AssistantOutcome.FAILED),
        )
        val failed = RecentsRules.row(after, "self", null, zone, LocalDate.of(2026, 12, 10))
        assertFalse(failed.missed)
        assertEquals("Assistant failed · 22:04", failed.subtitle)
        assertTrue(failed.detail, failed.detail.endsWith("the assistant stopped working"))
        // The live view says the same.
        assertEquals("The assistant couldn't answer the call", ReceptionistRules.liveEnded(EndReason.ASSISTANT_FAILED, answered = false))
        assertEquals("The assistant stopped working", ReceptionistRules.liveEnded(EndReason.ASSISTANT_FAILED, answered = true))
        assertEquals("The assistant couldn't answer the call", ReceptionistRules.liveEnded(EndReason.DECLINED))
        // A ringing phone's end, from the call service's view of that call: a missed call.
        val view = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant_unanswered.json"))
        assertEquals(CallEnd("Missed call", "the assistant couldn't answer", missed = true), CallRules.endOf(view))
        assertEquals(CallEnd("Missed call", "the assistant couldn't answer", missed = true), CallRules.endOfPush(EndReason.ASSISTANT_FAILED))
        // A genuine decline keeps its word.
        assertEquals(CallEnd("Declined"), CallRules.endOfPush(EndReason.DECLINED))
        assertEquals("declined", CallRules.reasonText(EndReason.DECLINED))
    }
}
