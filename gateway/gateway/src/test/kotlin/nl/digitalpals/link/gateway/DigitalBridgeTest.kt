package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.gateway.*
import io.github.sparkcyf.voicesipagent.voice.*
import nl.digitalpals.link.gateway.contract.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DigitalBridgeTest {
    private var now = 0L
    private var admitted = true
    private val cell = FakeEndpoint("cellular")
    private val sip = FakeEndpoint("sip")
    private val bridge = digitalBridge(cell, sip, DigitalPolicy({ admitted }, { now })).also { it.start() }
    private fun drain() = repeat(3) { bridge.drain() }
    @After fun close() { bridge.stop(); drain() }

    private class Port(override val isClockSource: Boolean, val sample: Short) : DigitalPort {
        override val format = DigitalAudio.format
        var clock: FrameClockListener? = null
        var received: ShortArray? = null
        var silent = false
        var blocked = false
        var fail = false
        private var frames = 0L
        override fun played() = frames
        override fun setClockListener(listener: FrameClockListener?) { clock = listener }
        override fun readFrame() = ShortArray(320) { if (silent) 0 else sample }
        override fun capture() = if (blocked) null else readFrame()
        override fun writeFrame(frame: ShortArray) {
            check(!fail)
            received = frame
            frames++
        }
    }

    private val down = Port(true, 101)
    private val up = Port(false, 202)
    private fun connect(incoming: Boolean): Pair<FakeLeg, FakeLeg> {
        val a = if (incoming) cell.incoming("restricted") else sip.incoming("link", "+31612345678")
        drain()
        val b = if (incoming) sip.dialed.last() else cell.dialed.last()
        assertEquals(if (incoming) INCOMING_TARGET else "+31612345678", b.target)
        assertFalse("answer" in a.actions)
        assertNull(down.clock)
        b.remoteAnswered()
        drain()
        assertEquals(1, a.actions.count { it == "answer" })
        val cellular = if (incoming) a else b
        val network = if (incoming) b else a
        cellular.mediaUp(down)
        network.mediaUp(up)
        drain()
        return cellular to network
    }

    private fun verifyFlow() {
        val session = checkNotNull(bridge.session)
        assertEquals(MediaState.verifying, session.flow?.state)
        down.clock!!.onFrame()
        bridge.verify(session)
        assertEquals(MediaState.verified, session.flow?.state)
        assertArrayEquals(ShortArray(320) { 101 }, up.received)
        assertArrayEquals(ShortArray(320) { 202 }, down.received)
    }

    /** A cellular leg its endpoint may offer again: what the bridge told it, in order, beside what it did. */
    private class Offered : AbstractCallLeg("cellular-offered", "cellular", LegDirection.INBOUND, Party("restricted"), null, null),
        OfferedLeg {
        val marks = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun ring() { transition(LegState.RINGING) }
        override fun answer() { marks += "answer"; transition(LegState.CONNECTED) }
        override fun hangup(cause: HangupCause) { marks += "hangup:$cause"; transition(LegState.ENDED, cause) }
        override fun sendDtmf(digit: Char, durationMs: Int) = Unit
        override fun refused(reason: Unforwarded) { marks += "refused:${reason.name}" }
        /** False: its endpoint released it just before the bridge dialed. */
        var dialable = true
        override fun dialing(): Boolean { marks += "dialing"; return dialable }
        override fun taken() { marks += "taken" }
        fun arrive(handler: IncomingCallHandler) { transition(LegState.PROCEEDING); handler.onIncomingCall(this) }
    }

    /** Refused before Link is dialed, the leg hears why first, so its call can be offered again; never declined. */
    @Test fun aRefusalBeforeDialingTellsTheLegWhyBeforeHangingUp() {
        admitted = false
        val notReady = Offered()
        notReady.arrive(checkNotNull(cell.handler))
        drain()
        assertEquals(listOf("refused:bridge_not_ready", "hangup:UNAVAILABLE"), notReady.marks)
        assertTrue(sip.dialed.isEmpty())
        assertNull(bridge.session)
        // A handler captured before the bridge stopped.
        admitted = true
        val handler = checkNotNull(cell.handler)
        bridge.stop()
        drain()
        val stopping = Offered()
        stopping.arrive(handler)
        drain()
        assertEquals(listOf("refused:bridge_stopping", "hangup:UNAVAILABLE"), stopping.marks)
        assertTrue(sip.dialed.isEmpty())
    }

    /** Released by its endpoint just before the bridge dials: nothing is dialed, and the bridge is free. */
    @Test fun aLegReleasedBeforeDialingIsNeverDialed() {
        val released = Offered().apply { dialable = false }
        released.arrive(checkNotNull(cell.handler))
        drain()
        assertEquals(listOf("dialing"), released.marks)
        assertTrue(sip.dialed.isEmpty())
        assertNull(bridge.session)
        // The next call is dialed as usual.
        val next = Offered()
        next.arrive(checkNotNull(cell.handler))
        drain()
        assertEquals(1, sip.dialed.size)
        assertSame(next, bridge.session?.inbound)
    }

    /** Dialing is marked before Link is dialed; taken only once Link's side rings or answers. */
    @Test fun anOfferedCallIsTakenOnlyOnceLinksSideRings() {
        val ringing = Offered()
        sip.onDial = { assertEquals(listOf("dialing"), ringing.marks); it.remoteProceeding() }
        ringing.arrive(checkNotNull(cell.handler))
        drain()
        assertEquals(listOf("dialing"), ringing.marks)
        val link = sip.dialed.single()
        link.remoteRinging()
        drain()
        assertEquals(listOf("dialing", "taken"), ringing.marks.distinct())
        // A second call while the bridge has one is declined as before: busy, not refused.
        val busy = Offered()
        busy.arrive(checkNotNull(cell.handler))
        drain()
        assertEquals(listOf("hangup:BUSY"), busy.marks)
        link.remoteEnded(HangupCause.NORMAL)
        drain()
        assertNull(bridge.session)
        // Answered at once, without a ring first, it is taken as well; a dial that fails before ringing is not.
        sip.onDial = { it.remoteProceeding() }
        val answered = Offered()
        answered.arrive(checkNotNull(cell.handler))
        drain()
        sip.dialed.last().remoteAnswered()
        drain()
        assertTrue(answered.marks.containsAll(listOf("dialing", "taken", "answer")))
        assertTrue(answered.marks.indexOf("taken") < answered.marks.indexOf("answer"))
        sip.dialed.last().remoteEnded(HangupCause.NORMAL)
        drain()
        val failed = Offered()
        failed.arrive(checkNotNull(cell.handler))
        drain()
        sip.dialed.last().remoteEnded(HangupCause.NETWORK_ERROR)
        drain()
        assertEquals("dialing", failed.marks.first())
        assertFalse(failed.marks.toString(), "taken" in failed.marks || failed.marks.any { it.startsWith("refused") })
    }

    @Test fun incomingBothPathsTonesAndRemoteHangup() {
        val (cellular, network) = connect(true)
        verifyFlow()
        "02*#A+".forEach(network::remoteDtmf)
        drain()
        assertEquals("02*#".toList(), cellular.dtmf)
        network.remoteEnded(HangupCause.NORMAL)
        drain()
        assertNull(down.clock)
        assertNull(bridge.session)
        assertEquals(LegState.ENDED, cellular.state)
        network.remoteDtmf('7')
        drain()
        assertEquals(4, cellular.dtmf.size)
    }

    /**
     * A suspected spam label names the call by its INVITE's Call-ID, noted when the INVITE is
     * created: Link may refuse the call (busy) before the label looks again, and the Call-ID is
     * still there. Link keeps a refused call and can mark it.
     */
    @Test fun theInvitesCallIdOutlivesARefusedCall() {
        sip.onDial = {} // pjsua makes the INVITE a moment after the dial.
        val cellular = cell.incoming("restricted")
        drain()
        val network = sip.dialed.last()
        assertNull(bridge.sipCallId(cellular))
        // The label is seen before the INVITE exists.
        var at = 0L
        val timers = mutableListOf<Pair<Long, () -> Unit>>()
        val reports = SpamReports({ at }, { delay, task -> timers += at + delay to task })
        assertTrue(reports.seen(RingingCall(1L, 0L) { bridge.sipCallId(cellular) }))
        assertNull(reports.take())
        // 5 ms on the INVITE exists; at 35 ms Link answers busy and the session ends.
        network.sipCallId = CALL_ID
        network.remoteProceeding()
        network.remoteEnded(HangupCause.BUSY)
        drain()
        assertNull(bridge.session)
        assertEquals(LegState.ENDED, cellular.state)
        // The label's next look, at 100 ms, still finds it.
        at = 100
        timers.filter { it.first <= at }.forEach { timers.remove(it); it.second() }
        assertEquals(CALL_ID, checkNotNull(reports.take()).spam.sipCallId)
        assertEquals(CALL_ID, bridge.sipCallId(cellular))
        // An INVITE made before the bridge listened is noted too; another call's leg never gets one.
        sip.onDial = { it.sipCallId = OTHER_ID; it.remoteProceeding() }
        val next = cell.incoming("restricted")
        drain()
        assertEquals(OTHER_ID, bridge.sipCallId(next))
        assertEquals(CALL_ID, bridge.sipCallId(cellular))
        assertNull(bridge.sipCallId(FakeLeg("cellular", LegDirection.INBOUND, Party(null), null)))
    }

    @Test fun outgoingBothPathsBusyAndCellularHangup() {
        val (cellular, network) = connect(false)
        verifyFlow()
        admitted = false
        val other = sip.incoming("link", "1233")
        drain()
        assertEquals(HangupCause.BUSY, other.endCause)
        assertEquals(1, cell.dialed.size)
        cellular.remoteEnded(HangupCause.NORMAL)
        drain()
        assertEquals(LegState.ENDED, network.state)
        val stale = sip.incoming("link", "1233")
        drain()
        assertEquals(HangupCause.UNAVAILABLE, stale.endCause)
    }

    @Test fun thePhoneAppCanCoverSetupFromDialingThroughHangup() {
        TestEvidence.watch()
        try {
            assertFalse(TestEvidence.coverCall())
            val network = sip.incoming("link", "+31612345678")
            drain()
            val cellular = cell.dialed.single()
            // Still dialing. Opening the phone app must not count as a result.
            assertTrue(TestEvidence.coverCall())
            assertEquals(TestEvidence.Checks(), TestEvidence.snapshot())
            cellular.remoteAnswered()
            drain()
            val session = checkNotNull(bridge.session)
            cellular.mediaUp(down)
            network.mediaUp(up)
            drain()
            repeat(60) {
                now += 100
                down.clock!!.onFrame()
                bridge.verify(session)
            }
            assertEquals(TestEvidence.Checks(), TestEvidence.snapshot())
            cellular.remoteEnded(HangupCause.NORMAL)
            drain()
            assertEquals(TestEvidence.Result.worked, TestEvidence.snapshot().callOut.result)
            val complete = TestEvidence.snapshot()
            TestEvidence.textInFailed()
            TestEvidence.textIn(acknowledged = true)
            TestEvidence.textOut(SmsSend.sent, SmsDelivery.delivered)
            TestEvidence.call(false, true, 6_000, 6_000, 7_000, ended = true)
            assertEquals(complete, TestEvidence.snapshot())
            TestEvidence.uncover()
            assertFalse(TestEvidence.coverCall())
            TestEvidence.textIn(acknowledged = true)
            assertEquals(TestEvidence.Result.worked, TestEvidence.snapshot().textIn.result)
        } finally { TestEvidence.stop() }
    }

    @Test fun theWizardsTestTicksACallOnlyAfterFiveSecondsOfSoundEachWay() {
        TestEvidence.watch()
        try {
            for (incoming in listOf(true, false)) {
                val (cellular, _) = connect(incoming)
                val session = checkNotNull(bridge.session)
                fun run(millis: Long) = repeat((millis / 100).toInt()) {
                    now += 100
                    down.clock!!.onFrame()
                    bridge.verify(session)
                }
                fun check() = TestEvidence.snapshot().let { if (incoming) it.callIn else it.callOut }
                run(2_000)
                assertEquals(TestEvidence.Result.inCall, check().result)
                assertTrue(check().toLinkMs in 1_500..2_000 && check().toPhoneMs in 1_500..2_000)
                run(4_000)
                cellular.remoteEnded(HangupCause.NORMAL)
                drain()
                assertEquals(TestEvidence.Result.worked, check().result)
                assertTrue(check().toLinkMs >= TestEvidence.SOUND_MILLIS && check().toPhoneMs >= TestEvidence.SOUND_MILLIS)
            }
            // Only results, durations and counts: nothing about the parties.
            assertFalse(TestEvidence.snapshot().toString().contains("+31612345678"))
        } finally { TestEvidence.stop() }
        assertEquals(TestEvidence.Checks(), TestEvidence.snapshot())
    }

    @Test fun silenceCountsButLossAfterVerificationEndsBothLegs() {
        val (a, b) = connect(true)
        down.silent = true
        up.silent = true
        down.clock!!.onFrame()
        val session = checkNotNull(bridge.session)
        bridge.verify(session)
        assertEquals(MediaState.verified, session.flow?.state)
        up.blocked = true
        now += 1_001
        down.clock!!.onFrame()
        bridge.verify(session)
        drain()
        assertNull(bridge.session)
        assertEquals(LegState.ENDED, a.state)
        assertEquals(LegState.ENDED, b.state)
    }

    @Test fun emptyInjectionQueueTimesOutEvenWithOpenPorts() {
        val (a, b) = connect(false)
        up.blocked = true
        down.clock!!.onFrame()
        val session = checkNotNull(bridge.session)
        now = 7_999
        bridge.verify(session)
        assertEquals(MediaState.verifying, session.flow?.state)
        now++
        bridge.verify(session)
        drain()
        assertNull(bridge.session)
        assertNull(down.clock)
        assertEquals(LegState.ENDED, a.state)
        assertEquals(LegState.ENDED, b.state)
    }

    @Test fun injectionFailureIsTerminal() {
        val (a, b) = connect(false)
        down.fail = true
        down.clock!!.onFrame()
        bridge.verify(checkNotNull(bridge.session))
        drain()
        assertNull(bridge.session)
        assertEquals(LegState.ENDED, a.state)
        assertEquals(LegState.ENDED, b.state)
    }

    @Test fun busyUntilTeardownCompletes() {
        val (cellular, network) = connect(true)
        cellular.autoConfirmEnd = false
        network.remoteEnded(HangupCause.NORMAL)
        drain()
        assertNull(down.clock)
        admitted = false
        val other = sip.incoming("link", "1233")
        drain()
        assertEquals(HangupCause.BUSY, other.endCause)
        cellular.remoteEnded(HangupCause.NORMAL)
        drain()
        assertNull(bridge.session)
        assertEquals(1, cellular.actions.count { it.startsWith("hangup:") })
    }

    @Test fun cancelAndLostPreflightNeverAnswer() {
        val initial = sip.incoming("link", "1233")
        drain()
        initial.remoteEnded(HangupCause.CANCELLED)
        drain()
        assertEquals(LegState.ENDED, cell.dialed.single().state)
        val next = cell.incoming("unavailable")
        drain()
        admitted = false
        sip.dialed.last().remoteAnswered()
        drain()
        assertFalse("answer" in next.actions)
        assertEquals(LegState.ENDED, next.state)
        assertNull(bridge.session)
    }

    @Test fun onlyCanonicalRequestUsersAndNoOverrides() {
        fun message(user: String, extra: String = "") =
            "INVITE sip:$user@192.168.10.5:32000;transport=TLS SIP/2.0\r\nFrom: <sip:link@home>\r\n$extra\r\n"
        javaClass.getResource("/voice-target.csv")!!.readText().trim().lines().drop(1).forEach {
            val (name, user, allowed) = it.split(',')
            assertEquals(name, allowed.toBoolean(), linkTarget(message(user)) != null)
        }
        for (header in listOf("X-VSA-Dial", "x-vsa-simslot", "X-Link-SIM", "X-Link-Caller", "Replaces")) {
            assertNull(linkTarget(message("1233", "$header: 1\r\n")))
        }
    }

    private companion object {
        const val CALL_ID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
        const val OTHER_ID = "0f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
    }
}
