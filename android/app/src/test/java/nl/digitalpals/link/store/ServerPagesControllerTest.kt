package nl.digitalpals.link.store

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ActivityEvent
import nl.digitalpals.link.api.ActivityResponse
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.AssistantVoicesResponse
import nl.digitalpals.link.api.BackupsResponse
import nl.digitalpals.link.api.GatewayLogs
import nl.digitalpals.link.api.GatewayTiming
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.ReleasesResponse
import nl.digitalpals.link.api.RestartResponse
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.ServerPageRules
import nl.digitalpals.link.domain.StatusRules.Tone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The server page's controllers (contract 4.17, 4.18, 4.10) against fakes: when they read, what they keep, what they drop. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerPagesControllerTest {
    private companion object {
        fun <T> fixture(name: String, s: kotlinx.serialization.KSerializer<T>): T = LinkJson.decodeFromString(s, RepoFiles.fixture(name))

        val ACTIVITY = fixture("activity_response.json", ActivityResponse.serializer())
        val STATUS = fixture("status_response.json", StatusResponse.serializer())

        fun event(id: Int) = ActivityEvent(id = "$id", at = "2026-12-15T09:00:00Z", kind = ActivityEvent.BACKUP_OK, outcome = "ok")
    }

    // ---- activity ------------------------------------------------------------------------------

    private class FakeActivity : ActivityBackend {
        val asked = mutableListOf<String?>()
        var pages: (String?) -> ActivityResponse = { ACTIVITY }
        var next: Exception? = null
        /** Holds Show older's answers only. */
        var holdOlder: CompletableDeferred<Unit>? = null

        override suspend fun activity(limit: Int, before: String?): ActivityResponse {
            asked += before
            if (before != null) holdOlder?.await()
            next?.let {
                next = null
                throw it
            }
            return pages(before)
        }
    }

    @Test
    fun activityReadsWhileShownEvery30sAndNeverElse() = runTest {
        val link = FakeActivity()
        val ctl = ActivityController(backgroundScope, { link })
        advanceTimeBy(120_000)
        assertEquals(0, link.asked.size)
        ctl.setVisible(true)
        runCurrent()
        assertEquals(1, link.asked.size)
        assertEquals(ACTIVITY.events, ctl.state.value.events)
        assertTrue(ctl.state.value.more)
        advanceTimeBy(ActivityController.POLL_MS + 1)
        assertEquals(2, link.asked.size)
        ctl.setVisible(false)
        advanceTimeBy(120_000)
        assertEquals(2, link.asked.size)
    }

    @Test
    fun anOlderLinkIsAskedOnceUntilTheStreamReconnects() = runTest {
        val link = FakeActivity()
        link.pages = { throw ApiException(404, "not_found") }
        val ctl = ActivityController(backgroundScope, { link })
        ctl.setVisible(true)
        runCurrent()
        assertEquals(1, link.asked.size)
        assertTrue(ctl.state.value.notFound)
        // No more polling, pushes or reopening the Link tab ask a Link without the log.
        advanceTimeBy(ActivityController.POLL_MS * 4)
        ctl.refresh()
        ctl.setVisible(false)
        ctl.setVisible(true)
        runCurrent()
        assertEquals(1, link.asked.size)
        // The stream reconnects (Link may have been updated): asked again, and polled while shown.
        link.pages = { ACTIVITY }
        ctl.onStreamHello()
        runCurrent()
        assertEquals(2, link.asked.size)
        assertFalse(ctl.state.value.notFound)
        assertEquals(ACTIVITY.events, ctl.state.value.events)
        advanceTimeBy(ActivityController.POLL_MS + 1)
        assertEquals(3, link.asked.size)
        // A reconnect with Link answering already changes nothing.
        ctl.onStreamHello()
        runCurrent()
        assertEquals(3, link.asked.size)
    }

    @Test
    fun showOlderAsksBeforeTheLastAndAKeptTailSurvivesANewerRead() = runTest {
        val link = FakeActivity()
        val ctl = ActivityController(backgroundScope, { link })
        link.pages = { before -> if (before == null) ActivityResponse((10 downTo 6).map(::event), more = true) else ActivityResponse((5 downTo 3).map(::event), more = false) }
        ctl.refresh()
        runCurrent()
        ctl.loadMore()
        runCurrent()
        assertEquals("6", link.asked.last())
        assertEquals((10 downTo 3).map { "$it" }, ctl.state.value.events.map { it.id })
        assertFalse(ctl.state.value.more)
        // A new event: the newest page now ends at 7; the older ones stay below it.
        link.pages = { ActivityResponse((11 downTo 7).map(::event), more = true) }
        ctl.refresh()
        runCurrent()
        assertEquals((11 downTo 3).map { "$it" }, ctl.state.value.events.map { it.id })
        assertFalse(ctl.state.value.more)
    }

    @Test
    fun anOlderPageThatNoLongerFollowsIsDropped() = runTest {
        val link = FakeActivity()
        val ctl = ActivityController(backgroundScope, { link })
        link.pages = { ActivityResponse((10 downTo 6).map(::event), more = true) }
        ctl.refresh()
        runCurrent()
        val hold = CompletableDeferred<Unit>()
        link.holdOlder = hold
        link.pages = { before -> if (before == "6") ActivityResponse((5 downTo 3).map(::event), more = false) else ActivityResponse((30 downTo 26).map(::event), more = true) }
        ctl.loadMore()
        runCurrent()
        ctl.refresh()
        runCurrent()
        hold.complete(Unit)
        runCurrent()
        // The newer read replaced the list (no overlap), so the older page answered for 6 no longer belongs.
        assertEquals((30 downTo 26).map { "$it" }, ctl.state.value.events.map { it.id })
        assertTrue(ctl.state.value.more)
    }

    @Test
    fun activityFailures() = runTest {
        val link = FakeActivity()
        var signedOut = 0
        val ctl = ActivityController(backgroundScope, { link }) { signedOut++ }
        link.next = ApiException(404, "not_found")
        ctl.refresh()
        runCurrent()
        assertTrue(ctl.state.value.notFound)
        // A Link without the log is asked again only after the stream reconnects.
        ctl.refresh()
        runCurrent()
        assertEquals(1, link.asked.size)
        ctl.onStreamHello()
        link.next = ApiException(401, "unauthorized")
        ctl.refresh()
        runCurrent()
        assertEquals(1, signedOut)
        link.next = IOException("down")
        ctl.refresh()
        runCurrent()
        assertTrue(ctl.state.value.unreachable)
        ctl.refresh()
        runCurrent()
        assertFalse(ctl.state.value.notFound)
        ctl.clear()
        assertEquals(ActivityState(), ctl.state.value)
    }

    // ---- releases, backups, restarts -----------------------------------------------------------

    private class FakeServer : ServerPageBackend {
        var releases = fixture("releases_response.json", ReleasesResponse.serializer())
        var backups = fixture("backups_response.json", BackupsResponse.serializer())
        var refuse: Exception? = null
        val restarts = mutableListOf<String>()

        override suspend fun releases() = releases
        override suspend fun backups() = backups
        override suspend fun restart(target: String): RestartResponse {
            restarts += target
            refuse?.let { throw it }
            return RestartResponse(target, "2033-05-18T03:40:00Z")
        }
    }

    private class ServerRig(scope: TestScope) {
        val clock = { Instant.parse("2033-05-18T03:40:00Z").toEpochMilli() + scope.testScheduler.currentTime }
        val link = FakeServer()
        val status = MutableStateFlow(StatusState(status = STATUS))
        var signedOut = 0
        val ctl = ServerPageController(scope.backgroundScope, { link }, status, clock) { signedOut++ }
        val restart get() = ctl.state.value.restart
    }

    @Test
    fun openReadsReleasesAndBackups() = runTest {
        val r = ServerRig(this)
        r.ctl.open()
        runCurrent()
        assertEquals("0.3.0", r.ctl.state.value.releases?.android?.versionName)
        assertEquals(3, r.ctl.state.value.backups?.recent?.size)
        r.link.releases = ReleasesResponse()
        r.ctl.open()
        runCurrent()
        assertNull(r.ctl.state.value.releases?.android)
    }

    @Test
    fun anOlderServerHidesThePage() = runTest {
        val r = ServerRig(this)
        val old = object : ServerPageBackend {
            override suspend fun releases(): ReleasesResponse = throw ApiException(404, "not_found")
            override suspend fun backups(): BackupsResponse = throw ApiException(404, "not_found")
            override suspend fun restart(target: String): RestartResponse = throw ApiException(404, "not_found")
        }
        val ctl = ServerPageController(backgroundScope, { old }, r.status, r.clock)
        ctl.open()
        runCurrent()
        assertTrue(ctl.state.value.notFound)
        ctl.ask(RestartTarget.CALLSVC)
        assertNull(ctl.state.value.restart.asked)
    }

    @Test
    fun aRestartAsksThenWaitsForANewStart() = runTest {
        val r = ServerRig(this)
        r.ctl.restart()
        assertEquals(0, r.link.restarts.size)
        r.ctl.ask(RestartTarget.CALLSVC)
        assertEquals(RestartTarget.CALLSVC, r.restart.asked)
        r.ctl.restart()
        runCurrent()
        assertEquals(listOf(RestartTarget.CALLSVC), r.link.restarts)
        assertEquals(RestartTarget.CALLSVC, r.restart.restarting)
        assertFalse(r.restart.idle)
        // The buttons wait while it restarts.
        r.ctl.ask(RestartTarget.ASTERISK)
        assertNull(r.restart.asked)
        // Unreachable for a moment, then a new start.
        r.status.value = r.status.value.copy(unreachable = true)
        runCurrent()
        assertNotNull(r.restart.watch)
        advanceTimeBy(5_000)
        r.status.value = StatusState(status = STATUS.copy(server = STATUS.server.copy(startedAt = "2033-05-18T03:40:03Z")))
        runCurrent()
        assertNull(r.restart.watch)
        assertEquals("The call service restarted", r.restart.message)
        assertEquals(Tone.GOOD, r.restart.tone)
    }

    @Test
    fun asteriskIsBackWhenAriReconnects() = runTest {
        val r = ServerRig(this)
        r.ctl.ask(RestartTarget.ASTERISK)
        r.ctl.restart()
        runCurrent()
        r.status.value = StatusState(status = STATUS.copy(server = STATUS.server.copy(ariConnected = false)))
        runCurrent()
        assertEquals(RestartTarget.ASTERISK, r.restart.restarting)
        advanceTimeBy(5_000)
        r.status.value = StatusState(status = STATUS)
        runCurrent()
        assertEquals("Asterisk restarted", r.restart.message)
    }

    @Test
    fun aRestartThatNeverComesBackSaysSo() = runTest {
        val r = ServerRig(this)
        r.ctl.setShown(true)
        r.ctl.ask(RestartTarget.CALLSVC)
        r.ctl.restart()
        runCurrent()
        advanceTimeBy(ServerPageController.OVERDUE_MS + 1)
        assertNull(r.restart.watch)
        assertEquals(ServerPageRules.slow(RestartTarget.CALLSVC), r.restart.message)
        assertEquals(Tone.WARN, r.restart.tone)
    }

    @Test
    fun aRestartIsntJudgedWhileThePageIsAway() = runTest {
        val r = ServerRig(this)
        r.ctl.setShown(true)
        r.ctl.ask(RestartTarget.CALLSVC)
        r.ctl.restart()
        runCurrent()
        // The app goes to the background: Status isn't read, so 3 minutes say nothing.
        r.ctl.setShown(false)
        advanceTimeBy(ServerPageController.OVERDUE_MS + 60_000)
        runCurrent()
        assertNotNull(r.restart.watch)
        assertNull(r.restart.message)
        // A stray answer while away doesn't judge it either.
        r.status.value = StatusState(status = STATUS, answeredAtMs = 1)
        runCurrent()
        assertNotNull(r.restart.watch)
        // Back in front: the first read shows it came back.
        r.ctl.setShown(true)
        runCurrent()
        assertNotNull(r.restart.watch)
        r.status.value = StatusState(status = STATUS.copy(server = STATUS.server.copy(startedAt = "2033-05-18T03:40:03Z")))
        runCurrent()
        assertEquals("The call service restarted", r.restart.message)
        assertEquals(Tone.GOOD, r.restart.tone)
    }

    @Test
    fun backInFrontAReadDecidesItIsOverdue() = runTest {
        val r = ServerRig(this)
        r.ctl.setShown(true)
        r.ctl.ask(RestartTarget.CALLSVC)
        r.ctl.restart()
        runCurrent()
        r.ctl.setShown(false)
        advanceTimeBy(ServerPageController.OVERDUE_MS + 60_000)
        r.ctl.setShown(true)
        runCurrent()
        assertNotNull("not before a read in front", r.restart.watch)
        r.status.value = StatusState(status = STATUS, answeredAtMs = 2)
        runCurrent()
        assertNull(r.restart.watch)
        assertEquals(ServerPageRules.slow(RestartTarget.CALLSVC), r.restart.message)

        // No answer at all back in front: it says so once the first reads had their chance.
        val q = ServerRig(this)
        q.ctl.setShown(true)
        q.ctl.ask(RestartTarget.ASTERISK)
        q.ctl.restart()
        runCurrent()
        q.ctl.setShown(false)
        advanceTimeBy(ServerPageController.OVERDUE_MS + 60_000)
        q.status.value = q.status.value.copy(unreachable = true)
        q.ctl.setShown(true)
        runCurrent()
        advanceTimeBy(ServerPageController.SETTLE_MS - 1_000)
        assertNotNull(q.restart.watch)
        advanceTimeBy(2_000)
        assertEquals(ServerPageRules.slow(RestartTarget.ASTERISK), q.restart.message)
    }

    @Test
    fun aLinkWithoutRestartsKeepsReleasesAndBackups() = runTest {
        val r = ServerRig(this)
        r.ctl.open()
        runCurrent()
        r.link.refuse = ApiException(404, "not_found")
        r.ctl.ask(RestartTarget.CALLSVC)
        r.ctl.restart()
        runCurrent()
        assertFalse(r.ctl.state.value.notFound)
        assertNotNull(r.ctl.state.value.releases)
        assertNotNull(r.ctl.state.value.backups)
        assertTrue(r.restart.idle)
        assertEquals("This Link server can't restart from the app yet.", r.restart.message)
        assertEquals(Tone.WARN, r.restart.tone)
    }

    @Test
    fun refusedRestartsSayWhy() = runTest {
        val r = ServerRig(this)
        r.link.refuse = ApiException(409, "calls_active")
        r.ctl.ask(RestartTarget.ASTERISK)
        r.ctl.restart()
        runCurrent()
        assertTrue(r.restart.idle)
        assertEquals("Only while no call is running. Try again when the call has ended.", r.restart.message)
        r.link.refuse = ApiException(429, "restart_too_soon", retryAfterS = 38)
        r.ctl.ask(RestartTarget.ASTERISK)
        r.ctl.restart()
        runCurrent()
        assertEquals("One restart a minute: try again in 38 s.", r.restart.message)
        r.link.refuse = ApiException(401, "unauthorized")
        r.ctl.ask(RestartTarget.ASTERISK)
        r.ctl.restart()
        runCurrent()
        assertEquals(1, r.signedOut)
    }

    // ---- voices ---------------------------------------------------------------------------------

    private class FakeVoices : VoicesBackend {
        var downloads = 0
        var refuse: Exception? = null
        val wav = byteArrayOf(82, 73, 70, 70, 1, 2, 3)
        override suspend fun voices() = fixture("assistant_voices_response.json", AssistantVoicesResponse.serializer())
        override suspend fun preview(id: String): ByteArray {
            downloads++
            refuse?.let { throw it }
            return wav
        }
    }

    private class FakePlayer : VoicePlayer {
        var playing: File? = null
        var end: (() -> Unit)? = null
        var stops = 0
        override fun play(file: File, onEnd: () -> Unit) {
            playing = file
            end = onEnd
        }

        override fun stop() {
            stops++
            playing = null
        }
    }

    @Test
    fun aSampleDownloadsOncePerVoiceAndStopsWhenAsked() = runTest {
        val dir = Files.createTempDirectory("voices").toFile()
        val link = FakeVoices()
        val player = FakePlayer()
        val ctl = VoicesController(backgroundScope, { link }, File(dir, "voice-previews"), player, io = StandardTestDispatcher(testScheduler))
        ctl.open()
        runCurrent()
        assertEquals(listOf("cedar"), ctl.ids())
        ctl.toggle("cedar")
        assertEquals("cedar", ctl.state.value.loading)
        runCurrent()
        assertEquals("cedar", ctl.state.value.playing)
        assertArrayEquals(link.wav, player.playing!!.readBytes())
        // It ends by itself.
        player.end!!()
        assertNull(ctl.state.value.playing)
        // Again: from the cache.
        ctl.toggle("cedar")
        runCurrent()
        assertEquals(1, link.downloads)
        ctl.toggle("cedar")
        assertNull(ctl.state.value.playing)
        assertTrue(player.stops > 0)
        ctl.clear()
        runCurrent()
        assertFalse(File(dir, "voice-previews").exists())
        dir.deleteRecursively()
    }

    @Test
    fun aSampleThatCantPlaySaysWhy() = runTest {
        val dir = Files.createTempDirectory("voices").toFile()
        val link = FakeVoices()
        val player = FakePlayer()
        val ctl = VoicesController(backgroundScope, { link }, dir, player, io = StandardTestDispatcher(testScheduler))
        link.refuse = ApiException(503, "assistant_unavailable")
        ctl.toggle("cedar")
        runCurrent()
        assertEquals(VoicesController.UNAVAILABLE, ctl.state.value.message)
        assertNull(ctl.state.value.playing)
        assertNull(player.playing)
        // Leaving the page while it downloads: it never starts.
        link.refuse = null
        ctl.toggle("cedar")
        ctl.stop()
        runCurrent()
        assertNull(player.playing)
        assertNull(ctl.state.value.playing)
        dir.deleteRecursively()
    }

    // ---- Gateway logs and timing ---------------------------------------------------------------

    private class FakeDiagnostics : GatewayDiagnosticsBackend {
        var answer: () -> GatewayLogs = { fixture("gateway_logs_response.json", GatewayLogs.serializer()) }
        override suspend fun logs(): GatewayLogs = answer()
        override suspend fun timing() = fixture("gateway_timing_response.json", GatewayTiming.serializer())
    }

    @Test
    fun logsAndTimingReadOnOpen() = runTest {
        val link = FakeDiagnostics()
        val ctl = GatewayDiagnosticsController(backgroundScope, { link })
        ctl.openLogs()
        ctl.openTiming()
        runCurrent()
        assertEquals(4, ctl.state.value.logs?.lines?.size)
        assertEquals(1250L, ctl.state.value.timing?.medianAudioMs)
        link.answer = { throw ApiException(404, "gateway_logs_none") }
        ctl.openLogs()
        runCurrent()
        assertTrue(ctl.state.value.noLogs)
        assertNull(ctl.state.value.logs)
    }
}
