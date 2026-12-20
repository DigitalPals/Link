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
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.api.TranscriptResponse
import nl.digitalpals.link.api.TranscriptSegment
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.api.Transcripts
import nl.digitalpals.link.api.TranscriptsPatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Transcripts: the settings merge and notice against the call service's vectors, the marks and the conversation. */
class TranscriptRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)

    private fun transcripts(o: JsonObject) = Transcripts(o.getValue("enabled").jsonPrimitive.boolean)

    /** contract/testdata/transcripts_rules.json `patch_cases`, with contract.TranscriptsNotice. */
    @Test
    fun patchCasesMatchTheContract() {
        val cases = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/transcripts_rules.json"))
            .jsonObject.getValue("patch_cases").jsonArray
        assertTrue(cases.size >= 6)
        for (c in cases.map { it.jsonObject }) {
            val about = c.getValue("about").jsonPrimitive.content
            val stored = transcripts(c.getValue("stored").jsonObject)
            // The request's transcripts as sent: decoded by the app's own type.
            val patch = c.getValue("patch").let { if (it is JsonNull) null else LinkJson.decodeFromJsonElement(TranscriptsPatch.serializer(), it) }
            val result = TranscriptRules.merge(stored, patch)
            val error = c.getValue("error").let { if (it is JsonNull) null else it.jsonObject }
            val notice = c.getValue("notice").jsonPrimitive.contentOrNull
            if (error == null) {
                val want = transcripts(c.getValue("want").jsonObject)
                assertEquals(about, TranscriptRules.Merge.Ok(want), result)
                assertEquals(about, notice, TranscriptRules.notice(stored, want))
            } else {
                assertEquals(about, 422, error.getValue("status").jsonPrimitive.int)
                assertEquals(about, "invalid_field", error.getValue("code").jsonPrimitive.content)
                assertEquals(about, TranscriptRules.Merge.Invalid(error.getValue("field").jsonPrimitive.content), result)
                assertNull(about, notice)
            }
        }
    }

    @Test
    fun theSwitchsWords() {
        assertEquals("Transcripts", TranscriptRules.SWITCH)
        assertEquals("Calls are recorded, transcribed and summarised at home", TranscriptRules.switchLine(Transcripts(true)))
        assertEquals("Off: calls aren't recorded", TranscriptRules.switchLine(Transcripts(false)))
        // The lines say where it happens, that the audio goes, and that no one hears an announcement.
        assertTrue(TranscriptRules.HOW.contains("at home"))
        assertTrue(TranscriptRules.HOW.contains("audio is deleted afterwards"))
        assertTrue(TranscriptRules.HOW.contains("announcement"))
        assertEquals("Nothing changed.", TranscriptRules.refusal("transcripts"))
        assertEquals(QuietHoursRules.NOT_TAKEN, TranscriptRules.refusal(null))
    }

    @Test
    fun timesFromTheStartOfTheCall() {
        assertEquals("0:00", TranscriptRules.time(0))
        assertEquals("0:02", TranscriptRules.time(2_400))
        assertEquals("12:40", TranscriptRules.time(760_999))
        assertEquals("1:04:09", TranscriptRules.time(3_849_000))
        assertEquals("2:00:00", TranscriptRules.time(7_200_000))
        assertEquals("0:00", TranscriptRules.time(-5))
    }

    @Test
    fun theConversationNamesEachSide() {
        val ready = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_ready.json"))
        val turns = TranscriptRules.turns(ready, "Tandarts De Linde")
        assertEquals(ready.segments.size, turns.size)
        assertEquals(listOf("Tandarts De Linde", "You", "Tandarts De Linde", "You"), turns.map { it.name })
        assertEquals(
            listOf(TranscriptRules.Who.REMOTE, TranscriptRules.Who.OWNER, TranscriptRules.Who.REMOTE, TranscriptRules.Who.OWNER),
            turns.map { it.who },
        )
        assertEquals(listOf("0:00", "0:02", "0:07", "0:12"), turns.map { it.time })
        assertEquals(ready.segments.map { it.text }, turns.map { it.text })
        assertEquals("Correct what you said at 0:02", TranscriptRules.editLabel(turns[1]))
        assertEquals("Correct what Tandarts De Linde said at 0:00", TranscriptRules.editLabel(turns[0]))
        // Never the text in a log line.
        assertFalse(turns.first().text in turns.first().toString())

        // Neither the assistant nor an unknown speaker should appear as “You”.
        val later = TranscriptResponse(
            "c",
            TranscriptState.READY,
            segments = listOf(
                TranscriptSegment("assistant", 0, 900, "Goedemiddag, u spreekt met de assistent van Alex."),
                TranscriptSegment("someone_new", 1_000, 1_900, "Hallo."),
            ),
        )
        assertEquals(listOf("Assistant", "06 1234 5678"), TranscriptRules.turns(later, "06 1234 5678").map { it.name })
        assertEquals(listOf(TranscriptRules.Who.ASSISTANT, TranscriptRules.Who.REMOTE), TranscriptRules.turns(later, "x").map { it.who })
    }

    private fun entry(id: String, transcript: String?, start: String = "2026-12-10T18:30:00Z") = HistoryEntry(
        id, "outbound", "completed", "completed", null, null, RemoteParty("+31612345678", "allowed"),
        start, start.replace(":00Z", ":10Z"), start.replace("30:00Z", "33:00Z"), transcript,
    )

    @Test
    fun recentsMarksAreQuiet() {
        assertEquals(TranscriptMark.READY, TranscriptRules.mark(entry("a", "ready")))
        assertEquals(TranscriptMark.PENDING, TranscriptRules.mark(entry("a", "pending")))
        // Failed shows only in the call's detail; none shows nothing.
        assertNull(TranscriptRules.mark(entry("a", "failed")))
        assertNull(TranscriptRules.mark(entry("a", null)))
        assertTrue(TranscriptRules.has(entry("a", "failed")))
        assertFalse(TranscriptRules.has(entry("a", null)))

        val row = RecentsRules.row(entry("a", "pending"), null, null, zone, today)
        assertEquals(TranscriptMark.PENDING, row.transcript)
        assertEquals(listOf("a"), row.transcriptCallIds)
        assertNull(RecentsRules.row(entry("b", null), null, null, zone, today).transcript)
    }

    @Test
    fun aFoldedRowMarksAnyOfItsCalls() {
        // Three calls to the same number on the same day fold into one row, newest first.
        val calls = listOf(
            entry("c3", null, "2026-12-10T18:30:00Z"),
            entry("c2", "failed", "2026-12-10T17:30:00Z"),
            entry("c1", "ready", "2026-12-10T16:30:00Z"),
        )
        val section = RecentsRules.sections(calls, null, null, zone, today, missedOnly = false)
        val row = section.single().rows.single()
        assertEquals(3, row.count)
        assertEquals(TranscriptMark.READY, row.transcript)
        assertEquals(listOf(null, "failed", "ready"), row.transcripts)
        // Each call with a transcript opens its own detail.
        assertEquals(listOf("c2", "c1"), row.transcriptCallIds)
        assertEquals(TranscriptMark.PENDING, TranscriptRules.mark(listOf(entry("x", "failed"), entry("y", "pending"))))
        assertNull(TranscriptRules.mark(listOf(entry("x", "failed"), entry("y", null))))
    }

    @Test
    fun thePersonPageOpensACallsTranscript() {
        val items = People.timeline(
            setOf(ContactNumber.key("+31612345678")!!),
            emptyMap(),
            listOf(entry("a", "ready"), entry("b", null, "2026-12-09T18:30:00Z")),
            emptyList(),
            null,
            zone,
            today,
        )
        val a = items.first { it.key == "c:a" }
        assertEquals("a", a.transcriptCallId)
        assertEquals(TranscriptMark.READY, a.transcript)
        val b = items.first { it.key == "c:b" }
        assertNull(b.transcriptCallId)
        assertNull(b.transcript)
    }

    @Test
    fun theShareCarriesWhoAndWhenThenTheSummary() {
        assertEquals("Anna · Today, 19:30 · talked 3 min\n\nSamen afgesproken.", TranscriptRules.shareText("Anna", "Today, 19:30 · talked 3 min", "Samen afgesproken."))
    }
}
