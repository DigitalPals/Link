package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.gateway.*
import io.github.sparkcyf.voicesipagent.voice.*
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.contract.*
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class CallDiagnosticsTest {
    private class DiagPort(
        override val isClockSource: Boolean,
        private val sample: Short,
        var diag: PortDiagnostics? = null,
    ) : DigitalPort {
        override val format = DigitalAudio.format
        var clock: FrameClockListener? = null
        var blocked = false
        var verificationCount = 0
        var stopped = false
        override fun audioVerified() { verificationCount++ }
        override fun bridgeStopped() { stopped = true }
        private var frames = 0L
        override fun played() = frames
        override fun setClockListener(listener: FrameClockListener?) { clock = listener }
        override fun readFrame() = ShortArray(format.frameSamples) { sample }
        override fun capture() = if (blocked) null else readFrame()
        override fun writeFrame(frame: ShortArray) { frames++ }
        override fun diagnostics(): PortDiagnostics? = diag
    }

    @Test fun inboundSimulatedDelaysSleepAudioGapsAndPrivacy() {
        var elapsed = 10_000L
        var awake = 5_000L
        var nanos = 1_000_000_000L
        val recorded = mutableListOf<CallTiming>()
        val verified = mutableListOf<String>()
        val cell = FakeEndpoint("cellular")
        val sip = FakeEndpoint("sip")
        val policy = DigitalPolicy(
            ready = { true },
            elapsed = { elapsed },
            awake = { awake },
            elapsedNanos = { nanos },
            onCallFinished = { recorded += it },
            onMediaReady = { verified += it },
            nextSeq = { recorded.size + 1 },
        )
        val bridge = digitalBridge(cell, sip, policy).also { it.start() }
        fun drain() = repeat(3) { bridge.drain() }
        try {
            // Simulate a phone number and caller name that must never leak into diagnostics.
            val secretNumber = "+31687654321"
            val secretName = "Alice Private"
            val incoming = FakeLeg("cellular-in", LegDirection.INBOUND, Party(secretNumber, secretName), null)
            incoming.autoConfirmAnswer = false
            incoming.remoteProceeding()

            // Arrival at elapsed=10_000, awake=5_000.
            // Simulate a 45 ms delay inside SIP dial().
            sip.onDial = { leg ->
                elapsed += 45; awake += 45
                leg.remoteProceeding()
            }
            cell.handler!!.onIncomingCall(incoming)
            drain()
            val sipOut = sip.dialed.single()
            sipOut.sipCallId = "from-pixel"

            // SIP 180 Ringing arrives 310 ms after dial() (355 ms after arrival).
            elapsed += 310; awake += 310
            sipOut.remoteRinging()
            drain()

            // Pixel enters deep sleep for 400 ms while ringing (elapsed +450, awake +50).
            elapsed += 450; awake += 50
            sipOut.remoteAnswered()
            drain()

            // Cellular answer takes 180 ms to reach CONNECTED.
            elapsed += 180; awake += 180
            incoming.remoteAnswered()
            drain()

            // Cellular audio tap opens 90 ms after CONNECTED; SIP media opens 60 ms later.
            val downPort = DiagPort(
                isClockSource = true,
                sample = 123,
                diag = PortDiagnostics(
                    gainPeak = 30000, gainCuts = 7, toPhoneDrop = 2,
                    tapDown = GapSnapshot(samples = 100, maxMs = 68, over40 = 2, over100 = 0, jitterMs = 7, maxJitterMs = 14),
                    tapUp = GapSnapshot(samples = 98, maxMs = 44, over40 = 1, over100 = 0, jitterMs = 4, maxJitterMs = 9),
                    tapWrite = GapSnapshot(samples = 98, maxMs = 52, over40 = 1, over100 = 0, jitterMs = 3, maxJitterMs = 8),
                ),
            )
            val upPort = DiagPort(
                isClockSource = false,
                sample = 456,
                diag = PortDiagnostics(
                    toLinkUnder = 1, toPhoneDrop = 1, peerLoss = 2,
                    rtpJitterMeanMs = 11,
                    rtpJitterMaxMs = 29,
                    rtpLoss = 3,
                    jbufMaxMs = 40,
                    jbufEmpty = 1,
                    rttMs = 18,
                    fifoDrops = 2,
                    fifoUnderruns = 4,
                ),
            )
            elapsed += 90; awake += 90
            incoming.mediaUp(downPort)
            drain()
            elapsed += 60; awake += 60
            sipOut.mediaUp(upPort)
            drain()

            // Pump frames with steady 20 ms cadence, then inject a 55 ms stall, a 130 ms stall,
            // and 2 starved frames from the peer (SIP -> mobile).
            val session = checkNotNull(bridge.session)
            fun pump(deltaMs: Long, peerBlocked: Boolean = false) {
                nanos += deltaMs * 1_000_000L
                elapsed += deltaMs; awake += deltaMs
                upPort.blocked = peerBlocked
                downPort.clock!!.onFrame()
            }
            pump(20) // First frame both ways at +20 ms after media bridged -> 350 ms after answer requested.
            assertTrue(verified.isEmpty())
            bridge.verify(session)
            assertEquals("verified", MediaState.verified, session.flow?.state)
            bridge.verify(session)
            assertEquals(listOf("from-pixel"), verified)
            pump(20)
            pump(55)
            pump(130, peerBlocked = true)
            pump(20, peerBlocked = true)
            pump(20)

            // Hang up after 2_000 ms more.
            elapsed += 2_000; awake += 2_000
            sipOut.remoteEnded(HangupCause.NORMAL)
            drain()

            val timing = recorded.single()
            assertEquals(1, timing.seq)
            assertEquals(CallDirection.inbound, timing.direction)
            assertEquals(CallEnd.normal, timing.end)
            assertEquals(45L, timing.dialMs)
            assertEquals(355L, timing.ringMs)
            assertEquals(400L, timing.ringAsleepMs)
            assertEquals(400L, timing.asleepMs)
            assertEquals(805L, timing.answerReqMs)
            assertEquals(180L, timing.activeMs)
            assertEquals(90L, timing.cellMediaMs)
            assertEquals(150L, timing.sipMediaMs)
            assertEquals(150L, timing.mediaMs)
            assertEquals(170L, timing.firstToLinkMs)
            assertEquals(170L, timing.firstToPhoneMs)
            assertEquals(170L, timing.connectToTwoWayMs)
            assertEquals(350L, timing.twoWayMs) // activeMs(180) + mediaMs(150) + firstFrame(20)
            assertTrue(timing.hadMedia)

            // Verify tap, bridge (>40ms / >100ms / jitter / starved), and RTP/FIFO diagnostics.
            assertEquals(68L, timing.tapDown.maxMs)
            assertEquals(2L, timing.tapDown.over40)
            assertEquals(7L, timing.tapDown.jitterMs)
            assertEquals(44L, timing.tapUp.maxMs)
            assertEquals(1L, timing.tapUp.over40)
            assertEquals(52L, timing.tapWrite.maxMs)
            assertEquals(1L, timing.tapWrite.over40)
            assertEquals(130L, timing.bridge.pump.maxMs)
            assertEquals(2L, timing.bridge.pump.over40)
            assertEquals(1L, timing.bridge.pump.over100)
            assertTrue(timing.bridge.pump.jitterMs > 0)
            assertEquals(2L, timing.bridge.fromPeerEmpty)
            assertEquals(11L, timing.rtp?.rtpJitterMeanMs)
            assertEquals(29L, timing.rtp?.rtpJitterMaxMs)
            assertEquals(3L, timing.rtp?.rtpLoss)
            assertEquals(40L, timing.rtp?.jbufMaxMs)
            assertEquals(1L, timing.rtp?.jbufEmpty)
            assertEquals(18L, timing.rtp?.rttMs)
            assertEquals(2L, timing.rtp?.fifoDrops)
            assertEquals(4L, timing.rtp?.fifoUnderruns)
            assertTrue(downPort.stopped && upPort.stopped)
            assertEquals(1, downPort.verificationCount)
            assertEquals(1, upPort.verificationCount)
            assertEquals(30000L, timing.rtp?.gainPeak)
            assertEquals(7L, timing.rtp?.gainCuts)
            assertEquals(3L, timing.rtp?.toPhoneDrop)
            assertEquals(1L, timing.rtp?.toLinkUnder)
            assertEquals(2L, timing.rtp?.peerLoss)

            // Verify log line and wire CallReport are valid and privacy-safe.
            val logLine = timing.toLogLine()
            assertTrue(logLine.contains("dir=in"))
            assertTrue(logLine.contains("ringMs=355"))
            assertTrue(logLine.contains("ringAsleepMs=400"))
            assertTrue(logLine.contains("twoWayMs=350"))
            assertTrue(logLine.contains("tapDownOver40=2"))
            assertTrue(logLine.contains("bridgeOver40=2"))
            assertTrue(logLine.contains("bridgeOver100=1"))
            assertTrue(logLine.contains("rtpJitterMs=11"))
            assertFalse(logLine.contains(secretNumber))
            assertFalse(logLine.contains("54321"))
            assertFalse(logLine.contains(secretName))

            val wire = checkNotNull(timing.toWire(elapsed + 1_200L))
            assertEquals(1_200L, wire.agoMs)
            assertEquals(355L, wire.ringMs)
            assertEquals(400L, wire.rSleepMs)
            assertEquals(350L, wire.twoWayMs)
            assertEquals(2L, wire.audio?.dn40)
            assertEquals(2L, wire.audio?.br40)
            assertEquals(2L, wire.audio?.brStv)
            assertEquals(11L, wire.audio?.rtpJit)
            assertEquals(4L, wire.audio?.fUnder)
            val encoded = encode(Report(
                nonce = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                selection = Selection.matched,
                network = Signal.ready,
                incomingSip = Signal.ready,
                audio = Signal.ready,
                sms = Signal.ready,
                call = wire,
            ))
            assertTrue(encoded.size <= MAX_BYTES)
            assertNotNull(decode<Report>(encoded))
            val json = encoded.decodeToString()
            assertFalse(json.contains(secretNumber))
            assertFalse(json.contains(secretName))
        } finally {
            bridge.stop()
            drain()
        }
    }

    @Test fun outboundStagesAndUnansweredOrOneWayCalls() {
        var elapsed = 50_000L
        var awake = 50_000L
        var nanos = 5_000_000_000L
        val recorded = mutableListOf<CallTiming>()
        val verified = mutableListOf<String>()
        val cell = FakeEndpoint("cellular")
        val sip = FakeEndpoint("sip")
        val policy = DigitalPolicy(
            ready = { true },
            elapsed = { elapsed },
            awake = { awake },
            elapsedNanos = { nanos },
            onCallFinished = { recorded += it },
            onMediaReady = { verified += it },
            nextSeq = { recorded.size + 1 },
        )
        val bridge = digitalBridge(cell, sip, policy).also { it.start() }
        fun drain() = repeat(3) { bridge.drain() }
        try {
            // 1. Outbound call that connects and verifies two-way audio.
            cell.onDial = { leg ->
                elapsed += 30; awake += 30
                leg.remoteProceeding()
            }
            val sipIn = sip.incoming("link", "+31612345678")
            sipIn.sipCallId = "from-link"
            drain()
            val cellOut = cell.dialed.single()

            elapsed += 1_500; awake += 1_500
            cellOut.remoteAnswered()
            drain()

            val down = DiagPort(true, 10)
            val up = DiagPort(false, 20)
            elapsed += 120; awake += 120
            cellOut.mediaUp(down)
            sipIn.mediaUp(up)
            drain()

            val session = checkNotNull(bridge.session)
            elapsed += 40; awake += 40; nanos += 40_000_000L
            down.clock!!.onFrame()
            assertTrue(verified.isEmpty())
            bridge.verify(session)
            assertEquals("verified", MediaState.verified, session.flow?.state)
            bridge.verify(session)
            assertEquals(listOf("from-link"), verified)

            elapsed += 500; awake += 500
            cellOut.remoteEnded(HangupCause.NORMAL)
            drain()

            val outTiming = recorded[0]
            assertEquals(CallDirection.outbound, outTiming.direction)
            assertEquals(CallEnd.normal, outTiming.end)
            assertEquals(30L, outTiming.dialMs)
            assertEquals(30L, outTiming.ringMs) // outbound sends SIP 180 on cellular PROCEEDING
            assertEquals(1_530L, outTiming.answerReqMs)
            assertEquals(120L, outTiming.mediaMs)
            assertEquals(160L, outTiming.twoWayMs)
            assertTrue(outTiming.hadMedia)

            // 2. Unanswered inbound call cancelled during ring: twoWayMs is null, hadMedia is false.
            sip.onDial = { leg ->
                elapsed += 25; awake += 25
                leg.remoteProceeding()
            }
            val cancelled = cell.incoming("restricted")
            drain()
            elapsed += 700; awake += 100 // 600 ms asleep during ring
            cancelled.remoteEnded(HangupCause.CANCELLED)
            drain()

            val cancelTiming = recorded[1]
            assertEquals(CallDirection.inbound, cancelTiming.direction)
            assertEquals(CallEnd.cancelled, cancelTiming.end)
            assertEquals(25L, cancelTiming.dialMs)
            assertEquals(600L, cancelTiming.ringAsleepMs)
            assertNull(cancelTiming.answerReqMs)
            assertNull(cancelTiming.twoWayMs)
            assertFalse(cancelTiming.hadMedia)
            assertNull(cancelTiming.toWire(elapsed + 500)?.audio)

            // 3. One-way audio timeout: hadMedia is true, twoWayMs is null, starvation recorded.
            val cellIn = cell.incoming("restricted")
            drain()
            val sipOut = sip.dialed.last()
            sipOut.sipCallId = "one-way"
            elapsed += 200; awake += 200
            sipOut.remoteAnswered()
            drain()
            val down2 = DiagPort(true, 10)
            val up2 = DiagPort(false, 20).apply { blocked = true }
            elapsed += 50; awake += 50
            cellIn.mediaUp(down2)
            sipOut.mediaUp(up2)
            drain()
            val s3 = checkNotNull(bridge.session)
            elapsed += 8_000; awake += 8_000; nanos += 80_000_000L
            down2.clock!!.onFrame()
            bridge.verify(s3)
            drain()

            val failedTiming = recorded[2]
            assertEquals(CallEnd.unavailable, failedTiming.end)
            assertEquals("audio", failedTiming.fault)
            assertEquals("audio", failedTiming.toWire(elapsed)?.fault)
            assertEquals(listOf("from-link"), verified)
            assertNull(failedTiming.twoWayMs)
            assertTrue(failedTiming.hadMedia)
            assertEquals(1L, failedTiming.bridge.fromPeerEmpty)

            // 4. Diagnostics run only after both legs hang up, and a diagnostics error never blocks teardown.
            var diagnosticsSawBothEnded = false
            val throwingCell = cell.incoming("restricted")
            drain()
            val sipLeg = sip.dialed.last()
            sipLeg.remoteAnswered()
            drain()
            val throwingPort = object : DigitalPort {
                override val isClockSource = true
                override val format = DigitalAudio.format
                override fun setClockListener(listener: FrameClockListener?) {}
                override fun readFrame() = format.silence()
                override fun writeFrame(frame: ShortArray) {}
                override fun played() = 0L
                override fun capture() = format.silence()
                override fun diagnostics(): PortDiagnostics {
                    diagnosticsSawBothEnded = throwingCell.state == LegState.ENDED && sipLeg.state == LegState.ENDED
                    throw RuntimeException("binder failure")
                }
            }
            throwingCell.mediaUp(throwingPort)
            sipLeg.mediaUp(DiagPort(false, 20))
            drain()
            throwingCell.remoteEnded(HangupCause.NORMAL)
            drain()
            assertTrue("diagnostics must run after both legs hang up", diagnosticsSawBothEnded)
            assertEquals(LegState.ENDED, sipLeg.state)
            assertNull(bridge.session)
            assertEquals(4, recorded.size)
        } finally {
            bridge.stop()
            drain()
        }
    }

    /** Every flow counter comes from the SIP port's diagnostics: on the log line whenever it reported, on the wire bounded. */
    @Test fun flowCountersComeFromTheSipPortOnTheLogLineAndTheWire() {
        val keys = listOf("toLinkUnder", "toPhoneUnder", "toLinkDrop", "toPhoneDrop", "toLinkMaxDepth", "toPhoneMaxDepth",
            "toLinkFirstGapMs", "toPhoneFirstGapMs", "peerLoss", "gainCuts", "gainPeak", "pumpMaxMs")
        val rtp = PortDiagnostics(rtpLoss = 2, toLinkUnder = 3, toPhoneUnder = 4, toLinkDrop = 5, toPhoneDrop = 6,
            toLinkMaxDepth = 7, toPhoneMaxDepth = 8, toLinkFirstGapMs = 9_000, toPhoneFirstGapMs = 0, peerLoss = 10,
            gainCuts = 11, gainPeak = 12_345, pumpMaxMs = 13)
        val timing = CallTiming(seq = 7, direction = CallDirection.inbound, end = CallEnd.normal, endedElapsedMs = 100_000L,
            durationMs = 20_000L, asleepMs = 0L, twoWayMs = 300L, hadMedia = true, rtp = rtp)
        val line = timing.toLogLine()
        val expected = listOf(3L, 4L, 5L, 6L, 7L, 8L, 9_000L, 0L, 10L, 11L, 12_345L, 13L)
        for ((key, value) in keys.zip(expected)) assertTrue("$key in $line", line.contains(" $key=$value"))
        assertTrue(line.endsWith(" pumpMaxMs=13"))
        val flow = checkNotNull(timing.toWire(101_000L)?.flow)
        assertEquals(expected, listOf(flow.lkUnder, flow.phUnder, flow.lkDrop, flow.phDrop, flow.lkDepth, flow.phDepth,
            flow.lkGap, flow.phGap, flow.peerLoss, flow.gainCuts, flow.gainPeak, flow.pumpMax))
        // The old counters stay as they were.
        assertEquals(2L, timing.toWire(101_000L)?.audio?.rtpLoss)
        assertTrue(line.contains(" rtpLoss=2"))
        // Zeros still print, also when only the SIP port reported.
        val quiet = timing.copy(hadMedia = false, rtp = PortDiagnostics())
        for (key in keys) assertTrue("$key in quiet line", quiet.toLogLine().contains(" $key=0"))
        assertNull(quiet.toWire(101_000L)?.audio)
        assertEquals(0L, checkNotNull(quiet.toWire(101_000L)?.flow).pumpMax)
        // No SIP port diagnostics: no flow counters anywhere.
        val none = timing.copy(rtp = null)
        for (key in keys) assertFalse(key, none.toLogLine().contains(" $key="))
        assertNull(none.toWire(101_000L)?.flow)
        assertNotNull(none.toWire(101_000L)?.audio)
        // Out-of-range or negative readings are bounded so Link never refuses the report for them.
        val wild = timing.copy(rtp = PortDiagnostics(toLinkUnder = -1, toPhoneUnder = Long.MAX_VALUE, toLinkMaxDepth = -5,
            toLinkFirstGapMs = 99_000, toPhoneFirstGapMs = -1, gainPeak = MAX_AUDIO_COUNT + 1, pumpMaxMs = MAX_AUDIO_MS + 1))
        val bounded = checkNotNull(wild.toWire(101_000L))
        val bf = checkNotNull(bounded.flow)
        assertEquals(listOf(0L, MAX_AUDIO_COUNT, 0L, 20_000L, 0L, 32768L, MAX_AUDIO_MS),
            listOf(bf.lkUnder, bf.phUnder, bf.lkDepth, bf.lkGap, bf.phGap, bf.gainPeak, bf.pumpMax))
        val encoded = encode(Report("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", Selection.matched, Signal.ready, Signal.ready,
            Signal.ready, Signal.ready, call = bounded))
        assertTrue(encoded.size <= MAX_BYTES)
        assertNotNull(decode<Report>(encoded))
    }

    @Test fun storeAndGatewayDeliveryAckRetryExpiryAndForget() {
        val store = CallDiagnosticsStore()
        val t1 = CallTiming(seq = store.nextSequence(), direction = CallDirection.inbound, end = CallEnd.normal,
            endedElapsedMs = 1_000L, durationMs = 5_000L, asleepMs = 0L, ringMs = 300L, twoWayMs = 250L)
        val t2 = CallTiming(seq = store.nextSequence(), direction = CallDirection.outbound, end = CallEnd.busy,
            endedElapsedMs = 20_000L, durationMs = 3_000L, asleepMs = 0L, ringMs = 180L)
        store.record(t1)
        store.record(t2)

        // Oldest undelivered call is returned first with monotonic agoMs.
        assertEquals(1, store.peekForReport(25_000L)?.seq)
        assertEquals(24_000L, store.peekForReport(25_000L)?.agoMs)
        // Acknowledge seq 1 -> seq 2 becomes head.
        store.acknowledge(1)
        assertEquals(2, store.peekForReport(25_000L)?.seq)
        assertEquals(5_000L, store.peekForReport(25_000L)?.agoMs)
        // Expired entries (> MAX_CALL_AGO_MS) are dropped instead of blocking newer ones.
        val t3 = CallTiming(seq = store.nextSequence(), direction = CallDirection.inbound, end = CallEnd.normal,
            endedElapsedMs = 4_000_000L, durationMs = 1_000L, asleepMs = 0L)
        store.record(t3)
        assertEquals(3, store.peekForReport(4_005_000L)?.seq)
        assertEquals(5_000L, store.peekForReport(4_005_000L)?.agoMs)

        // Wire with PixelGateway: call is sent ONLY when Link-Gateway-Accepts contains "call",
        // acknowledged only on 200, and cleared on forget() or 401.
        var now = 4_010_000L
        var wall = 2_000_000_000L
        var accepts = setOf(CLOCK_FIELD)
        var failReportStatus = 0
        val reports = mutableListOf<Report>()
        val disk = object : PrivateStorage {
            var secret: SecretKey? = null
            var data: ByteArray? = null
            override fun read(): ByteArray? = data
            override fun key(create: Boolean): SecretKey? {
                if (secret == null && create) secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                return secret
            }
            override fun replace(bytes: ByteArray) { data = bytes }
            override fun erase() { secret = null; data = null }
        }
        val pairingStore = PairingStore(disk)
        val invitation = checkNotNull(decode<Invitation>(javaClass.getResource("/invitation.json")!!.readText().trim().encodeToByteArray()))
        val challenge = checkNotNull(decode<Challenge>(javaClass.getResource("/challenge.json")!!.readText().trim().encodeToByteArray()))
        val evidence = object : Evidence {
            override fun unlocked() = true
            override fun sample(subscription: Int) = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready)
            override fun pendingCall(): CallReport? = store.peekForReport(now)
            override fun acknowledgeCall(seq: Int) = store.acknowledge(seq)
            override fun clearCalls() = store.clear()
        }
        val transport = Transport { _, path, _, body ->
            when (path) {
                CLAIM_PATH -> Reply(202)
                POLL_PATH -> Reply(200, encode(Challenge(challenge.nonce, Routes(true, true))), accepts = accepts)
                REPORT_PATH -> {
                    val rep = checkNotNull(decode<Report>(body))
                    reports += rep
                    if (failReportStatus != 0) Reply(failReportStatus) else Reply(200, encode(Routes(true, true)))
                }
                else -> error(path)
            }
        }
        val gw = PixelGateway(pairingStore, evidence, { now }, { wall }, transport)
        assertEquals(State.pending, gw.claim(encode(invitation), 43291).state)

        // Older Link (Accepts: clock only) -> call omitted, stays queued on Pixel.
        assertEquals(Routes(true, true), gw.poll().eligible)
        assertNull(reports.last().call)
        assertEquals(3, store.peekForReport(now)?.seq)

        // Newer Link (Accepts: clock,call), but 503 response -> call included, NOT acknowledged yet.
        accepts = setOf(CLOCK_FIELD, CALL_FIELD)
        failReportStatus = 503
        now += 10_000L
        assertEquals(State.retry, gw.poll().state)
        assertEquals(3, reports.last().call?.seq)
        assertEquals(20_000L, reports.last().call?.agoMs)
        assertEquals(3, store.peekForReport(now)?.seq)

        // Retry succeeds (200) -> call delivered with updated agoMs and acknowledged.
        failReportStatus = 0
        now += 10_000L
        // Also jump wall clock backwards by 1 hour to prove monotonic agoMs is unaffected.
        wall -= 3_600L
        assertEquals(Routes(true, true), gw.poll().eligible)
        assertEquals(3, reports.last().call?.seq)
        assertEquals(30_000L, reports.last().call?.agoMs)
        assertNull(store.peekForReport(now))

        // HTTP 400 refusal drops the offending pending call so the next poll restores routes.
        store.record(CallTiming(seq = 4, direction = CallDirection.inbound, end = CallEnd.normal,
            endedElapsedMs = now, durationMs = 1_000L, asleepMs = 0L))
        failReportStatus = 400
        now += 5_000L
        assertEquals(State.retry, gw.poll().state)
        assertEquals(4, reports.last().call?.seq)
        assertNull("400 refusal must drop the poisoned call payload", store.peekForReport(now))
        failReportStatus = 0
        now += 5_000L
        assertEquals(Routes(true, true), gw.poll().eligible)
        assertNull(reports.last().call)

        // Unpairing clears queued call diagnostics.
        store.record(CallTiming(seq = 5, direction = CallDirection.inbound, end = CallEnd.normal,
            endedElapsedMs = now, durationMs = 1_000L, asleepMs = 0L))
        assertNotNull(store.peekForReport(now))
        gw.forget()
        assertNull(store.peekForReport(now))
        assertTrue(store.snapshot().isEmpty())
    }

    /** End-to-end Kotlin PixelGateway -> Go Link over loopback TLS with Link-Gateway-Accepts: clock,call,flow,radio. */
    @Test(timeout = 30_000) fun callTimingOverLocalTLSWithLink() {
        val executable = System.getProperty("link.peer")
        assumeNotNull(executable)
        val peer = ProcessBuilder(executable, "-test.run=^TestPixelPeer$").apply {
            environment()["LINK_GATEWAY_PEER"] = "1"
        }.start()
        try {
            val reader = peer.inputStream.bufferedReader()
            val writer = peer.outputStream.bufferedWriter()
            fun command(input: String): String {
                writer.write(input)
                writer.newLine()
                writer.flush()
                return checkNotNull(reader.readLine())
            }
            val disk = object : PrivateStorage {
                var secret: SecretKey? = null
                var data: ByteArray? = null
                override fun read(): ByteArray? = data
                override fun key(create: Boolean): SecretKey? {
                    if (secret == null && create) secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                    return secret
                }
                override fun replace(bytes: ByteArray) { data = bytes }
                override fun erase() { secret = null; data = null }
            }
            val store = CallDiagnosticsStore()
            var now = 10_000L
            var wall = 0L
            val evidence = object : Evidence {
                override fun unlocked() = true
                override fun sample(subscription: Int) = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready)
                override fun clock() = Clock(now, now, 0)
                override fun pendingCall(): CallReport? = store.peekForReport(now)
                override fun acknowledgeCall(seq: Int) = store.acknowledge(seq)
                override fun clearCalls() = store.clear()
                override fun radio(subscription: Int) = Radio(Service.inService, 3, Rat.nr_nsa, -98, -11, 9, false)
            }
            val connection = LinkConnection { address -> Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), address.port) }
            val gw = PixelGateway(PairingStore(disk), evidence, { now }, { wall }, connection)

            val invite = checkNotNull(decode<Invitation>(command("invite").encodeToByteArray()))
            wall = invite.expires - INVITE_SECONDS
            assertEquals(State.pending, gw.claim(encode(invite), 43291).state)
            assertEquals("paired", command("confirm " + checkNotNull(gw.comparison())))
            assertEquals("selected", command("select-for-fixture"))
            command("calls on")
            // Skew Pixel wall clock +3 hours ahead of Link after pairing: call reporting must stay immune.
            wall += 10_800L
            assertEquals(Routes(true, false), gw.poll().eligible)
            // The media message and the final diagnostic use the negotiated private connection.
            gw.reportMediaReady(checkNotNull(gw.refreshVoice()), "outbound@fixture")
            assertEquals("1", command("media-count"))
            // This Link lists `radio`: it shows the Pixel's reception.
            val radio = command("radio")
            assertTrue(radio, radio.startsWith("""{"service":"in","level":3,"rat":"nr_nsa","rsrp":-98,"rsrq":-11,"sinr":9,"roaming":false,"age_s":"""))

            // Record a completed call with >40 ms gaps and jitter on the Pixel.
            store.record(CallTiming(
                seq = store.nextSequence(),
                direction = CallDirection.inbound,
                end = CallEnd.normal,
                fault = "network",
                endedElapsedMs = now,
                durationMs = 18_000L,
                asleepMs = 200L,
                dialMs = 40L,
                ringMs = 420L,
                ringAsleepMs = 200L,
                answerReqMs = 2_400L,
                activeMs = 190L,
                mediaMs = 110L,
                twoWayMs = 340L,
                hadMedia = true,
                tapDown = GapSnapshot(samples = 800, maxMs = 64, over40 = 3, over100 = 0, jitterMs = 8, maxJitterMs = 15),
                tapUp = GapSnapshot(samples = 800, maxMs = 48, over40 = 1, over100 = 0, jitterMs = 5, maxJitterMs = 10),
                tapWrite = GapSnapshot(samples = 800, maxMs = 22, over40 = 0, over100 = 0, jitterMs = 1, maxJitterMs = 4),
                bridge = BridgeDiagnostics(pump = GapSnapshot(samples = 800, maxMs = 71, over40 = 2, over100 = 0, jitterMs = 6, maxJitterMs = 12), fromPeerEmpty = 1),
                rtp = PortDiagnostics(rtpJitterMeanMs = 9, rtpJitterMaxMs = 24, rtpLoss = 2, jbufMaxMs = 40, jbufEmpty = 1, rttMs = 14, fifoDrops = 1, fifoUnderruns = 2,
                    toLinkUnder = 3, toPhoneUnder = 1, toLinkDrop = 2, toPhoneDrop = 4, toLinkMaxDepth = 5, toPhoneMaxDepth = 6,
                    toLinkFirstGapMs = 4_200, peerLoss = 7, gainCuts = 8, gainPeak = 9_000, pumpMaxMs = 21),
            ))
            now += 1_500L
            // Eligibility stays intact even with audio gaps.
            assertEquals(Routes(true, false), gw.poll().eligible)
            assertNull("call report must be acknowledged after 200", store.peekForReport(now))

            val timingJson = command("timing")
            assertTrue(timingJson, timingJson.contains(""""termination":"network""""))
            assertFalse(timingJson.contains("outbound@fixture"))
            assertTrue(timingJson, timingJson.contains(""""calls_recorded":1"""))
            assertTrue(timingJson, timingJson.contains(""""pixel_reporting":true"""))
            assertTrue(timingJson, timingJson.contains(""""clock_basis":"local_monotonic_each_host""""))
            assertTrue(timingJson, timingJson.contains(""""ring_ms":420"""))
            assertTrue(timingJson, timingJson.contains(""""two_way_ms":340"""))
            assertTrue(timingJson, timingJson.contains(""""tap_down_over_40ms":3"""))
            assertTrue(timingJson, timingJson.contains(""""bridge_over_40ms":2"""))
            assertTrue(timingJson, timingJson.contains(""""rtp_jitter_ms":9"""))
            // This Link lists `flow`, so each direction's counters arrive too.
            assertTrue(timingJson, timingJson.contains(""""to_link_underruns":3,"to_phone_underruns":1,"to_link_drops":2,"to_phone_drops":4"""))
            assertTrue(timingJson, timingJson.contains(""""to_link_first_gap_ms":4200,"peer_loss":7,"gain_cuts":8,"gain_peak":9000,"pump_max_ms":21"""))
            assertFalse(timingJson, timingJson.contains("to_phone_first_gap_ms"))

            // Revoking the pairing clears Link's timing readout and the Pixel's store.
            command("revoke")
            assertEquals(State.rejected, gw.poll().state)
            val afterRevoke = command("timing")
            assertTrue(afterRevoke, afterRevoke.contains(""""calls_recorded":0"""))
            assertTrue(afterRevoke, afterRevoke.contains(""""pixel_reporting":false"""))

            writer.close()
            assertTrue(peer.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, peer.exitValue())
        } finally {
            peer.destroyForcibly()
        }
    }
}
