package nl.digitalpals.link.sip

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.CallQualityReport
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.RouteType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The quality report of a connected leg: one per leg, at its end however it came, with the
 * outputs and networks it went through counted and nothing that names them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LegQualityTest {
    private val config = SipConfig("10.42.0.66", 5060, "dev-26e5de36f1e04e7794d86ed363f3a322", "pw", "link", listOf("tcp", "udp"))

    private val earpiece = AudioRoute("earpiece-1", RouteType.EARPIECE, "Earpiece")
    private val speaker = AudioRoute("speaker-1", RouteType.SPEAKER, "Speaker")
    private val buds = AudioRoute("bt-anna", RouteType.BLUETOOTH, "Anna's Galaxy Buds")

    private val quality = CallQuality(
        codec = "opus",
        clockRateHz = 48_000,
        durationS = 35,
        rxLossRate = 0.4f,
        rxLateRate = 1.25f,
        latePackets = 12,
        lostPackets = 3,
        txLossRate = 0.2f,
        rxJitterS = 0.0236f,
        txJitterS = 0.0089f,
        jitterBufferMs = 100.4f,
        roundTripDelayS = 0.0416f,
        rtpFecRepaired = 0,
        peakRxLossRate = 6.6f,
        peakTxLossRate = 2.4f,
        peakRxJitterS = 0.0512f,
        peakTxJitterS = 0.0186f,
    )

    private class FakeCall : SipCall {
        override fun terminate() = Unit
        override fun setMuted(muted: Boolean) = Unit
        override fun setSpeakerMuted(muted: Boolean) = Unit
        override fun sendDtmf(digit: Char) = Unit
    }

    /** Linphone's outputs: [routes] offered, [current] playing; the person's choice moves [current]. */
    private class FakeCore(private val callbacks: SipCoreCallbacks) : SipCore {
        override var isStarted = false
        var placed: FakeCall? = null
        var account: SipAccount? = null
        var routes = listOf<AudioRoute>()
        var current: AudioRoute? = null
        override fun start(): Boolean { isStarted = true; return true }
        override fun stop() { isStarted = false }
        override fun applyRuntimeSettings() = Unit
        override fun clearAccountsAndAuth() { account = null }
        override fun configureAccount(config: SipConfig, transport: String): SipAccount = object : SipAccount {}.also { account = it }
        override fun hasValidAccount(account: SipAccount, config: SipConfig, transport: String) = account === this.account
        override fun invite(account: SipAccount, config: SipConfig, extension: String, transport: String, callId: String): InviteResult =
            InviteResult.Placed(FakeCall().also { placed = it })
        override fun setRegisterEnabled(account: SipAccount, enabled: Boolean) = true
        override fun audioRoutes(currentCall: SipCall?): Pair<List<AudioRoute>, AudioRoute?> = routes to current
        override fun selectRoute(call: SipCall, routeId: String) { current = routes.first { it.id == routeId } }
        override fun preferBluetooth(call: SipCall) = Unit
        fun emit(event: SipCallEvent) = callbacks.onCallStateChanged(placed!!, event)

        /** Android or Linphone moved the sound by itself (a headset came or went). */
        fun devices(routes: List<AudioRoute>, current: AudioRoute?) {
            this.routes = routes
            this.current = current
            callbacks.onAudioDevicesChanged()
        }
    }

    /** The phone's default network, as Android's callback reports it. */
    private class FakeNetwork : NetworkPort {
        var listener: ((Long?) -> Unit)? = null
        var watches = 0
        var stops = 0
        override fun watch(onChange: (Long?) -> Unit) {
            watches++
            listener = onChange
        }
        override fun stop() {
            stops++
        }
        val watching: Boolean get() = watches > stops
        fun now(key: Long?) = listener!!.invoke(key)
    }

    private class Rig(scope: TestScope) {
        val network = FakeNetwork()
        val lines = mutableListOf<String>()
        val reports = mutableListOf<LegReport>()
        lateinit var core: FakeCore
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore = FakeCore(callbacks).also { core = it }
            },
            scheduler = object : SipScheduler {
                override fun runOnMain(block: () -> Unit) = block()
                override fun postDelayed(runnable: Runnable, delayMs: Long) = Unit
                override fun cancel(runnable: Runnable) = Unit
            },
            dispatcher = Dispatchers.Unconfined,
            clock = { 1_000_000L },
            log = object : SipLogger {
                override fun i(tag: String, msg: String) { lines += msg }
                override fun w(tag: String, msg: String) { lines += msg }
            },
            network = network,
        )

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { engine.reports.collect { reports += it } }
        }

        val report: CallQualityReport get() = reports.single().report
    }

    private fun TestScope.connected(network: Long? = 1L): Rig {
        val r = Rig(this)
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.routes = listOf(earpiece, speaker)
        r.core.current = earpiece
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = false))
        network?.let { r.network.now(it) }
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        return r
    }

    @Test
    fun aConnectedLegReportsOnceAtItsEnd() = runTest {
        val r = connected()
        assertTrue(r.reports.isEmpty())
        r.core.emit(SipCallEvent.Quality(quality))
        r.core.emit(SipCallEvent.End())
        r.core.emit(SipCallEvent.Released)
        // Released after End, and a late hangup: still the one report.
        r.engine.hangup()
        assertEquals("call-1", r.reports.single().callId)
        assertEquals(
            CallQualityReport(
                codec = "opus",
                end = "normal",
                // The peaks of loss and jitter, rounded; the last jitter buffer and round trip.
                rxLossPct = 7,
                txLossPct = 2,
                rxJitterMs = 51,
                txJitterMs = 19,
                jitterBufferMs = 100,
                rttMs = 42,
                lostPackets = 3,
                latePackets = 12,
                routeChanges = 0,
                networkChanges = 0,
            ),
            r.report,
        )
        assertFalse(r.network.watching)
    }

    @Test
    fun aLegThatNeverConnectedReportsNothing() = runTest {
        val r = Rig(this)
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.OutgoingRinging)
        r.core.emit(SipCallEvent.Error("IOError", transportProblem = true))
        r.core.emit(SipCallEvent.Error("IOError", transportProblem = true))
        r.engine.join(config, "attach2222", "call-2", 1_015_000L)
        r.core.emit(SipCallEvent.Error("Declined", transportProblem = false))
        r.engine.join(config, "attach3333", "call-3", 1_015_000L)
        r.engine.hangup()
        assertTrue(r.reports.isEmpty())
        // Nothing was watched for a leg that didn't connect.
        assertEquals(0, r.network.watches)
    }

    @Test
    fun wifiToMobileDataAndBackIsTwoNetworkChanges() = runTest {
        val r = connected(network = 101L)
        r.network.now(101L) // the same Wi-Fi again: no change
        r.network.now(null) // Wi-Fi lost…
        r.network.now(202L) // …mobile data takes over
        r.network.now(303L) // back on Wi-Fi (a new network to Android)
        r.core.emit(SipCallEvent.Quality(quality))
        r.core.emit(SipCallEvent.End())
        assertEquals(2, r.report.networkChanges)
        assertEquals("normal", r.report.end)
    }

    @Test
    fun aHandoverWhileTheLegEndsIsANetworkEnd() = runTest {
        val r = connected(network = 101L)
        r.network.now(null)
        r.core.emit(SipCallEvent.Quality(quality))
        r.core.emit(SipCallEvent.End())
        assertEquals("network", r.report.end)
        assertEquals(0, r.report.networkChanges)
    }

    @Test
    fun bluetoothComingAndGoingAndThePersonsChoiceAreOutputChanges() = runTest {
        val r = Rig(this)
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        // Before the leg connects, outputs come and go uncounted.
        r.core.devices(listOf(earpiece, speaker), speaker)
        r.core.devices(listOf(earpiece, speaker), earpiece)
        r.core.emit(SipCallEvent.Connected("g722", streamsRunning = true))
        r.network.now(1L)
        // The buds connect and take the call…
        r.core.devices(listOf(earpiece, speaker, buds), buds)
        // …a list update that leaves the sound where it is…
        r.core.devices(listOf(earpiece, speaker, buds), buds)
        // …the buds go, the earpiece takes it back…
        r.core.devices(listOf(earpiece, speaker), earpiece)
        // …and the person turns the speaker on.
        r.engine.selectRoute(speaker.id)
        r.core.emit(SipCallEvent.Quality(quality.copy(codec = "G722")))
        r.core.emit(SipCallEvent.End())
        assertEquals(3, r.report.routeChanges)
        assertEquals("g722", r.report.codec)
        // Counts only: no output's name or id, and no network key, in the report or the log.
        val sent = LinkJson.encodeToString(CallQualityReport.serializer(), r.report)
        val logged = r.lines.single { it.startsWith("leg report ") }
        for (secret in listOf("Anna", "Buds", buds.id, earpiece.id, "attach1111", config.username, config.host)) {
            assertFalse("report has $secret: $sent", sent.contains(secret))
            assertFalse("log has $secret: $logged", logged.contains(secret))
        }
        assertEquals("leg report end=normal outputs=3 networks=0", logged)
    }

    @Test
    fun anErrorAfterConnectStillReportsAndSaysWhy() = runTest {
        // The connection to Link broke: network.
        connected().apply {
            core.emit(SipCallEvent.Quality(quality))
            core.emit(SipCallEvent.Error("IOError", transportProblem = true))
            assertEquals("network", report.end)
            assertEquals("opus", report.codec)
            assertFalse(network.watching)
        }
        // Any other error after connect: unknown.
        connected().apply {
            core.emit(SipCallEvent.Quality(quality))
            core.emit(SipCallEvent.Error("Forbidden", transportProblem = false))
            assertEquals("unknown", report.end)
        }
    }

    @Test
    fun audioThatStopsOrNeverRanIsAnAudioEnd() = runTest {
        // Linphone ended the call because no audio came for its timeout, while the network stayed.
        connected().apply {
            core.emit(SipCallEvent.Quality(quality))
            core.emit(SipCallEvent.End("IOError"))
            assertEquals("audio", report.end)
        }
        // Connected, but the audio never ran: no numbers at all.
        connected().apply {
            core.emit(SipCallEvent.End("None"))
            assertEquals(
                CallQualityReport("unknown", "audio", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                report,
            )
        }
        // With the network gone too, the network is why.
        connected().apply {
            network.now(null)
            core.emit(SipCallEvent.End("IOError"))
            assertEquals("network", report.end)
        }
    }

    @Test
    fun aJoinThatReplacesAConnectedLegReportsIt() = runTest {
        val r = connected()
        r.core.devices(listOf(earpiece, speaker), speaker)
        r.engine.join(config, "attach2222", "call-2", 1_015_000L)
        assertEquals("call-1", r.reports.single().callId)
        assertEquals("unknown", r.report.end)
        assertEquals(1, r.report.routeChanges)
        assertFalse(r.network.watching)
    }

    @Test
    fun aLateNetworkReportNeverCountsForTheNextLeg() = runTest {
        val r = connected(network = 1L)
        val first = r.network.listener!!
        r.core.emit(SipCallEvent.End())
        r.core.emit(SipCallEvent.Released)
        r.engine.join(config, "attach2222", "call-2", 1_015_000L)
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        r.network.now(5L)
        // The first leg's callback, queued before it stopped, says another network.
        first(6L)
        r.core.emit(SipCallEvent.End())
        assertEquals(listOf("call-1", "call-2"), r.reports.map { it.callId })
        assertEquals(0, r.reports[1].report.networkChanges)
        assertEquals(2, r.network.watches)
    }

    @Test
    fun numbersAreWholeAndWithinTheirLimits() {
        val wild = quality.copy(
            codec = "PCMU",
            peakRxLossRate = Float.NaN,
            peakTxLossRate = 250f,
            peakRxJitterS = -1f,
            peakTxJitterS = 120f,
            jitterBufferMs = Float.POSITIVE_INFINITY,
            roundTripDelayS = 0.0004f,
            lostPackets = 12_000_000L,
            latePackets = -3L,
        )
        assertEquals(
            CallQualityReport("unknown", "normal", 0, 100, 0, 60_000, 0, 0, 9_999_999, 0, 9_999, 0),
            QualityReports.report(wild, routeChanges = 20_000, networkChanges = -1, end = "normal"),
        )
        assertEquals("pcma", QualityReports.codec("PCMA"))
        assertEquals("unknown", QualityReports.codec(null))
        for (e in listOf(true, false)) for (reason in listOf(null, "IOError", "NoResponse", "None")) for (audio in listOf(true, false)) {
            for (net in listOf(true, false, null)) assertTrue(QualityReports.end(e, reason, audio, net) in CallQualityReport.ENDS)
        }
    }

    @Test
    fun theStatsKeepNoNetworkOrOutputBeyondTheLeg() {
        val s = LegStats("call-1")
        assertNull(s.networkUp)
        s.network(7L)
        s.route("a")
        s.route(null) // not known for a moment: no change
        s.route("a")
        s.network(7L)
        assertEquals(0, s.routeChanges)
        assertEquals(0, s.networkChanges)
        assertEquals(true, s.networkUp)
        s.network(null)
        assertEquals(false, s.networkUp)
        s.network(8L)
        assertEquals(1, s.networkChanges)
    }
}
