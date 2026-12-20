package nl.digitalpals.link.sip

import android.media.AudioManager
import kotlinx.coroutines.Dispatchers
import nl.digitalpals.link.domain.AudioRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.CallStats
import java.lang.reflect.Proxy

/**
 * Link's audio settings for Linphone (codecs, Opus FEC, DSCP, jitter buffer,
 * echo canceller), the call's audio mode and Wi-Fi lock on every way a call
 * ends, and the number-free call-quality line.
 */
class CallMediaTest {
    private val config = SipConfig(
        host = "10.42.0.66",
        port = 5060,
        username = "dev-26e5de36f1e04e7794d86ed363f3a322",
        password = "pw",
        realm = "link",
        transports = listOf("tcp", "udp"),
    )

    // ---- settings -----------------------------------------------------------------------

    @Test
    fun ordersOpusThenG722ThenPcmaAndDropsTheRest() {
        val all = listOf("PCMU", "PCMA", "G722", "opus", "speex", "telephone-event")
        assertEquals(listOf("opus", "G722", "PCMA"), LinkMedia.orderCodecs(all) { it })
        assertEquals(listOf("G722", "PCMA"), LinkMedia.orderCodecs(listOf("PCMA", "G722")) { it })
    }

    @Test
    fun asksForOpusInbandFecAndKeepsOtherFmtpParameters() {
        assertEquals("useinbandfec=1", LinkMedia.withInbandFec(null))
        assertEquals("useinbandfec=1", LinkMedia.withInbandFec("useinbandfec=1"))
        assertEquals("useinbandfec=1; stereo=0", LinkMedia.withInbandFec("useinbandfec=0; stereo=0"))
        assertEquals("maxplaybackrate=16000; useinbandfec=1", LinkMedia.withInbandFec("maxplaybackrate=16000"))
    }

    @Test
    fun appliesDscpJitterBufferAndNoSoftwareEchoCanceller() {
        val set = mutableMapOf<String, Any>()
        LinkMedia.apply(object : MediaSettingsTarget {
            override fun setAudioDscp(dscp: Int) { set["audioDscp"] = dscp }
            override fun setSipDscp(dscp: Int) { set["sipDscp"] = dscp }
            override fun setAudioJittcompMs(ms: Int) { set["jittcomp"] = ms }
            override fun setAdaptiveJittcomp(enabled: Boolean) { set["adaptive"] = enabled }
            override fun setEchoCancellation(enabled: Boolean) { set["ec"] = enabled }
        })
        assertEquals(46, set["audioDscp"])
        assertEquals(24, set["sipDscp"])
        assertEquals(100, set["jittcomp"])
        assertEquals(true, set["adaptive"])
        assertEquals(false, set["ec"])
    }

    // ---- audio mode ---------------------------------------------------------------------

    private class RecordingMode(start: Int) : AudioModePort {
        val sets = mutableListOf<Int>()
        override var mode: Int = start
            set(value) {
                sets += value
                field = value
            }
    }

    @Test
    fun setsCommunicationModeAndRestoresTheOldOne() {
        val port = RecordingMode(AudioManager.MODE_NORMAL)
        val mode = CallAudioMode(port)
        assertTrue(mode.ensureCommunication())
        assertFalse(mode.ensureCommunication())
        assertTrue(mode.restore())
        assertFalse(mode.restore())
        assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_NORMAL), port.sets)
    }

    @Test
    fun leavesTheModeAloneWhenItWasAlreadyInCommunication() {
        val port = RecordingMode(AudioManager.MODE_IN_COMMUNICATION)
        val mode = CallAudioMode(port)
        assertFalse(mode.ensureCommunication())
        assertFalse(mode.restore())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, port.mode)
        assertTrue(port.sets.isEmpty())
    }

    @Test
    fun doesNotRestoreWhenSomeoneElseChangedTheModeSince() {
        val port = RecordingMode(AudioManager.MODE_NORMAL)
        val mode = CallAudioMode(port)
        mode.ensureCommunication()
        port.mode = AudioManager.MODE_IN_CALL // e.g. a SIM call took over
        assertFalse(mode.restore())
        assertEquals(AudioManager.MODE_IN_CALL, port.mode)
    }

    @Test
    fun aRingtoneModeComesBackAsNormal() {
        val port = RecordingMode(AudioManager.MODE_RINGTONE)
        val mode = CallAudioMode(port)
        mode.ensureCommunication()
        assertTrue(mode.restore())
        assertEquals(AudioManager.MODE_NORMAL, port.mode)
    }

    // ---- the engine: lock and mode on every end path ------------------------------------

    private class FakeWifiLock : WifiLockPort {
        override var isHeld = false
        var acquires = 0
        var releases = 0
        override fun acquire() {
            acquires++
            isHeld = true
        }
        override fun release() {
            releases++
            isHeld = false
        }
    }

    private class FakeCall : SipCall {
        var terminated = false
        override fun terminate() { terminated = true }
        override fun setMuted(muted: Boolean) = Unit
        override fun setSpeakerMuted(muted: Boolean) = Unit
        override fun sendDtmf(digit: Char) = Unit
    }

    private class FakeCore(private val callbacks: SipCoreCallbacks) : SipCore {
        override var isStarted = false
        var placed: FakeCall? = null
        var account: SipAccount? = null
        override fun start(): Boolean { isStarted = true; return true }
        override fun stop() { isStarted = false }
        override fun applyRuntimeSettings() = Unit
        override fun clearAccountsAndAuth() { account = null }
        override fun configureAccount(config: SipConfig, transport: String): SipAccount =
            object : SipAccount {}.also { account = it }
        override fun hasValidAccount(account: SipAccount, config: SipConfig, transport: String) = account === this.account
        override fun invite(account: SipAccount, config: SipConfig, extension: String, transport: String, callId: String): InviteResult =
            InviteResult.Placed(FakeCall().also { placed = it })
        override fun setRegisterEnabled(account: SipAccount, enabled: Boolean) = true
        override fun audioRoutes(currentCall: SipCall?): Pair<List<AudioRoute>, AudioRoute?> = emptyList<AudioRoute>() to null
        override fun selectRoute(call: SipCall, routeId: String) = Unit
        override fun preferBluetooth(call: SipCall) = Unit
        fun emit(event: SipCallEvent) = callbacks.onCallStateChanged(placed!!, event)
    }

    private class Rig(startMode: Int = AudioManager.MODE_NORMAL) {
        val wifi = FakeWifiLock()
        val audio = RecordingMode(startMode)
        val lines = mutableListOf<String>()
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
            audioMode = audio,
            wifiLock = wifi,
        )

        fun assertReleased() {
            assertFalse("wifi lock still held", wifi.isHeld)
            assertEquals(wifi.acquires, wifi.releases)
        }
    }

    @Test
    fun holdsLockAndModeFromJoinAndReleasesThemWhenTheCallEnds() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        assertTrue(r.wifi.isHeld)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, r.audio.mode)

        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        assertEquals(1, r.wifi.acquires) // not taken twice

        // A re-INVITE during a SIM call (mode changed by telephony) does not take the mode back.
        r.audio.mode = AudioManager.MODE_IN_CALL
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        assertEquals(AudioManager.MODE_IN_CALL, r.audio.mode)
        r.audio.mode = AudioManager.MODE_IN_COMMUNICATION
        r.core.emit(SipCallEvent.End())
        r.assertReleased()
        assertEquals(AudioManager.MODE_NORMAL, r.audio.mode)
        assertEquals(
            listOf(AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_NORMAL),
            r.audio.sets,
        )
        r.core.emit(SipCallEvent.Released)
        r.assertReleased()
        assertEquals(1, r.wifi.releases)
    }

    @Test
    fun retakesTheWifiLockOnConnectWhenTheFirstTryFailed() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.wifi.isHeld = false
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        assertEquals(2, r.wifi.acquires)
        assertTrue(r.wifi.isHeld)
    }

    @Test
    fun releasesWhenTheCallIsReleasedWithoutEnd() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.Released)
        r.assertReleased()
        assertEquals(AudioManager.MODE_NORMAL, r.audio.mode)
    }

    @Test
    fun releasesWhenTheJoinFails() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.Error("Declined", transportProblem = false))
        assertEquals(SipLegState.FAILED, r.engine.leg.value?.state)
        r.assertReleased()
        assertEquals(AudioManager.MODE_NORMAL, r.audio.mode)
    }

    @Test
    fun releasesWhenTheConfigIsRefusedBeforeAnyInvite() {
        val r = Rig()
        r.engine.join(config.copy(host = ""), "attach1111", "call-1", 1_015_000L)
        assertEquals(SipLegState.FAILED, r.engine.leg.value?.state)
        r.assertReleased()
        assertEquals(AudioManager.MODE_NORMAL, r.audio.mode)
    }

    @Test
    fun keepsTheLockWhileRetryingOverTheNextTransport() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.Error("IOError", transportProblem = true))
        assertEquals(SipLegState.DIALING, r.engine.leg.value?.state)
        assertTrue(r.wifi.isHeld)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, r.audio.mode)
        r.core.emit(SipCallEvent.End())
        r.assertReleased()
    }

    @Test
    fun releasesOnHangupWithNoLiveCallAndOnReset() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.Error("IOError", transportProblem = true))
        r.core.emit(SipCallEvent.Error("IOError", transportProblem = true)) // udp too: fails
        r.assertReleased()

        // Hang-up before any call object exists.
        val r2 = Rig()
        r2.engine.join(config.copy(password = ""), "attach2222", "call-2", 1_015_000L)
        r2.wifi.isHeld = true // as if something re-took it
        r2.engine.hangup()
        assertFalse(r2.wifi.isHeld)

        // reset() after the call is over is the last net.
        val r3 = Rig()
        r3.engine.join(config, "attach3333", "call-3", 1_015_000L)
        r3.core.emit(SipCallEvent.Released)
        r3.wifi.isHeld = true
        r3.engine.reset()
        assertFalse(r3.wifi.isHeld)
    }

    @Test
    fun aStaleCallReplacedByANewJoinKeepsTheLockForTheNewCall() {
        val r = Rig()
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        val first = r.core.placed!!
        r.engine.join(config, "attach2222", "call-2", 1_015_000L)
        assertTrue(first.terminated)
        r.core.callbacksFor(first, SipCallEvent.Released) // the stale call's end is ignored
        assertTrue(r.wifi.isHeld)
        r.core.emit(SipCallEvent.Released)
        r.assertReleased()
    }

    private fun FakeCore.callbacksFor(call: FakeCall, event: SipCallEvent) {
        val current = placed
        placed = call
        emit(event)
        placed = current
    }

    @Test
    fun leavesAnExistingCommunicationModeAsItWas() {
        val r = Rig(startMode = AudioManager.MODE_IN_COMMUNICATION)
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        r.core.emit(SipCallEvent.Released)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, r.audio.mode)
        r.assertReleased()
    }

    // ---- call quality -------------------------------------------------------------------

    private val quality = CallQuality(
        codec = "opus",
        clockRateHz = 48_000,
        durationS = 35,
        rxLossRate = 0.5f,
        rxLateRate = 1.25f,
        latePackets = 12,
        lostPackets = 3,
        txLossRate = 0.25f,
        rxJitterS = 0.0236f,
        txJitterS = 0.0089f,
        jitterBufferMs = 100f,
        roundTripDelayS = 0.012f,
        rtpFecRepaired = 0,
    )

    @Test
    fun qualityLineHasTheNumbers() {
        assertEquals(
            "quality call=call-1 codec=opus/48000 duration=35s loss=0.5% late=1.3% late_packets=12 lost_packets=3 " +
                "loss_tx=0.3% rtp_fec_repaired=0 jitter_rx=23.6ms jitter_tx=8.9ms jbuf=100.0ms rtt=12.0ms " +
                "peak_loss=0.5% peak_late=1.3% peak_loss_tx=0.3% peak_jitter_rx=23.6ms peak_jitter_tx=8.9ms",
            quality.logLine("call-1"),
        )
        val empty = quality.copy(codec = null, clockRateHz = null, durationS = null, roundTripDelayS = Float.NaN)
        assertTrue(empty.logLine("c").contains("codec=none loss="))
        assertTrue(empty.logLine("c").contains("rtt=na"))
    }

    /**
     * Linphone names its RTCP numbers after the report they come from: the jitter in
     * the reports this phone sends (`senderInterarrivalJitter`) is what it measured on
     * what it receives, so it is jitter_rx, as on the iPhone; the server's reports
     * (`receiver…`) are about what this phone sends.
     */
    @Test
    fun linphoneStatsAreReadInThisPhonesDirections() {
        val stats = fakeStats(
            "getSenderInterarrivalJitter" to 0.031f,
            "getReceiverInterarrivalJitter" to 0.004f,
            "getLocalLossRate" to 2.5f,
            "getLocalLateRate" to 1.5f,
            "getReceiverLossRate" to 0.75f,
            "getSenderLossRate" to 9f,
            "getLatePacketsCumulativeNumber" to 7L,
            "getRtpCumPacketLoss" to 11,
            "getJitterBufferSizeMs" to 80f,
            "getRoundTripDelay" to 0.021f,
            "getFecRepairedPacketsNumber" to 0L,
        )
        val q = callQualityOf(stats, "opus", 48_000, 60)
        assertEquals(0.031f, q.rxJitterS, 0f)
        assertEquals(0.004f, q.txJitterS, 0f)
        assertEquals(2.5f, q.rxLossRate, 0f)
        assertEquals(0.75f, q.txLossRate, 0f)
        assertEquals(11L, q.lostPackets)
        val line = q.logLine("c")
        assertTrue(line, line.contains(" loss=2.5% late=1.5% late_packets=7 lost_packets=11 loss_tx=0.8% rtp_fec_repaired=0 "))
        assertTrue(line, line.contains(" jitter_rx=31.0ms jitter_tx=4.0ms jbuf=80.0ms rtt=21.0ms "))
        assertTrue(line, line.endsWith(" peak_jitter_rx=31.0ms peak_jitter_tx=4.0ms"))
    }

    @Test
    fun peaksSurviveQuietAndMissingSamplesInEachDirection() {
        val burst = quality.copy(rxLossRate = 4f, rxLateRate = 6f, rxJitterS = 0.12f)
            .withPeaksFrom(quality)
        val missing = quality.copy(rxLateRate = Float.NaN, txJitterS = 0.08f, txLossRate = 3f).withPeaksFrom(burst)
        val end = quality.withPeaksFrom(missing)
        assertEquals(quality.rxLossRate, end.rxLossRate, 0f)
        assertEquals(quality.rxJitterS, end.rxJitterS, 0f)
        assertTrue(
            end.logLine("c"),
            end.logLine("c").endsWith("peak_loss=4.0% peak_late=6.0% peak_loss_tx=3.0% peak_jitter_rx=120.0ms peak_jitter_tx=80.0ms"),
        )
        // A burst in what the phone receives never shows as one in what it sends, and back.
        assertEquals(quality.txJitterS, burst.peakTxJitterS, 0f)
        assertEquals(quality.txLossRate, burst.peakTxLossRate, 0f)
        val sendOnly = quality.copy(txJitterS = 0.08f, txLossRate = 3f).withPeaksFrom(quality)
        assertEquals(quality.rxJitterS, sendOnly.peakRxJitterS, 0f)
        assertEquals(quality.rxLossRate, sendOnly.peakRxLossRate, 0f)
        assertEquals(quality, quality.withPeaksFrom(null))
    }

    /** A Linphone [CallStats] answering [values] by getter name (0 for the rest); no native code involved. */
    private fun fakeStats(vararg values: Pair<String, Any>): CallStats {
        val map = values.toMap()
        return Proxy.newProxyInstance(CallStats::class.java.classLoader, arrayOf(CallStats::class.java)) { _, method, _ ->
            map[method.name] ?: when (method.returnType) {
                java.lang.Float.TYPE -> 0f
                java.lang.Long.TYPE -> 0L
                Integer.TYPE -> 0
                java.lang.Boolean.TYPE -> false
                else -> null
            }
        } as CallStats
    }

    @Test
    fun engineLogsQualityAtTheEndWithoutNumberAddressOrToken() {
        val r = Rig()
        val token = "attach9f3c2a7d51e8"
        r.engine.join(config, token, "call-1", 1_015_000L)
        r.core.emit(SipCallEvent.Connected("opus", streamsRunning = true))
        r.core.emit(SipCallEvent.Quality(quality))
        r.core.emit(SipCallEvent.End())
        val line = r.lines.single { it.startsWith("quality ") }
        assertTrue(line, line.contains("codec=opus/48000"))
        for (secret in listOf(token, config.username, config.host, config.password, "sip:", "+31", "@")) {
            assertFalse("quality line leaks $secret: $line", line.contains(secret))
        }
        assertFalse(Regex("\\d{9,}").containsMatchIn(line))
    }

    @Test
    fun preparingTakesNeitherTheModeNorTheLock() {
        val r = Rig()
        r.engine.prepare(config)
        assertTrue(r.core.isStarted)
        assertFalse(r.wifi.isHeld)
        assertEquals(AudioManager.MODE_NORMAL, r.audio.mode)
        assertTrue(r.audio.sets.isEmpty())
        // The join takes both, as without a prepare.
        r.engine.join(config, "attach1111", "call-1", 1_015_000L)
        assertTrue(r.wifi.isHeld)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, r.audio.mode)
    }
}
