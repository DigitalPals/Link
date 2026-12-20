package nl.digitalpals.link.domain

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.AssistantMessage
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.Receptionist
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.api.TranscriptResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The receptionist: the merge, checks and notice against the call service's vectors, and the words the app shows. */
class ReceptionistRulesTest {
    private fun group(o: JsonObject) = Receptionist(
        o.getValue("enabled").jsonPrimitive.boolean,
        o.getValue("answer_after_s").jsonPrimitive.int,
        o.getValue("during_quiet_hours").jsonPrimitive.boolean,
        voice = o.getValue("voice").jsonPrimitive.content,
        spamToAssistant = o["spam_to_assistant"]?.jsonPrimitive?.boolean,
    )

    /** The request's receptionist as sent: decoded by the app's own type. */
    private fun patch(o: JsonObject?): ReceptionistPatch? = o?.let { LinkJson.decodeFromJsonElement(ReceptionistPatch.serializer(), it) }

    /** contract/testdata/receptionist_rules.json `patch_cases`, with contract.ReceptionistNotice. */
    @Test
    fun patchCasesMatchTheContract() {
        val cases = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/receptionist_rules.json"))
            .jsonObject.getValue("patch_cases").jsonArray
        assertTrue(cases.size >= 15)
        for (c in cases.map { it.jsonObject }) {
            val about = c.getValue("about").jsonPrimitive.content
            val stored = group(c.getValue("stored").jsonObject)
            val p = c.getValue("patch").let { if (it is JsonNull) null else it.jsonObject }
            val result = ReceptionistRules.merge(stored, patch(p))
            val error = c.getValue("error").let { if (it is JsonNull) null else it.jsonObject }
            val notice = c.getValue("notice").jsonPrimitive.contentOrNull
            if (error == null) {
                val want = group(c.getValue("want").jsonObject)
                assertEquals(about, ReceptionistRules.Merge.Ok(want), result)
                assertEquals(about, notice, ReceptionistRules.notice(stored, want))
            } else {
                assertEquals(about, 422, error.getValue("status").jsonPrimitive.int)
                assertEquals(about, "invalid_field", error.getValue("code").jsonPrimitive.content)
                val invalid = result as? ReceptionistRules.Merge.Invalid ?: throw AssertionError("$about: $result")
                assertEquals(about, error.getValue("field").jsonPrimitive.contentOrNull, invalid.field)
                assertNull(about, notice)
            }
        }
    }

    @Test
    fun theDelaysAreTenToTwentySeconds() {
        assertEquals((10..20).toList(), ReceptionistRules.ANSWER_AFTER)
        assertTrue(ReceptionistRules.ANSWER_AFTER.all(ReceptionistRules::answerAfterValid))
        listOf(0, 9, 21, 30, -15).forEach { assertFalse("$it", ReceptionistRules.answerAfterValid(it)) }
        assertTrue(ReceptionistRules.DEFAULT_ANSWER_AFTER_S in ReceptionistRules.ANSWER_AFTER)
    }

    @Test
    fun theVoicesAreTheServers() {
        assertEquals(listOf("cedar"), ReceptionistRules.VOICES)
        assertEquals(ReceptionistRules.VOICES.first(), ReceptionistRules.DEFAULT_VOICE)
        listOf("", "CEDAR", "cedar ", "Cedar", "nl-nl-other").forEach { assertFalse(it, ReceptionistRules.voiceValid(it)) }
        // A server older than the voice sends none: the default.
        assertEquals(ReceptionistRules.DEFAULT_VOICE, Receptionist(false, 15, true).voice)
        val voices = LinkJson.parseToJsonElement(RepoFiles.fixture("assistant_voices_response.json")).jsonObject.getValue("voices").jsonArray
        assertEquals(ReceptionistRules.VOICES, voices.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        assertEquals("Link can't use that voice.", ReceptionistRules.refusal("receptionist.voice"))
    }

    @Test
    fun theSettingsWords() {
        assertEquals("Answers calls you don't pick up after 15\u00A0s", ReceptionistRules.switchLine(Receptionist(true, 15, true)))
        assertEquals("Off: calls you don't pick up go to voicemail", ReceptionistRules.switchLine(Receptionist(false, 15, true)))
        assertEquals("Answers at once while quiet hours apply", ReceptionistRules.quietHoursLine(Receptionist(true, 15, true)))
        assertEquals("During quiet hours callers go to voicemail", ReceptionistRules.quietHoursLine(Receptionist(true, 15, false)))
        // Why at most 20 s, and what it is (the same words as the iPhone's): callers' voices go
        // to OpenAI, Dutch unless the caller speaks another language, never Alex, and Link keeps
        // the message and transcript even with Transcripts off (contract 4.16).
        assertTrue("30 s" in ReceptionistRules.ANSWER_AFTER_LINE)
        assertEquals(
            "When you don't answer, an assistant answers for you. " +
                "Callers talk to OpenAI, so their voices go to OpenAI. " +
                "It speaks Dutch unless the caller uses another language, says it's your assistant and never pretends to be you. " +
                "It takes a message or puts the caller through. " +
                "Link keeps the message and a transcript of each call it answers, even with Transcripts off.",
            ReceptionistRules.HOW,
        )
        assertEquals("Link can't use that delay.", ReceptionistRules.refusal("receptionist.answer_after_s"))
        assertEquals("Nothing changed.", ReceptionistRules.refusal("receptionist"))
    }

    /** The suspected spam switch (contract 4.19): its words, and only for a Link that sends it. */
    @Test
    fun theSpamSwitch() {
        assertEquals("Suspected spam goes to the assistant", ReceptionistRules.SPAM_TO_ASSISTANT)
        assertEquals("Google Phone on the Pixel flags the call", ReceptionistRules.SPAM_TO_ASSISTANT_LINE)
        assertTrue(ReceptionistRules.spamSwitchShown(Receptionist(false, 15, true, spamToAssistant = true)))
        assertTrue(ReceptionistRules.spamSwitchShown(Receptionist(false, 15, true, spamToAssistant = false)))
        assertFalse(ReceptionistRules.spamSwitchShown(Receptionist(false, 15, true)))
        // It never sends a server.changed notice, also with the assistant on.
        val on = Receptionist(true, 15, true, spamToAssistant = true)
        assertNull(ReceptionistRules.notice(on, on.copy(spamToAssistant = false)))
        assertEquals(ServerAlerts.RECEPTIONIST_ON, ReceptionistRules.notice(on, on.copy(spamToAssistant = false, answerAfterS = 12)))
    }

    @Test
    fun outcomesInWords() {
        val m = AssistantMessage("Anna de Vries", "Over de offerte", "0612345678", urgent = true)
        assertEquals("Message from Anna de Vries", ReceptionistRules.outcome(AssistantOutcome.MESSAGE, m))
        assertEquals("Message", ReceptionistRules.outcome(AssistantOutcome.MESSAGE, m.copy(callerName = null)))
        assertEquals("Put through", ReceptionistRules.outcome(AssistantOutcome.PUT_THROUGH, null))
        assertEquals("No message", ReceptionistRules.outcome(AssistantOutcome.NO_MESSAGE, null))
        assertEquals("Assistant failed", ReceptionistRules.outcome(AssistantOutcome.FAILED, null))
        // A newer server's outcome still reads as the assistant's call.
        assertEquals("Assistant", ReceptionistRules.outcome("voicemail", null))
        assertEquals("06 1234 5678", ReceptionistRules.callbackDisplay("0612345678"))
        assertEquals("020 123 4567", ReceptionistRules.callbackDisplay("+31201234567"))
    }

    /** Recents (fixture history_response_assistant.json): the outcome, the urgent mark, and the detail opens. */
    @Test
    fun recentsRowsOfAssistantCalls() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val today = LocalDate.of(2026, 12, 10)
        val entries = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_assistant.json")).entries
        val (message, put) = entries.map { RecentsRules.row(it, "3f6c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f", null, zone, today) }
        assertEquals(RowIcon.ASSISTANT, message.icon)
        assertEquals("Message from Jan de Vries · 21:58", message.subtitle)
        assertTrue(message.urgent)
        assertFalse(message.missed)
        assertFalse(message.unseen)
        assertEquals("Today, 21:58 · the assistant took a message", message.detail)
        assertEquals(listOf(message.callId), message.transcriptCallIds)
        assertEquals(RowIcon.IN, put.icon)
        assertEquals("Put through · Answered on Galaxy Z Fold8 · 21:55 · 2 min", put.subtitle)
        assertFalse(put.urgent)
        // Put through without a transcript: its detail still opens, on what the assistant did.
        assertEquals(listOf(put.callId), put.transcriptCallIds)
        assertTrue(put.detail.endsWith("put through by the assistant"))
        assertEquals("21:58 · the assistant took a message", RecentsRules.callLine(entries[0], zone))
        assertFalse(RecentsRules.countsAsMissed(entries[0]))
    }

    /** The detail's conversation: the assistant's turns read “Assistant”. */
    @Test
    fun theAssistantSpeaksAsAssistant() {
        val t = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_assistant.json"))
        val turns = TranscriptRules.turns(t, "06 1234 5678")
        assertEquals(listOf("Assistant", "06 1234 5678", "Assistant", "06 1234 5678", "Assistant"), turns.map { it.name })
        assertEquals(TranscriptRules.Who.ASSISTANT, turns.first().who)
        assertEquals("0:00", turns.first().time)
    }

    /** The push's words are fixed: no name, number or reason. */
    @Test
    fun theNoticeIsFixed() {
        assertEquals("The assistant took a message", ReceptionistRules.ALERT_TITLE)
        assertEquals("Open Link to read it.", ReceptionistRules.ALERT_BODY)
    }
}
