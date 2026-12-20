package nl.digitalpals.link.domain

import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.LiveSegment
import nl.digitalpals.link.api.LiveTranscript
import nl.digitalpals.link.api.LiveTranscriptEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The live view's rules (contract 4.16): stages, the upsert by index, gaps, turns and the first name. */
class AssistantLiveRulesTest {
    private val assistantCall: CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant.json"))

    private fun seg(index: Int, text: String, final: Boolean, speaker: String = "remote") = LiveSegment(index, speaker, index * 1_000L, text, final)

    @Test
    fun aPickUpFromTheLiveCardActsOnlyWhileItCan() {
        val id = "5e1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
        fun armed(live: LiveCallUi?) = AssistantLiveRules.armedPickUp(id, live)
        val with = LiveCallUi(id, stage = LiveStage.ASSISTANT)
        assertEquals(AssistantLiveRules.ArmedPickUp.PICK_UP, armed(with))
        // The view doesn't know the call yet, or the assistant is still connecting: it waits.
        assertEquals(AssistantLiveRules.ArmedPickUp.WAIT, armed(null))
        assertEquals(AssistantLiveRules.ArmedPickUp.WAIT, armed(with.copy(callId = "another")))
        assertEquals(AssistantLiveRules.ArmedPickUp.WAIT, armed(LiveCallUi(id)))
        // Tapped while the phones ring: dropped, so the call coming back to the assistant later isn't taken by itself.
        assertEquals(AssistantLiveRules.ArmedPickUp.DROP, armed(with.copy(stage = LiveStage.SCREENING)))
        for (stage in listOf(LiveStage.HERE, LiveStage.ELSEWHERE, LiveStage.ENDED)) {
            assertEquals(stage.name, AssistantLiveRules.ArmedPickUp.DROP, armed(with.copy(stage = stage)))
        }
        assertEquals(AssistantLiveRules.ArmedPickUp.DROP, armed(with.copy(pickingUp = true)))
        assertEquals(AssistantLiveRules.ArmedPickUp.DROP, armed(with.copy(pickUpOffered = false)))
        assertEquals(AssistantLiveRules.ArmedPickUp.DROP, armed(LiveCallUi(id, pickUpOffered = false)))
    }

    @Test
    fun theStageOfEachView() {
        assertEquals(LiveStage.ASSISTANT, AssistantLiveRules.stage(assistantCall))
        assertEquals(LiveStage.CONNECTING, AssistantLiveRules.stage(assistantCall.copy(state = "ringing", device = "assistant")))
        assertEquals(LiveStage.SCREENING, AssistantLiveRules.stage(assistantCall.copy(state = "screening", device = "ringing")))
        assertEquals(LiveStage.HERE, AssistantLiveRules.stage(assistantCall.copy(state = "answering", device = "answered")))
        assertEquals(LiveStage.ELSEWHERE, AssistantLiveRules.stage(assistantCall.copy(state = "connected", device = "answered_elsewhere")))
        assertEquals(LiveStage.ENDED, AssistantLiveRules.stage(assistantCall.copy(state = "ended", device = "assistant", endReason = "caller_cancelled")))
        val screening = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_screening.json"))
        assertEquals(LiveStage.SCREENING, AssistantLiveRules.stage(screening))
    }

    @Test
    fun theFixturesEventMergesIntoTheResponse() {
        val response = LinkJson.decodeFromString(LiveTranscript.serializer(), RepoFiles.fixture("live_transcript_response.json"))
        val event = LinkJson.decodeFromString(LiveTranscriptEvent.serializer(), RepoFiles.fixture("live_transcript_event.json"))
        val merged = AssistantLiveRules.upsert(response.segments, event.segments)
        assertEquals(listOf(0, 1, 2), merged.map { it.index })
        assertEquals(event.segments[0], merged[1])
        assertFalse(AssistantLiveRules.hasGap(merged))
        // The same event again changes nothing.
        assertEquals(merged, AssistantLiveRules.upsert(merged, event.segments))
    }

    @Test
    fun aFinalSegmentNeverChangesAndAnOlderShorterTextNeverWins() {
        val current = listOf(seg(0, "Goedenavond.", true), seg(1, "Hallo, met Jan", false))
        // An older event (shorter text) after a newer one.
        assertEquals(current, AssistantLiveRules.upsert(current, listOf(seg(1, "Hallo", false))))
        // A late, different final text for a final segment.
        assertEquals(current, AssistantLiveRules.upsert(current, listOf(seg(0, "Goedenavond", true))))
        // The final text wins over an unfinished one, even shorter.
        val done = AssistantLiveRules.upsert(current, listOf(seg(1, "Hallo, met Jan.", true)))
        assertTrue(done[1].final)
        // Out of order: sorted by index; negative indexes ignored.
        val sorted = AssistantLiveRules.upsert(emptyList(), listOf(seg(2, "c", false), seg(0, "a", true), seg(1, "b", true), seg(-1, "x", true)))
        assertEquals(listOf(0, 1, 2), sorted.map { it.index })
    }

    @Test
    fun aMissingIndexIsAGap() {
        assertFalse(AssistantLiveRules.hasGap(emptyList()))
        assertFalse(AssistantLiveRules.hasGap(listOf(seg(0, "a", true), seg(1, "b", false))))
        assertTrue(AssistantLiveRules.hasGap(listOf(seg(0, "a", true), seg(2, "c", false))))
        assertTrue(AssistantLiveRules.hasGap(listOf(seg(1, "b", false))))
    }

    @Test
    fun turnsNameTheCallerAndTheAssistant() {
        val turns = AssistantLiveRules.turns(listOf(seg(0, "Goedenavond.", true, "assistant"), seg(1, "Hallo", false)), "Jan de Vries")
        assertEquals(TranscriptRules.Who.ASSISTANT, turns[0].who)
        assertEquals("Assistant", turns[0].name)
        assertEquals(TranscriptRules.Who.REMOTE, turns[1].who)
        assertEquals("Jan de Vries", turns[1].name)
        assertFalse(turns[1].final)
        assertEquals("0:01", turns[1].time)
        assertFalse("Hallo" in turns[1].toString())
    }

    @Test
    fun theFirstNameFollowsTheContractsRule() {
        assertEquals("Anna", AssistantLiveRules.firstName("  Anna "))
        assertEquals("Anna Maria", AssistantLiveRules.firstName("Anna \t Maria"))
        assertEquals("Zoë", AssistantLiveRules.firstName("Zoë"))
        assertNull(AssistantLiveRules.firstName(null))
        assertNull(AssistantLiveRules.firstName("   "))
        assertNull(AssistantLiveRules.firstName("An\u0007na"))
        assertNull(AssistantLiveRules.firstName("An�na"))
        assertNull(AssistantLiveRules.firstName("Anna Maria"))
        // 40 characters fit; a longer name sends its first word.
        val forty = "A".repeat(40)
        assertEquals(forty, AssistantLiveRules.firstName(forty))
        assertEquals("Anna", AssistantLiveRules.firstName("Anna " + "B".repeat(40)))
        assertNull(AssistantLiveRules.firstName("A".repeat(41)))
        // Characters, not UTF-16 units: 40 emoji fit.
        val emoji = "😀".repeat(40)
        assertEquals(emoji, AssistantLiveRules.firstName(emoji))
    }

    @Test
    fun theLiveViewNeverPrintsTheCallerOrWhatIsSaid() {
        val live = LiveCallUi("c1", number = "+31612345678", name = "Anna de Vries", segments = listOf(seg(0, "Over de offerte", false)))
        val text = live.toString()
        assertFalse("+31612345678" in text)
        assertFalse("Anna" in text)
        assertFalse("offerte" in text)
        assertEquals("Anna de Vries", live.who)
        assertEquals("06 1234 5678", LiveCallUi("c1", number = "+31612345678").who)
        assertEquals("Withheld number", LiveCallUi("c1", withheld = true).who)
        assertTrue(LiveCallUi("c1", stage = LiveStage.ASSISTANT).canPickUp)
        assertFalse(LiveCallUi("c1", stage = LiveStage.ASSISTANT, pickingUp = true).canPickUp)
        assertFalse(LiveCallUi("c1", stage = LiveStage.SCREENING).canPickUp)
    }
}
