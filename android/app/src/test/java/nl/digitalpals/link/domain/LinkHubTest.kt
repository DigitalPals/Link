package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.LinkHealth.Overall
import nl.digitalpals.link.domain.LinkHealth.Part
import nl.digitalpals.link.domain.LinkTiles.Id
import nl.digitalpals.link.domain.StatusRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Link tab's health card and its tiles (docs/design/android-redesign, “Link”). */
class LinkHubTest {
    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
    private val now: Instant = Instant.parse("2033-05-18T03:33:20Z")

    private fun fixture(name: String) = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture(name))

    private val good = fixture("status_response.json")
    private val noService = fixture("status_response_no_service.json")
    private val noGateway = fixture("status_response_no_gateway.json")

    private fun card(status: StatusResponse?, notFound: Boolean = false, unreachable: Boolean = false, paused: Boolean = false, stale: Boolean = false) =
        LinkHealth.card(status, notFound, unreachable, paused, stale, now, zone)

    @Test
    fun aHealthyLinkIsAllGoodWithItsWholeChain() {
        val c = card(good)
        assertEquals(Overall.GOOD, c.overall)
        assertEquals("All good", c.title)
        assertEquals("Calls and texts work on both phones", c.line)
        assertEquals(listOf(Part.PHONES, Part.SERVER, Part.PIXEL, Part.LINE), c.nodes.map { it.part })
        assertEquals(listOf("2 ready", "Running", "Online", "4G · good"), c.nodes.map { it.caption })
        assertTrue(c.nodes.all { it.tone == Tone.GOOD })
    }

    @Test
    fun noServiceIsAProblemThatNamesTheFirstBadPart() {
        val c = card(noService)
        assertEquals(Overall.PROBLEM, c.overall)
        assertEquals("Problem", c.title)
        val line = c.nodes.single { it.part == Part.LINE }
        assertEquals("No service", line.caption)
        assertEquals(Tone.BAD, line.tone)
        assertEquals("1 of 2 ready", c.nodes.single { it.part == Part.PHONES }.caption)
        val firstBad = c.nodes.first { it.tone == Tone.BAD }.part
        assertTrue(c.line, c.line.isNotBlank() && (firstBad != Part.LINE || c.line == "Mobile line · No service"))
    }

    @Test
    fun withoutAGatewayThePixelAndTheLineAreRed() {
        // Calls and texts go only through the Pixel: no other line stands in for it.
        val c = card(noGateway)
        assertEquals("None", c.nodes.single { it.part == Part.PIXEL }.caption)
        assertEquals(Tone.BAD, c.nodes.single { it.part == Part.PIXEL }.tone)
        assertEquals("No Pixel", c.nodes.single { it.part == Part.LINE }.caption)
        assertEquals(Tone.BAD, c.nodes.single { it.part == Part.LINE }.tone)
        assertEquals(Overall.PROBLEM, c.overall)
        assertEquals("Asterisk isn't connected", c.line)
        // With the server well, the card names the missing Pixel.
        val noPixel = good.copy(gateway = noGateway.gateway)
        val p = card(noPixel)
        assertEquals(Overall.PROBLEM, p.overall)
        assertEquals("No Pixel paired", p.line)
        assertEquals(listOf(Tone.GOOD, Tone.GOOD, Tone.BAD, Tone.BAD), p.nodes.map { it.tone })
    }

    @Test
    fun onlyReadyPixelRoutesAreDescribedAsWorking() {
        fun routes(calls: String, sms: String) = card(good.copy(gateway = good.gateway.copy(calls = calls, sms = sms)))
        assertEquals("Calls are off · Texts work", routes("off", "ready").line)
        assertEquals("Calls work · Texts are off", routes("ready", "off").line)
        assertEquals("Calls and texts are off", routes("off", "off").line)
        assertEquals(Overall.CHECK, routes("unavailable", "ready").overall)
        assertEquals(Overall.CHECK, routes("ready", "unavailable").overall)
    }

    @Test
    fun withoutAnAnswerTheCardSaysWhy() {
        assertEquals(LinkHealth.Card(Overall.UNKNOWN, "Not known", "Status needs a newer Link server", emptyList()), card(null, notFound = true))
        assertEquals("Can't reach the Link server", card(null, unreachable = true).line)
        assertEquals("This phone is paused on the server", card(null, paused = true).line)
        assertEquals("Checking…", card(null).line)
        // A kept answer from before Link stopped answering is a problem, its chain kept.
        val stale = card(good, unreachable = true, stale = true)
        assertEquals(Overall.PROBLEM, stale.overall)
        assertEquals("Can't reach the Link server", stale.line)
        assertEquals(4, stale.nodes.size)
    }

    @Test
    fun theHeadLineSaysHowOldTheCardIs() {
        assertEquals("At home · checked 4 s ago", LinkHealth.headLine("At home", 1_000L, 5_000L))
        assertEquals("Away · checked 2 min ago", LinkHealth.headLine("Away", 0L, 150_000L))
        assertEquals("At home", LinkHealth.headLine("At home", null, 5_000L))
    }

    @Test
    fun tilesKeepTheirOrderAndHiddenOnesAcrossSaving() {
        assertEquals(LinkTiles.DEFAULT, LinkTiles.parse(null))
        val moved = LinkTiles.move(LinkTiles.DEFAULT, Id.TRANSCRIPTS, -1)
        assertEquals(listOf(Id.QUIET_HOURS, Id.TRANSCRIPTS, Id.ASSISTANT, Id.PIXEL_CALLS, Id.PIXEL_TEXTS), moved.order)
        val hidden = LinkTiles.toggle(moved, Id.PIXEL_TEXTS)
        assertEquals(listOf(Id.QUIET_HOURS, Id.TRANSCRIPTS, Id.ASSISTANT, Id.PIXEL_CALLS), hidden.shown)
        val text = LinkTiles.encode(hidden)
        assertEquals("quiet_hours,transcripts,assistant,pixel_calls,-pixel_texts", text)
        assertEquals(hidden, LinkTiles.parse(text))
        // Nothing moves past the ends; unknown keys go, missing tiles come back at the end.
        assertEquals(LinkTiles.DEFAULT, LinkTiles.move(LinkTiles.DEFAULT, Id.QUIET_HOURS, -1))
        assertEquals(LinkTiles.DEFAULT, LinkTiles.move(LinkTiles.DEFAULT, Id.PIXEL_TEXTS, 1))
        // Without a paired Pixel the editor lists three tiles: a move skips the ones it doesn't show.
        val offered = setOf(Id.QUIET_HOURS, Id.ASSISTANT, Id.TRANSCRIPTS)
        val pixelFirst = LinkTiles.Layout(listOf(Id.PIXEL_CALLS, Id.QUIET_HOURS, Id.PIXEL_TEXTS, Id.ASSISTANT, Id.TRANSCRIPTS), emptySet())
        assertEquals(
            listOf(Id.PIXEL_CALLS, Id.ASSISTANT, Id.PIXEL_TEXTS, Id.QUIET_HOURS, Id.TRANSCRIPTS),
            LinkTiles.move(pixelFirst, Id.QUIET_HOURS, 1, offered).order,
        )
        assertEquals(pixelFirst, LinkTiles.move(pixelFirst, Id.QUIET_HOURS, -1, offered))
        val older = LinkTiles.parse("assistant,something_new,-quiet_hours")
        assertEquals(listOf(Id.ASSISTANT, Id.QUIET_HOURS, Id.TRANSCRIPTS, Id.PIXEL_CALLS, Id.PIXEL_TEXTS), older.order)
        assertEquals(setOf(Id.QUIET_HOURS), older.hidden)
    }
}
