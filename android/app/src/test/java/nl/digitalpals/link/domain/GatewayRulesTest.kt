package nl.digitalpals.link.domain

import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.GatewayInvitation
import nl.digitalpals.link.api.GatewayReport
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewaySwitches
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.GatewayRules.Act
import nl.digitalpals.link.domain.GatewayRules.Chip
import nl.digitalpals.link.domain.GatewayRules.Failure
import nl.digitalpals.link.domain.GatewayRules.Fix
import nl.digitalpals.link.domain.GatewayRules.Line
import nl.digitalpals.link.domain.GatewayRules.Mark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Gateway's words (docs/design/gateway-settings/README.md section 3), from the shared fixtures. */
class GatewayRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")

    private fun status(name: String) = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture(name))

    private val paired = status("gateway_status_paired.json")
    private val offline = status("gateway_status_offline.json")
    private val empty = paired.copy(state = GatewayStatus.EMPTY, switches = GatewaySwitches(false, false), calls = "off", sms = "off", pixel = null, lastSeenAt = null, appVersion = null)

    private fun line(
        status: GatewayStatus?,
        notFound: Boolean = false,
        unreachable: Boolean = false,
        paused: Boolean = false,
        secondsLeft: Long? = null,
        lastSeen: String? = null,
    ) = GatewayRules.settingsLine(status, notFound, unreachable, paused, secondsLeft, lastSeen)

    private fun pairedWith(calls: Boolean, sms: Boolean, callsRoute: String, smsRoute: String) =
        paired.copy(switches = GatewaySwitches(calls, sms), calls = callsRoute, sms = smsRoute)

    @Test
    fun settingsLineForEveryState() {
        // 404: an older Link without the Gateway: the row hides.
        assertNull(line(null, notFound = true))
        assertNull(line(paired, notFound = true))
        assertEquals(Line("Checking…", Mark.NONE), line(null))
        assertEquals(Line("Can't reach Link", Mark.CHEVRON), line(paired, unreachable = true))
        assertEquals(Line("Not while this phone is paused", Mark.CHEVRON), line(paired, paused = true))
        assertEquals(Line("Not set up on Link", Mark.CHEVRON), line(paired.copy(state = GatewayStatus.UNAVAILABLE)))
        assertEquals(Line("None yet · add a Pixel", Mark.CHEVRON), line(empty))
        assertEquals(Line("Waiting for the Pixel · 4:32 left", Mark.CHEVRON), line(status("gateway_status_invited.json"), secondsLeft = 272))
        assertEquals(Line("Confirm the Pixel · 0:59 left", Mark.WARN), line(status("gateway_status_claimed.json"), secondsLeft = 59))
        assertEquals(Line("Old trial pairing · remove it", Mark.WARN), line(status("gateway_status_legacy_trial.json")))
    }

    @Test
    fun settingsLineWhenPaired() {
        assertEquals(Line("Calls and texts off", Mark.CHEVRON), line(pairedWith(false, false, "off", "off")))
        assertEquals(Line("Calls and texts ready", Mark.TICK), line(pairedWith(true, true, "ready", "ready")))
        // Ready first, then the rest; calls before texts.
        assertEquals(Line("Texts ready · calls not ready", Mark.WARN), line(paired))
        assertEquals(Line("Calls ready · texts not ready", Mark.WARN), line(pairedWith(true, true, "ready", "not_ready")))
        assertEquals(Line("Calls not ready · texts not ready", Mark.WARN), line(pairedWith(true, true, "not_ready", "not_ready")))
        assertEquals(Line("Calls ready", Mark.TICK), line(pairedWith(true, false, "ready", "off")))
        assertEquals(Line("Texts not ready", Mark.WARN), line(pairedWith(false, true, "off", "not_ready")))
        assertEquals(Line("Calls not set up", Mark.WARN), line(pairedWith(true, false, "unavailable", "off")))
        // Every route that is on is offline.
        assertEquals(Line("Offline · last seen 13:56", Mark.WARN), line(offline, lastSeen = "13:56"))
        assertEquals(Line("Offline", Mark.WARN), line(offline.copy(lastSeenAt = null)))
        assertEquals(Line("Texts ready · calls offline", Mark.WARN), line(pairedWith(true, true, "offline", "ready")))
    }

    @Test
    fun countdownUsesLinksClock() {
        val deadline = "2033-05-18T03:38:20Z"
        val deadlineMs = Instant.parse(deadline).toEpochMilli()
        // Link's Date says 03:33:20 when this phone reads 03:33:50: the phone runs 30 s ahead.
        val phone = Instant.parse("2033-05-18T03:33:50Z").toEpochMilli()
        val offset = GatewayRules.clockOffsetMs(Instant.parse("2033-05-18T03:33:20Z"), phone)
        assertEquals(-30_000L, offset)
        assertEquals(300L, GatewayRules.secondsLeft(deadline, offset, phone))
        assertEquals(0L, GatewayRules.clockOffsetMs(null, phone))
        // Rounded up: half a second left still shows 0:01; then 0:00.
        assertEquals(1L, GatewayRules.secondsLeft(deadline, 0, deadlineMs - 500))
        assertEquals(0L, GatewayRules.secondsLeft(deadline, 0, deadlineMs))
        assertEquals(0L, GatewayRules.secondsLeft(deadline, 0, deadlineMs + 10_000))
        assertNull(GatewayRules.secondsLeft(null, 0, phone))
        assertNull(GatewayRules.secondsLeft("soon", 0, phone))

        assertEquals("5:00", GatewayRules.timeLeft(300))
        assertEquals("4:32", GatewayRules.timeLeft(272))
        assertEquals("0:09", GatewayRules.timeLeft(9))
        assertEquals("0:00", GatewayRules.timeLeft(-3))
        // Amber under a minute.
        assertFalse(GatewayRules.timeLow(60))
        assertTrue(GatewayRules.timeLow(59))
        assertEquals(1f, GatewayRules.ringFraction(300))
        assertEquals(0.5f, GatewayRules.ringFraction(150))
        assertEquals(0f, GatewayRules.ringFraction(0))
        // TalkBack hears it once a minute and at 30 s.
        assertEquals("5 minutes left", GatewayRules.spokenTimeLeft(300))
        assertEquals("5 minutes left", GatewayRules.spokenTimeLeft(241))
        assertEquals("4 minutes left", GatewayRules.spokenTimeLeft(240))
        assertEquals("2 minutes left", GatewayRules.spokenTimeLeft(61))
        assertEquals("1 minute left", GatewayRules.spokenTimeLeft(60))
        assertEquals("1 minute left", GatewayRules.spokenTimeLeft(31))
        assertEquals("30 seconds left", GatewayRules.spokenTimeLeft(30))
        assertEquals("30 seconds left", GatewayRules.spokenTimeLeft(1))
        assertEquals("No time left", GatewayRules.spokenTimeLeft(0))
    }

    @Test
    fun lastSeenTexts() {
        val now = Instant.parse("2033-05-18T11:56:30Z") // 13:56:30 in Amsterdam
        fun seen(at: String?) = GatewayRules.lastSeen(at, now, zone)
        assertEquals("Just now", seen("2033-05-18T11:56:25Z"))
        assertEquals("Just now", seen("2033-05-18T11:56:31Z"))
        assertEquals("25 s ago", seen("2033-05-18T11:56:05Z"))
        assertEquals("13:48 · 8 min ago", seen("2033-05-18T11:48:10Z"))
        assertEquals("10:12 · 3 h ago", seen("2033-05-18T08:12:00Z"))
        assertEquals("Yesterday 22:10", seen("2033-05-17T20:10:00Z"))
        assertEquals("3 May 22:10", seen("2033-05-03T20:10:00Z"))
        assertEquals("Not since Link started", seen(null))

        assertEquals("13:48", GatewayRules.lastSeenClock("2033-05-18T11:48:10Z", now, zone))
        assertEquals("yesterday 22:10", GatewayRules.lastSeenClock("2033-05-17T20:10:00Z", now, zone))
        assertEquals("3 May 22:10", GatewayRules.lastSeenClock("2033-05-03T20:10:00Z", now, zone))
        assertNull(GatewayRules.lastSeenClock(null, now, zone))

        // The offline fixture: three minutes without a report.
        val serverNow = Instant.parse("2033-05-18T03:33:20Z")
        assertEquals("The Pixel hasn't reported for 3 minutes", GatewayRules.offlineTitle(offline.lastSeenAt, serverNow, zone))
        assertEquals("The Pixel hasn't reported for a minute", GatewayRules.offlineTitle("2033-05-18T03:32:20Z", serverNow, zone))
        assertEquals("The Pixel hasn't reported since 04:10", GatewayRules.offlineTitle("2033-05-18T02:10:00Z", serverNow, zone))
        assertEquals("The Pixel hasn't reported since Link started", GatewayRules.offlineTitle(null, serverNow, zone))
        assertTrue(GatewayRules.allOnOffline(offline))
        assertFalse(GatewayRules.allOnOffline(paired))
        assertFalse(GatewayRules.allOnOffline(offline.copy(switches = GatewaySwitches(false, false))))
        assertEquals("Updated 4 s ago", GatewayRules.updated(4))
    }

    @Test
    fun versionText() {
        assertEquals("Link Gateway 0.9.4", GatewayRules.version(paired.appVersion))
        assertEquals("Not reported (0.9.3 or older)", GatewayRules.version(status("gateway_status_legacy_trial.json").appVersion))
        assertEquals("Not reported (0.9.3 or older)", GatewayRules.version(" "))
    }

    @Test
    fun switchLines() {
        assertEquals("On · Link uses the Pixel for calls", GatewayRules.switchLine(on = true, selected = true, calls = true))
        assertEquals("Off · Link doesn't use the Pixel for texts", GatewayRules.switchLine(on = false, selected = true, calls = false))
        // Not selected on Link: the switch does nothing yet, on or off.
        assertEquals("Link isn't set up to use the Gateway for texts, so this does nothing yet", GatewayRules.switchLine(on = true, selected = false, calls = false))
        assertEquals("Link isn't set up to use the Gateway for calls, so this does nothing yet", GatewayRules.switchLine(on = false, selected = false, calls = true))
    }

    @Test
    fun rightNowChipsAndReasons() {
        val pixel = paired.pixel!!
        val calls = GatewayRules.route(paired.calls, calls = true, selected = true, pixel = pixel)
        // The fixture: network ready, audio needs a permission, incoming unknown: audio comes first.
        assertEquals(GatewayRules.RouteRow("Calls", Chip.NOT_READY, "Call audio needs a permission on the Pixel"), calls)
        assertEquals("Calls, not ready, call audio needs a permission on the Pixel", calls.spoken)
        assertEquals(GatewayRules.RouteRow("Texts", Chip.READY, "Sending and receiving"), GatewayRules.route(paired.sms, calls = false, selected = true, pixel = pixel))
        assertEquals(GatewayRules.RouteRow("Calls", Chip.READY, "Through the Pixel"), GatewayRules.route("ready", calls = true, selected = true, pixel = pixel))
        assertEquals(GatewayRules.RouteRow("Calls", Chip.OFFLINE, "No word from the Pixel"), GatewayRules.route("offline", calls = true, selected = true, pixel = null))
        assertEquals(GatewayRules.RouteRow("Texts", Chip.OFF, "Switched off"), GatewayRules.route("off", calls = false, selected = true, pixel = pixel))
        assertEquals(
            GatewayRules.RouteRow("Texts", Chip.NOT_SET_UP, "Link isn't set up to use the Gateway for texts"),
            GatewayRules.route("unavailable", calls = false, selected = false, pixel = pixel),
        )
        assertEquals("Link's side failed: its call account", GatewayRules.route("unavailable", calls = true, selected = true, pixel = pixel).reason)
        assertEquals("Link's side failed: its text store", GatewayRules.route("unavailable", calls = false, selected = true, pixel = pixel).reason)

        // The order: SIM, network, then for calls audio and incoming; for texts the texts line.
        val ready = GatewayReport("matched", "ready", "ready", "ready", "ready", 4)
        assertEquals("SIM not found", GatewayRules.blocker(true, ready.copy(selection = "missing", network = "unknown")))
        assertEquals("A different SIM: pair again", GatewayRules.blocker(false, ready.copy(selection = "changed")))
        assertEquals("SIM not checked yet", GatewayRules.blocker(true, ready.copy(selection = "unverified")))
        assertEquals("Mobile network unavailable", GatewayRules.blocker(true, ready.copy(network = "unavailable", audio = "unknown")))
        assertEquals("Call audio not checked yet", GatewayRules.blocker(true, ready.copy(audio = "unknown", incomingSip = "unknown")))
        assertEquals("Calls from Link not checked yet", GatewayRules.blocker(true, ready.copy(incomingSip = "unknown", sms = "unknown")))
        assertEquals("The Pixel needs unlocking", GatewayRules.blocker(false, ready.copy(sms = "needs_unlock")))
        assertEquals("Texts need a permission on the Pixel", GatewayRules.blocker(false, ready.copy(sms = "needs_permission", audio = "unknown")))
        // Every line ready, but Link still says not ready.
        assertEquals("Waiting for the Pixel to sign in for calls", GatewayRules.blocker(true, ready))
        assertEquals("Waiting for the Pixel's next report", GatewayRules.blocker(false, null))
    }

    @Test
    fun pixelLines() {
        val lines = GatewayRules.pixelLines(paired.pixel!!)
        assertEquals(
            listOf(
                "SIM" to "The one it was set up with",
                "Mobile network" to "In service",
                "Calls from Link" to "Not checked yet",
                "Call audio" to "Needs a permission on the Pixel",
                "Texts" to "Ready",
            ),
            lines.map { it.title to it.value },
        )
        assertEquals(listOf(Mark.TICK, Mark.TICK, Mark.QUESTION, Mark.WARN, Mark.TICK), lines.map { it.mark })
        val bad = GatewayRules.pixelLines(GatewayReport("changed", "unavailable", "needs_unlock", "ready", "ready", 4))
        assertEquals("A different SIM: pair again", bad[0].value)
        assertEquals(Mark.ERROR, bad[0].mark)
        assertEquals("Unavailable", bad[1].value)
        assertEquals(Mark.ERROR, bad[1].mark)
        assertEquals("The Pixel needs unlocking", bad[2].value)
        assertEquals("Not found", GatewayRules.simValue("missing"))
    }

    @Test
    fun beforeYouStartChecks() {
        val good = GatewayRules.checks(wifi = true, vpn = false, address = ServerAddress.Kind.HOME)
        assertEquals(listOf(true, true, true, null), good.map { it.ok })
        assertEquals(
            listOf("This phone on Wi-Fi", "Tailscale off", "Link at its home address", "The Pixel in your hand"),
            good.map { it.title },
        )
        assertTrue(good.all { it.fix == null })
        val away = GatewayRules.checks(wifi = false, vpn = true, address = ServerAddress.Kind.TAILSCALE)
        assertEquals(listOf(false, false, false, null), away.map { it.ok })
        assertEquals(listOf(null, Fix.VPN_SETTINGS, Fix.SERVER_ADDRESS, null), away.map { it.fix })
        assertEquals("A VPN is on: Link would see Tailscale", away[1].detail)
        assertEquals("Server address: Tailscale", away[2].detail)
        assertEquals("Turn off", Fix.VPN_SETTINGS.label)
        assertEquals("Use home address", Fix.SERVER_ADDRESS.label)
    }

    @Test
    fun invitationGroupsRoundTripToTheExactBytes() {
        // The Pixel's own test vector (gateway/contract/fixtures/invitation.json) and the API's fixture are one invitation.
        val vector = RepoFiles.text("gateway/contract/fixtures/invitation.json").removeSuffix("\n")
        val api = LinkJson.decodeFromString(GatewayInvitation.serializer(), RepoFiles.fixture("gateway_invitation_response.json")).invitation
        assertEquals(vector, api)
        assertEquals(1, Json.parseToJsonElement(api).jsonObject.getValue("version").jsonPrimitive.int)

        for (perRow in 1..8) {
            val shown = InvitationText.shown(api, perRow)
            // Removing spaces and line breaks gives back exactly the invitation's bytes.
            assertEquals(api, InvitationText.typed(shown))
            assertTrue(api.toByteArray().contentEquals(InvitationText.typed(shown).toByteArray()))
            val rows = InvitationText.rows(api, perRow)
            assertEquals(rows.size, shown.lines().size)
            // Whole groups of four, only the last may be shorter.
            rows.flatten().dropLast(1).forEach { assertEquals(4, it.length) }
            rows.dropLast(1).forEach { assertEquals(perRow, it.size) }
        }
        // The invitation already contains no space, so the grouping never hides one.
        assertFalse(api.any { it == ' ' || it == '\n' })
        assertEquals("{\"ve rsio n\":1\n,\"ho st\":", InvitationText.shown(api, 3).lines().take(2).joinToString("\n").take(24))
    }

    @Test
    fun invitationFitsWholeGroups() {
        // 4 groups need 19 characters; 3 need 14; less than 4 characters still gets one group.
        assertEquals(4, InvitationText.perRow(19 * 11.4f, 11.4f))
        assertEquals(3, InvitationText.perRow(18.9f * 11.4f, 11.4f))
        assertEquals(3, InvitationText.perRow(14 * 10f, 10f))
        assertEquals(5, InvitationText.perRow(24 * 10f, 10f))
        assertEquals(1, InvitationText.perRow(3 * 10f, 10f))
        assertEquals(1, InvitationText.perRow(100f, 0f))
    }

    @Test
    fun invitationCharactersAndSpeech() {
        assertEquals(InvitationText.Kind.DIGIT, InvitationText.kind('0'))
        assertEquals(InvitationText.Kind.LETTER, InvitationText.kind('O'))
        assertEquals(InvitationText.Kind.LETTER, InvitationText.kind('l'))
        assertEquals(InvitationText.Kind.SYMBOL, InvitationText.kind('{'))
        assertEquals(InvitationText.Kind.SYMBOL, InvitationText.kind('_'))
        assertEquals("row 1: open brace, quote, v, e, r, s, i, o", InvitationText.spokenRow(1, listOf("{\"ve", "rsio")))
        assertEquals("capital A, colon, comma, 9", listOf('A', ':', ',', '9').joinToString(", ") { InvitationText.spoken(it) })
        assertEquals(listOf("3f9a", "0c47", "b2e8", "1d65"), InvitationText.codeGroups("3f9a0c47b2e81d65"))
        assertEquals("3 f 9 a, 0 c 4 7, b 2 e 8, 1 d 6 5", InvitationText.spokenCode("3f9a0c47b2e81d65"))
    }

    @Test
    fun everyErrorMapping() {
        fun api(status: Int, code: String) = ApiException(status, code)
        val network = IOException("no route")
        // No answer: reading keeps the last answer greyed; a change shows Can't reach Link with Try again.
        assertEquals(Failure.Unreachable, GatewayRules.failure(Act.READ, network))
        for (act in Act.entries - Act.READ) assertEquals(Failure.Notice("Can't reach Link.", retry = true), GatewayRules.failure(act, network))
        // The app's usual flows.
        for (act in Act.entries) {
            assertEquals(Failure.SignedOut, GatewayRules.failure(act, api(401, "unauthorized")))
            assertEquals(Failure.Paused, GatewayRules.failure(act, api(403, "device_disabled")))
        }
        // Reading.
        assertEquals(Failure.NotFound, GatewayRules.failure(Act.READ, api(404, "not_found")))
        assertEquals(Failure.Unreachable, GatewayRules.failure(Act.READ, api(503, "http_503")))
        // Add gateway (README 3.3).
        assertEquals(Failure.PairAtHome, GatewayRules.failure(Act.ADD, api(403, "gateway_lan_only")))
        assertEquals(Failure.Notice("Another phone already paired a Gateway.", retry = false, reread = true), GatewayRules.failure(Act.ADD, api(409, "gateway_paired")))
        assertEquals(Failure.Notice("Link couldn't make an invitation. Try again in a moment.", retry = true), GatewayRules.failure(Act.ADD, api(503, "gateway_unavailable")))
        // Confirm (README 3.4).
        assertEquals(Failure.PairAtHome, GatewayRules.failure(Act.CONFIRM, api(403, "gateway_lan_only")))
        assertEquals(Failure.ClaimGone, GatewayRules.failure(Act.CONFIRM, api(409, "gateway_not_claimed")))
        assertEquals(Failure.ClaimGone, GatewayRules.failure(Act.CONFIRM, api(422, "invalid_field")))
        assertEquals(Failure.Notice("Link couldn't pair the Pixel. Try again in a moment.", retry = true), GatewayRules.failure(Act.CONFIRM, api(503, "gateway_unavailable")))
        // Switches (README 3.5).
        assertEquals(
            Failure.Notice("The Gateway was removed on another phone.", retry = false, reread = true),
            GatewayRules.failure(Act.TEXTS_ON, api(409, "gateway_not_paired")),
        )
        assertEquals(
            Failure.Notice("Calls weren't turned on: Link couldn't reload its call setup.", retry = true, reread = true),
            GatewayRules.failure(Act.CALLS_ON, api(503, "asterisk_reload_failed")),
        )
        assertEquals(
            Failure.Notice("Calls are off. Link is still reloading its call setup and keeps trying.", retry = false, reread = true),
            GatewayRules.failure(Act.CALLS_OFF, api(503, "asterisk_reload_failed")),
        )
        assertEquals(
            Failure.Notice("Texts weren't turned off: Link couldn't save the change.", retry = true, reread = true),
            GatewayRules.failure(Act.TEXTS_OFF, api(500, "internal")),
        )
        assertEquals(
            Failure.Notice("Calls weren't turned on: Link couldn't save the change.", retry = true, reread = true),
            GatewayRules.failure(Act.CALLS_ON, api(500, "internal")),
        )
        // Remove (README 3.6).
        assertEquals(Failure.Tidying, GatewayRules.failure(Act.REMOVE, api(503, "asterisk_reload_failed")))
        assertEquals(Failure.Notice("Link couldn't remove the Gateway. Try again in a moment.", retry = true, reread = true), GatewayRules.failure(Act.REMOVE, api(500, "internal")))
        assertEquals(Failure.Notice("Link couldn't cancel it. Try again in a moment.", retry = true, reread = true), GatewayRules.failure(Act.CANCEL, api(500, "internal")))
        assertEquals("Calls are on. They work after the Pixel's next report, in about 10 seconds.", GatewayRules.turnedOnNotice(calls = true))
        assertEquals("Texts are on. They work after the Pixel's next report, in about 10 seconds.", GatewayRules.turnedOnNotice(calls = false))
    }
}
