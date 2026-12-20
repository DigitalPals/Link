package nl.digitalpals.link.store

import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.GatewayClaim
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.GatewayInvitation
import nl.digitalpals.link.api.GatewayManagementChange
import nl.digitalpals.link.api.GatewayManagementRequest
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewaySwitches
import nl.digitalpals.link.api.GatewaySwitchesRequest
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.GatewayRules.Act
import nl.digitalpals.link.domain.PixelManagementRules
import nl.digitalpals.link.domain.PixelManagementRules.Effect
import nl.digitalpals.link.domain.PixelManagementRules.Setting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Settings › Gateway's state holder against a fake Link that behaves like the call
 * service (contract 4.10): when it reads, what it sends, which answers it keeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayControllerTest {
    private companion object {
        val BASE: Long = Instant.parse("2033-05-18T03:33:20Z").toEpochMilli()
        const val CODE = "3f9a0c47b2e81d65"
        val ZONE: ZoneId = ZoneId.of("Europe/Amsterdam")
        val INVITATION: String by lazy {
            LinkJson.decodeFromString(GatewayInvitation.serializer(), RepoFiles.fixture("gateway_invitation_response.json")).invitation
        }

        fun fixture(name: String) = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture(name))

        val EMPTY = GatewayStatus(
            state = GatewayStatus.EMPTY,
            switches = GatewaySwitches(calls = false, sms = false),
            selected = GatewaySwitches(calls = true, sms = true),
            calls = GatewayStatus.ROUTE_OFF,
            sms = GatewayStatus.ROUTE_OFF,
        )
    }

    /** Link's Gateway endpoints, in memory. Its clock runs [aheadMs] ahead of the phone's. */
    private class FakeLink(private val clock: () -> Long, var status: GatewayStatus = EMPTY, var aheadMs: Long = 0) : GatewayBackend {
        val sent = mutableListOf<String>()
        val patches = mutableListOf<GatewaySwitchesRequest>()
        val codes = mutableListOf<String>()

        /** Thrown by the next request instead of answering. */
        var next: Throwable? = null

        /** Requests wait here until released, their answer already decided. */
        var hold = false
        val held = mutableListOf<CompletableDeferred<Unit>>()

        private fun linkNow() = clock() + aheadMs

        private suspend fun <T> answer(what: String, handle: () -> T): Dated<T> {
            sent += what
            next?.let {
                next = null
                throw it
            }
            val value = handle()
            val date = Instant.ofEpochMilli(linkNow() / 1000 * 1000)
            if (hold) CompletableDeferred<Unit>().also { held += it }.await()
            return Dated(value, date)
        }

        override suspend fun status() = answer("GET") { status }

        override suspend fun invite() = answer("POST invitation") {
            if (status.state == GatewayStatus.PAIRED) throw ApiException(409, "gateway_paired")
            val expires = Instant.ofEpochMilli(linkNow() / 1000 * 1000 + 300_000).toString()
            status = EMPTY.copy(state = GatewayStatus.INVITED, invitationExpiresAt = expires)
            GatewayInvitation(INVITATION, expires)
        }

        override suspend fun confirm(code: String) = answer("POST confirmation") {
            codes += code
            if (status.state != GatewayStatus.CLAIMED || status.claim?.code != code) throw ApiException(409, "gateway_not_claimed")
            status = EMPTY.copy(state = GatewayStatus.PAIRED, calls = GatewayStatus.ROUTE_OFF, sms = GatewayStatus.ROUTE_OFF)
            status
        }

        override suspend fun switches(request: GatewaySwitchesRequest) = answer("PATCH") {
            patches += request
            if (status.state != GatewayStatus.PAIRED) throw ApiException(409, "gateway_not_paired")
            val s = status.switches
            status = status.copy(switches = GatewaySwitches(request.calls ?: s.calls, request.sms ?: s.sms))
            status
        }

        override suspend fun remove() = answer("DELETE") {
            status = EMPTY
            status
        }

        /** Remote control: refused when another command is open or the Pixel can't run it. */
        override suspend fun command(kind: String): GatewayCommand = answer("POST command $kind") {
            val c = status.commands ?: throw ApiException(404, "not_found")
            if (c.last?.open == true) throw ApiException(409, "gateway_busy")
            if (kind !in c.supported) throw ApiException(409, "gateway_command_unsupported")
            val made = GatewayCommand(id = "c${sent.size}", kind = kind, state = GatewayCommand.PENDING, requestedAt = "2033-05-18T03:34:02Z")
            status = status.copy(commands = c.copy(last = made))
            made
        }.value

        /** This Pixel: a change against the newest revision, which then moves on; an older Link has none. */
        val managements = mutableListOf<GatewayManagementRequest>()

        override suspend fun management(request: GatewayManagementRequest) = answer("PATCH management") {
            managements += request
            val m = status.management ?: throw ApiException(404, "not_found")
            val c = request.management
            if (c.revision != m.revision) throw ApiException(409, "settings_changed")
            val next = if (c.reapply == true) m else m.copy(silent = c.silent ?: m.silent, screen = c.screen ?: m.screen, media = c.media ?: m.media)
            status = status.copy(management = next.copy(revision = "r${managements.size}"))
            status
        }

        /** The Pixel claims the open invitation. */
        fun claim(name: String? = "Pixel 8") {
            status = status.copy(state = GatewayStatus.CLAIMED, claim = GatewayClaim(CODE, name))
        }

        fun release(i: Int = 0) = held.removeAt(i).complete(Unit)
    }

    private class Rig(scope: TestScope, status: GatewayStatus = EMPTY, aheadMs: Long = 0) {
        val clock = { BASE + scope.testScheduler.currentTime }
        val link = FakeLink(clock, status, aheadMs)
        var signedOut = 0
        var backendGone = false
        val gw = GatewayController(scope.backgroundScope, { if (backendGone) null else link }, clock) { signedOut++ }
        val state get() = gw.state.value
    }

    private fun TestScope.rig(status: GatewayStatus = EMPTY, aheadMs: Long = 0, load: Boolean = true): Rig {
        val r = Rig(this, status, aheadMs)
        if (load) {
            r.gw.refresh()
            runCurrent()
            r.link.sent.clear()
        }
        return r
    }

    @Test
    fun readsOnceWhenSettingsOpensAndEvery5sOnlyWhileThePageShows() = runTest {
        val r = rig(load = false)
        assertEquals(GatewayRules.Line("Checking…", GatewayRules.Mark.NONE), r.state.settingsLine(r.clock(), ZONE))
        r.gw.refresh()
        runCurrent()
        assertEquals(listOf("GET"), r.link.sent)
        assertEquals(GatewayPage.EMPTY, r.state.page)
        assertEquals("None yet · add a Pixel", r.state.settingsLine(r.clock(), ZONE)!!.text)
        // Settings alone doesn't poll.
        advanceTimeBy(60_000)
        assertEquals(1, r.link.sent.size)

        r.gw.setVisible(true)
        runCurrent()
        assertEquals(2, r.link.sent.size)
        advanceTimeBy(5_001)
        assertEquals(3, r.link.sent.size)
        advanceTimeBy(5_000)
        assertEquals(4, r.link.sent.size)
        // Leaving the page (or the app going to the background) stops it.
        r.gw.setVisible(false)
        advanceTimeBy(60_000)
        assertEquals(4, r.link.sent.size)
    }

    @Test
    fun anOlderLinkHidesTheRow() = runTest {
        val r = rig(load = false)
        r.link.next = ApiException(404, "not_found")
        r.gw.refresh()
        runCurrent()
        assertTrue(r.state.notFound)
        assertNull(r.state.settingsLine(r.clock(), ZONE))
        assertEquals(GatewayPage.UNAVAILABLE, r.state.page)
    }

    @Test
    fun staleAnswersAreDropped() = runTest {
        val r = rig(fixture("gateway_status_paired.json").copy(switches = GatewaySwitches(calls = false, sms = true)))
        r.link.hold = true
        // A read goes out, then the owner turns calls on: the PATCH answers first.
        r.gw.refresh()
        runCurrent()
        r.gw.setSwitch(calls = true, on = true)
        runCurrent()
        assertEquals(listOf("GET", "PATCH"), r.link.sent)
        r.link.release(1)
        runCurrent()
        assertTrue(r.state.status!!.switches.calls)
        // The read's older answer (calls off) arrives late: dropped.
        r.link.release(0)
        runCurrent()
        assertTrue(r.state.status!!.switches.calls)

        // Two reads: the newer answer wins even when the older one comes last.
        r.link.sent.clear()
        r.gw.refresh()
        runCurrent()
        r.link.status = r.link.status.copy(sms = GatewayStatus.ROUTE_OFFLINE)
        r.gw.refresh()
        runCurrent()
        r.link.release(1)
        runCurrent()
        assertEquals(GatewayStatus.ROUTE_OFFLINE, r.state.status!!.sms)
        r.link.release(0)
        runCurrent()
        assertEquals(GatewayStatus.ROUTE_OFFLINE, r.state.status!!.sms)

        // A read sent before a change starts is dropped, and none goes out while it runs.
        r.link.sent.clear()
        r.gw.refresh()
        runCurrent()
        r.gw.askRemove()
        r.gw.remove()
        runCurrent()
        r.gw.refresh()
        runCurrent()
        assertEquals(listOf("GET", "DELETE"), r.link.sent)
        r.link.release(1)
        runCurrent()
        r.link.release(0)
        runCurrent()
        assertEquals(GatewayStatus.EMPTY, r.state.status!!.state)
    }

    @Test
    fun oneChangeAtATime() = runTest {
        val r = rig()
        r.link.hold = true
        r.gw.add()
        r.gw.add()
        runCurrent()
        assertEquals(Act.ADD, r.state.busy)
        r.gw.add()
        r.gw.confirm()
        r.gw.remove()
        runCurrent()
        assertEquals(listOf("POST invitation"), r.link.sent)
        r.link.release()
        runCurrent()
        assertNull(r.state.busy)
        assertEquals(GatewayPage.INVITATION, r.state.page)
    }

    @Test
    fun aSwitchIsUntappableWhileItsPatchRunsAndSendsOnlyItsField() = runTest {
        val r = rig(fixture("gateway_status_paired.json").copy(switches = GatewaySwitches(calls = false, sms = true)))
        r.link.hold = true
        r.gw.setSwitch(calls = true, on = true)
        runCurrent()
        assertTrue(r.state.pending(calls = true))
        assertTrue(r.state.switchOn(calls = true))
        r.gw.setSwitch(calls = true, on = false)
        r.gw.setSwitch(calls = true, on = true)
        runCurrent()
        assertEquals(1, r.link.patches.size)
        r.link.release()
        runCurrent()
        assertFalse(r.state.pending(calls = true))
        // Exactly the contract's request: {"calls": true}, nothing about texts.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_switches_request.json")),
            LinkJson.encodeToJsonElement(GatewaySwitchesRequest.serializer(), r.link.patches.single()),
        )
        assertEquals(GatewayRules.turnedOnNotice(calls = true), r.state.notice!!.text)

        r.link.hold = false
        r.gw.setSwitch(calls = false, on = false)
        runCurrent()
        assertEquals("""{"sms":false}""", LinkJson.encodeToString(GatewaySwitchesRequest.serializer(), r.link.patches.last()))
        assertFalse(r.state.status!!.switches.sms)
        assertTrue(r.state.status!!.switches.calls)
    }

    @Test
    fun confirmSendsExactlyTheClaimsCode() = runTest {
        val r = rig()
        r.gw.add()
        runCurrent()
        r.link.claim()
        r.gw.refresh()
        runCurrent()
        assertEquals(GatewayPage.CONFIRM, r.state.page)
        // The invitation goes once the Pixel claims it.
        assertNull(r.state.invitation)
        r.gw.confirm()
        runCurrent()
        assertEquals(listOf(CODE), r.link.codes)
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_confirmation_request.json")).toString(), """{"code":"$CODE"}""")
        assertEquals(GatewayPage.PAIRED, r.state.page)
        assertEquals(GatewayRules.PAIRED_NOTICE, r.state.notice!!.text)
        assertEquals("Calls and texts off", r.state.settingsLine(r.clock(), ZONE)!!.text)
    }

    @Test
    fun cancelDeletesOnlyWhileAFreshAnswerSaysInvitedOrClaimed() = runTest {
        val r = rig()
        r.gw.add()
        runCurrent()
        r.link.sent.clear()
        // Fresh (under 5 s) and invited: DELETE straight away.
        advanceTimeBy(4_000)
        assertTrue(r.gw.back())
        runCurrent()
        assertEquals(listOf("DELETE"), r.link.sent)
        assertEquals(GatewayPage.EMPTY, r.state.page)
        assertNull(r.state.invitation)
        assertEquals(GatewayRules.CANCELLED_NOTICE, r.state.notice!!.text)

        // Older than 5 s: read first; Link says the Pixel paired meanwhile (another phone): no DELETE.
        r.gw.add()
        runCurrent()
        advanceTimeBy(6_000)
        r.link.sent.clear()
        r.link.status = EMPTY.copy(state = GatewayStatus.PAIRED)
        r.gw.cancel()
        runCurrent()
        assertEquals(listOf("GET"), r.link.sent)
        assertEquals(GatewayPage.PAIRED, r.state.page)

        // Older than 5 s and still invited: read, then DELETE.
        r.link.status = EMPTY
        r.gw.refresh()
        runCurrent()
        r.gw.add()
        runCurrent()
        advanceTimeBy(6_000)
        r.link.sent.clear()
        r.gw.cancel()
        runCurrent()
        assertEquals(listOf("GET", "DELETE"), r.link.sent)
        assertEquals(GatewayStatus.EMPTY, r.link.status.state)

        // Nothing open: Back leaves the page and sends nothing.
        r.link.sent.clear()
        assertFalse(r.gw.back())
        r.gw.cancel()
        runCurrent()
        assertEquals(emptyList<String>(), r.link.sent)
    }

    @Test
    fun cancelWithoutAnAnswerSendsNothing() = runTest {
        val r = rig()
        r.gw.add()
        runCurrent()
        r.link.next = IOException("no route to host")
        r.gw.refresh()
        runCurrent()
        assertTrue(r.state.unreachable)
        r.link.sent.clear()
        // Can't reach Link: Back leaves the page; nothing is cancelled on a guess.
        assertFalse(r.gw.back())
        runCurrent()
        assertEquals(emptyList<String>(), r.link.sent)
    }

    @Test
    fun notMyPixelEndsOnTheClaimGoneScreen() = runTest {
        val r = rig()
        r.gw.add()
        runCurrent()
        r.link.claim()
        r.gw.refresh()
        runCurrent()
        r.link.sent.clear()
        r.gw.cancel(notMine = true)
        runCurrent()
        assertEquals(listOf("DELETE"), r.link.sent)
        assertEquals(GatewayPage.CLAIM_GONE, r.state.page)
        assertEquals(GatewayRules.CANCELLED_NOTICE, r.state.notice!!.text)
        r.gw.closeOutcome()
        assertEquals(GatewayPage.EMPTY, r.state.page)
    }

    @Test
    fun theInvitationStaysInMemoryOnlyUntilClaimExpiryOrCancel() = runTest {
        val r = rig()
        r.gw.setVisible(true)
        runCurrent()
        r.gw.add()
        runCurrent()
        assertEquals(INVITATION, r.state.invitation!!.invitation)
        assertEquals(GatewayPage.INVITATION, r.state.page)
        // It never reaches a log through toString.
        assertFalse(r.state.toString().contains("version"))
        assertFalse(r.state.toString().contains(INVITATION))
        // Polls keep it while Link still says invited with its deadline.
        advanceTimeBy(5_001)
        assertNotNull(r.state.invitation)
        assertEquals("Waiting for the Pixel · 4:55 left", r.state.settingsLine(r.clock(), ZONE)!!.text)

        // Link's deadline passes: the next read finds it empty: “ran out”, and the text is gone.
        advanceTimeBy(296_000)
        r.link.status = EMPTY
        advanceTimeBy(5_000)
        assertEquals(GatewayPage.RAN_OUT, r.state.page)
        assertNull(r.state.invitation)
        r.gw.closeOutcome()
        assertEquals(GatewayPage.EMPTY, r.state.page)

        // Another phone made a newer invitation: this one's text is dropped, the page says one is open.
        r.gw.add()
        runCurrent()
        advanceTimeBy(2_000)
        r.link.status = r.link.status.copy(invitationExpiresAt = "2033-05-18T04:00:00Z")
        advanceTimeBy(5_000)
        assertNull(r.state.invitation)
        assertEquals(GatewayPage.INVITATION_OPEN, r.state.page)
        r.gw.setVisible(false)
    }

    @Test
    fun theClaimGoingAwayWhileOnScreenShowsWasntPaired() = runTest {
        val r = rig()
        r.gw.setVisible(true)
        r.gw.add()
        runCurrent()
        r.link.claim()
        advanceTimeBy(5_001)
        assertEquals(GatewayPage.CONFIRM, r.state.page)
        r.link.status = EMPTY
        advanceTimeBy(5_000)
        assertEquals(GatewayPage.CLAIM_GONE, r.state.page)
        r.gw.setVisible(false)
    }

    @Test
    fun theCountdownUsesLinksClockAndPollsJustAfterTheDeadline() = runTest {
        // Link's clock runs 30 s behind this phone's.
        val r = rig(aheadMs = -30_000)
        r.gw.add()
        runCurrent()
        assertEquals(-30_000L, r.state.offsetMs)
        assertEquals(300L, r.state.secondsLeft(r.clock()))
        assertEquals(GatewayRules.POLL_MS, r.gw.nextPollMs())
        advanceTimeBy(297_000)
        assertEquals(3L, r.state.secondsLeft(r.clock()))
        assertEquals(3_250L, r.gw.nextPollMs())
        advanceTimeBy(4_000)
        assertEquals(0L, r.state.secondsLeft(r.clock()))
        assertEquals(1_000L, r.gw.nextPollMs())
    }

    @Test
    fun addAwayFromHomeShowsPairAtHome() = runTest {
        val r = rig()
        r.link.next = ApiException(403, "gateway_lan_only")
        r.gw.add()
        runCurrent()
        assertEquals(GatewayPage.NOT_AT_HOME, r.state.page)
        // Back leaves the page; the card goes with it.
        assertFalse(r.gw.back())
        assertEquals(GatewayPage.EMPTY, r.state.page)
        // Try again from home works.
        r.link.next = ApiException(403, "gateway_lan_only")
        r.gw.add()
        runCurrent()
        r.gw.add()
        runCurrent()
        assertEquals(GatewayPage.INVITATION, r.state.page)
    }

    @Test
    fun confirmAfterTheClaimWentShowsWasntPaired() = runTest {
        val r = rig()
        r.gw.add()
        runCurrent()
        r.link.claim()
        r.gw.refresh()
        runCurrent()
        // A newer invitation replaced the claim on Link.
        r.link.status = EMPTY
        r.gw.confirm()
        runCurrent()
        assertEquals(GatewayPage.CLAIM_GONE, r.state.page)
        assertEquals(listOf(CODE), r.link.codes)
        // It reads the state again underneath.
        r.gw.closeOutcome()
        assertEquals(GatewayPage.EMPTY, r.state.page)

        // 403 gateway_lan_only on Confirm: the Pair at home card on step 2.
        r.gw.add()
        runCurrent()
        r.link.claim()
        r.gw.refresh()
        runCurrent()
        r.link.next = ApiException(403, "gateway_lan_only")
        r.gw.confirm()
        runCurrent()
        assertEquals(GatewayPage.CONFIRM, r.state.page)
        assertTrue(r.state.pairAtHome)
    }

    @Test
    fun pausedSignedOutAndUnreachable() = runTest {
        val r = rig(fixture("gateway_status_paired.json"))
        // 403 device_disabled: the usual paused state, controls off.
        r.link.next = ApiException(403, "device_disabled")
        r.gw.refresh()
        runCurrent()
        assertTrue(r.state.paused)
        assertFalse(r.state.canAct)
        assertEquals(GatewayRules.PAUSED_LINE, r.state.settingsLine(r.clock(), ZONE)!!.text)
        r.link.sent.clear()
        r.gw.setSwitch(calls = true, on = false)
        r.gw.askRemove()
        runCurrent()
        assertEquals(emptyList<String>(), r.link.sent)
        assertFalse(r.state.removeAsked)

        // No answer: the last one stays (greyed) under Can't reach Link.
        r.link.next = IOException("no route to host")
        r.gw.refresh()
        runCurrent()
        assertTrue(r.state.unreachable)
        assertEquals(GatewayStatus.PAIRED, r.state.status!!.state)
        assertEquals("Can't reach Link", r.state.settingsLine(r.clock(), ZONE)!!.text)
        r.gw.refresh()
        runCurrent()
        assertFalse(r.state.unreachable)
        assertFalse(r.state.paused)
        assertTrue(r.state.canAct)

        // 401: the app's usual signed-out flow.
        r.link.next = ApiException(401, "unauthorized")
        r.gw.refresh()
        runCurrent()
        assertEquals(1, r.signedOut)
    }

    @Test
    fun aFailedChangeOffersTryAgain() = runTest {
        val r = rig()
        r.link.next = IOException("no route to host")
        r.gw.add()
        runCurrent()
        assertEquals(GatewayNotice(r.state.notice!!.id, "Can't reach Link.", Act.ADD), r.state.notice)
        assertNull(r.state.busy)
        r.link.sent.clear()
        r.gw.retry()
        runCurrent()
        assertEquals(listOf("POST invitation"), r.link.sent)
        assertEquals(GatewayPage.INVITATION, r.state.page)
        assertNull(r.state.notice)
    }

    @Test
    fun switchFailures() = runTest {
        val r = rig(fixture("gateway_status_paired.json"))
        // Calls off, but Asterisk didn't reload: Link saved it off and keeps trying.
        r.link.next = ApiException(503, "gateway_unavailable")
        r.link.status = r.link.status.copy(switches = GatewaySwitches(calls = false, sms = true))
        r.gw.setSwitch(calls = true, on = false)
        runCurrent()
        assertEquals("Calls are off. Link is still reloading its call setup and keeps trying.", r.state.notice!!.text)
        assertNull(r.state.notice!!.retry)
        assertFalse(r.state.pending(calls = true))
        assertFalse(r.state.switchOn(calls = true))

        // Calls on refused by the reload: Try again.
        r.link.next = ApiException(503, "gateway_unavailable")
        r.gw.setSwitch(calls = true, on = true)
        runCurrent()
        assertEquals(Act.CALLS_ON, r.state.notice!!.retry)
        assertFalse(r.state.switchOn(calls = true))

        // Another phone removed it: the page reads the state again.
        r.link.status = EMPTY
        r.link.sent.clear()
        r.gw.setSwitch(calls = false, on = false)
        runCurrent()
        assertEquals("The Gateway was removed on another phone.", r.state.notice!!.text)
        assertEquals(listOf("PATCH", "GET"), r.link.sent)
        assertEquals(GatewayPage.EMPTY, r.state.page)
    }

    @Test
    fun leavingThePageDropsItsRemoveDialog() = runTest {
        val r = rig(fixture("gateway_status_paired.json"))
        r.gw.setVisible(true)
        runCurrent()
        r.gw.askRemove()
        assertTrue(r.state.removeAsked)
        r.gw.setVisible(false)
        assertFalse(r.state.removeAsked)
        assertEquals(listOf("GET"), r.link.sent)
    }

    @Test
    fun removeAsksFirstAndTidiesUp() = runTest {
        val r = rig(fixture("gateway_status_paired.json"))
        r.gw.askRemove()
        assertTrue(r.state.removeAsked)
        assertEquals(emptyList<String>(), r.link.sent)
        r.gw.dismissRemove()
        assertFalse(r.state.removeAsked)
        assertEquals(emptyList<String>(), r.link.sent)

        // 503: the pairing is gone, Link still tidies up; Try now sends it again.
        r.gw.askRemove()
        r.link.next = ApiException(503, "gateway_unavailable")
        r.link.status = EMPTY
        r.gw.remove()
        runCurrent()
        assertFalse(r.state.removeAsked)
        assertTrue(r.state.tidying)
        assertEquals(GatewayPage.EMPTY, r.state.page)
        r.gw.remove()
        runCurrent()
        assertFalse(r.state.tidying)
        assertEquals(GatewayRules.REMOVED_NOTICE, r.state.notice!!.text)
    }

    @Test
    fun signingOutDropsEverythingAndLateAnswers() = runTest {
        val r = rig()
        r.gw.add()
        runCurrent()
        r.link.hold = true
        r.gw.refresh()
        runCurrent()
        r.gw.clear()
        assertEquals(GatewayState(), r.state)
        r.link.release()
        runCurrent()
        assertEquals(GatewayState(), r.state)
        // Without a server (signed out) nothing is sent and nothing stays busy.
        r.backendGone = true
        r.gw.refresh()
        runCurrent()
        assertEquals(GatewayState(), r.state)
    }

    // ---- remote control (contract 4.10) ---------------------------------------------------------

    private val paired = fixture("gateway_status_paired.json")

    @Test
    fun aCommandShowsAtOnceAndHoldsTheGridUntilItEnds() = runTest {
        val r = rig(paired)
        assertTrue(r.state.canCommand)
        r.gw.askCommand(GatewayCommand.SEND_LOGS)
        assertEquals(GatewayCommand.SEND_LOGS, r.state.sendingCommand)
        assertFalse(r.state.canCommand)
        runCurrent()
        assertEquals(listOf("POST command send_logs"), r.link.sent)
        assertNull(r.state.sendingCommand)
        assertEquals(GatewayCommand.PENDING, r.state.lastCommand?.state)
        assertTrue(r.state.commandOpen)
        // A second tap while it is open isn't sent.
        r.gw.askCommand(GatewayCommand.TEST_TEXT)
        runCurrent()
        assertEquals(1, r.link.sent.size)
        // The page's read sees it finish.
        r.link.status = r.link.status.copy(commands = r.link.status.commands!!.copy(last = r.state.lastCommand!!.copy(state = GatewayCommand.DONE, outcome = GatewayCommand.OUTCOME_DONE)))
        r.gw.refresh()
        runCurrent()
        assertFalse(r.state.commandOpen)
        assertTrue(r.state.canCommand)
    }

    @Test
    fun restartAndReconnectAskFirst() = runTest {
        val r = rig(paired)
        r.gw.askCommand(GatewayCommand.RESTART)
        assertEquals(GatewayCommand.RESTART, r.state.commandAsked)
        runCurrent()
        assertTrue(r.link.sent.isEmpty())
        r.gw.dismissCommand()
        assertNull(r.state.commandAsked)
        r.gw.askCommand(GatewayCommand.RECONNECT)
        r.gw.command(GatewayCommand.RECONNECT)
        assertNull(r.state.commandAsked)
        runCurrent()
        assertEquals(listOf("POST command reconnect"), r.link.sent)
    }

    @Test
    fun onlyWhatThePixelCanRunIsSent() = runTest {
        val r = rig(paired)
        // test_call isn't in the fixture's supported list.
        r.gw.command(GatewayCommand.TEST_CALL)
        runCurrent()
        assertTrue(r.link.sent.isEmpty())
        val offline = paired.copy(commands = paired.commands!!.copy(supported = emptyList()))
        val o = rig(offline)
        assertFalse(o.state.canCommand)
    }

    @Test
    fun aRefusalSaysWhyAndReadsAgain() = runTest {
        val r = rig(paired)
        r.link.next = ApiException(409, "gateway_busy")
        r.gw.command(GatewayCommand.SEND_LOGS)
        runCurrent()
        assertEquals("The Pixel is busy with a call or another command: try again in a moment.", r.state.commandRefusal)
        assertEquals(listOf("POST command send_logs", "GET"), r.link.sent)
        // Leaving the page clears it.
        r.gw.setVisible(true)
        r.gw.setVisible(false)
        assertNull(r.state.commandRefusal)
        r.link.next = ApiException(401, "unauthorized")
        r.gw.command(GatewayCommand.SEND_LOGS)
        runCurrent()
        assertEquals(1, r.signedOut)
    }

    @Test
    fun aReadStartedBeforeTheCommandCantHideIt() = runTest {
        val r = rig(paired)
        r.link.hold = true
        r.gw.refresh()
        runCurrent()
        r.link.hold = false
        r.gw.command(GatewayCommand.SEND_LOGS)
        runCurrent()
        assertEquals(GatewayCommand.SEND_LOGS, r.state.lastCommand?.kind)
        // The old read answers now, with the test text as the last command: dropped.
        r.link.release()
        runCurrent()
        assertEquals(GatewayCommand.SEND_LOGS, r.state.lastCommand?.kind)
    }

    // ---- This Pixel ----------------------------------------------------------------------------

    private val managed = fixture("gateway_status_managed.json")

    private fun json(r: GatewayManagementRequest) = LinkJson.encodeToString(GatewayManagementRequest.serializer(), r)

    @Test
    fun aSettingSendsOnlyItselfWithTheRevisionOneAtATime() = runTest {
        val r = rig(managed)
        assertTrue(r.state.canManage)
        // Already in that place: nothing to send.
        r.gw.setManagement(Setting.SCREEN, true)
        runCurrent()
        assertTrue(r.link.sent.isEmpty())

        r.link.hold = true
        r.gw.setManagement(Setting.SILENT, false)
        runCurrent()
        assertEquals("""{"management":{"revision":"0123456789abcdef","silent":false}}""", json(r.link.managements.single()))
        // While it is on its way the switch shows its new place, spinning, and nothing else can change.
        assertFalse(r.state.managementOn(Setting.SILENT))
        assertTrue(r.state.managementPending(Setting.SILENT))
        assertFalse(r.state.managementPending(Setting.MEDIA))
        assertFalse(r.state.canManage)
        r.gw.setManagement(Setting.MEDIA, true)
        r.gw.reapply()
        r.gw.restore()
        // Reads wait for it too.
        r.gw.refresh()
        runCurrent()
        assertEquals(listOf("PATCH management"), r.link.sent)
        r.link.release()
        runCurrent()
        val m = r.state.management!!
        assertEquals(false to "r1", m.silent to m.revision)
        assertNull(r.state.managing)
        assertTrue(r.state.canManage)
        // The Pixel's report is still for the old revision: it hasn't applied the change yet.
        assertEquals(4L, r.state.pixelAge(r.clock()))
        assertEquals(30L, r.state.pixelAge(r.clock() + 26_000))
        assertEquals(Effect.PENDING, PixelManagementRules.effect(m, Setting.SILENT, fresh = true))
        // The next change names the new revision.
        r.link.hold = false
        r.gw.setManagement(Setting.MEDIA, true)
        runCurrent()
        assertEquals("""{"management":{"revision":"r1","media":true}}""", json(r.link.managements.last()))
        assertTrue(r.state.management!!.media)
        // No notice for a switch: its line says where the Pixel is.
        assertNull(r.state.notice)
    }

    @Test
    fun applyAgainAndRestoreSendTheirOwnChange() = runTest {
        val r = rig(managed)
        r.gw.reapply()
        runCurrent()
        assertEquals("""{"management":{"revision":"0123456789abcdef","reapply":true}}""", json(r.link.managements.last()))
        assertEquals(PixelManagementRules.REAPPLY_NOTICE, r.state.notice!!.text)
        // The choices stay; the revision moves on.
        assertEquals(Triple(true, true, false), r.state.management!!.let { Triple(it.silent, it.screen, it.media) })

        r.link.hold = true
        r.gw.restore()
        runCurrent()
        assertEquals(GatewayManagementChange.restore("r1"), r.link.managements.last().management)
        assertEquals("""{"management":{"revision":"r1","silent":false,"screen":false,"media":false}}""", json(r.link.managements.last()))
        // All three show off; the two that were on spin.
        assertEquals(listOf(false, false, false), Setting.entries.map(r.state::managementOn))
        assertEquals(listOf(true, true, false), Setting.entries.map(r.state::managementPending))
        r.link.release()
        runCurrent()
        assertEquals(Triple(false, false, false), r.state.management!!.let { Triple(it.silent, it.screen, it.media) })
        assertEquals(PixelManagementRules.RESTORE_NOTICE, r.state.notice!!.text)
        assertEquals(listOf(false, false, false), Setting.entries.map(r.state::managementPending))
    }

    @Test
    fun anotherPhonesChangeReloadsWithoutSendingAgain() = runTest {
        val r = rig(managed)
        // Another phone turned media on first: Link's revision moved on.
        r.link.status = managed.copy(management = managed.management!!.copy(revision = "fedcba9876543210", media = true))
        r.gw.setManagement(Setting.SCREEN, false)
        runCurrent()
        assertEquals(listOf("PATCH management", "GET"), r.link.sent)
        assertEquals(PixelManagementRules.CHANGED_ELSEWHERE, r.state.notice!!.text)
        assertNull(r.state.notice!!.retry)
        // The page now shows the other phone's choices; the owner's change wasn't sent again.
        assertEquals("fedcba9876543210", r.state.management!!.revision)
        assertTrue(r.state.management!!.screen)
        assertTrue(r.state.management!!.media)
        advanceTimeBy(60_000)
        assertEquals(1, r.link.managements.size)
        assertTrue(r.state.canManage)
    }

    @Test
    fun tryAgainUsesTheNewestRevision() = runTest {
        val r = rig(managed)
        r.link.status = managed.copy(management = managed.management!!.copy(revision = "fedcba9876543210"))
        r.link.next = ApiException(500, "internal")
        r.gw.setManagement(Setting.SILENT, false)
        runCurrent()
        assertEquals(listOf("PATCH management", "GET"), r.link.sent)
        assertEquals(GatewayNotice(r.state.notice!!.id, PixelManagementRules.CANT_SAVE, Act.SILENT_OFF), r.state.notice)
        // The switch goes back to Link's place.
        assertTrue(r.state.managementOn(Setting.SILENT))
        r.gw.retry()
        runCurrent()
        assertEquals("""{"management":{"revision":"fedcba9876543210","silent":false}}""", json(r.link.managements.last()))
        assertFalse(r.state.management!!.silent)

        // No answer at all: Can't reach Link, with Try again.
        r.link.next = java.io.IOException("no route")
        r.gw.restore()
        runCurrent()
        assertEquals(GatewayRules.CANT_REACH, r.state.notice!!.text)
        assertEquals(Act.RESTORE, r.state.notice!!.retry)
    }

    @Test
    fun anOlderLinkOrAnotherStateHidesThisPixel() = runTest {
        // No `management` in Link's answer: nothing shows and nothing is sent.
        val r = rig(paired)
        assertNull(r.state.management)
        assertFalse(r.state.canManage)
        r.gw.setManagement(Setting.SILENT, true)
        r.gw.reapply()
        r.gw.restore()
        runCurrent()
        assertTrue(r.link.sent.isEmpty())
        // Only a paired Pixel has them.
        val legacy = rig(managed.copy(state = GatewayStatus.LEGACY_TRIAL))
        assertNull(legacy.state.management)
        // Not while Link can't be reached, or this phone is paused.
        val away = rig(managed)
        away.link.next = java.io.IOException("no route")
        away.gw.refresh()
        runCurrent()
        assertTrue(away.state.unreachable)
        assertFalse(away.state.canManage)
        away.gw.setManagement(Setting.MEDIA, true)
        runCurrent()
        assertTrue(away.link.managements.isEmpty())
        // Signing out drops what is on its way.
        val gone = rig(managed)
        gone.link.hold = true
        gone.gw.setManagement(Setting.MEDIA, true)
        runCurrent()
        gone.gw.clear()
        gone.link.release()
        runCurrent()
        assertNull(gone.state.status)
        assertNull(gone.state.managing)
    }
}
