package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.gateway.FakeEndpoint
import io.github.sparkcyf.voicesipagent.gateway.FakeLeg
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.Party
import java.io.IOException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.contract.*
import org.junit.Assert.*
import org.junit.Test

/** Offline simulations for idle SIP registration recovery, Wi-Fi return and active-call preservation. */
class VoiceSupervisorTest {
    private class Disk : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        var reads = 0
        override fun read(): ByteArray? { reads++; return data }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) key = KeyGenerator.getInstance("AES").generateKey()
            return key
        }
        override fun replace(bytes: ByteArray) { data = bytes }
        override fun erase() { key = null; data = null }
    }

    private val cert: X509Certificate = TestCertificate.leaf

    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/$name.json")).readText().trim().encodeToByteArray()

    private val claim = checkNotNull(decode<Claim>(fixture("claim")))
    private val pin = checkNotNull(decode<Invitation>(fixture("invitation"))).pin
    private val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
    private val profileA = checkNotNull(decode<VoiceProfile>(fixture("voice")))
    private val profileB = VoiceProfile(
        claim.binding,
        "pixel-fedcba9876543210fedcba9876543210",
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 9 }),
    )

    private val disk = Disk().also { PairingStore(it).write(pair, first = true) }
    private val settings = MemorySettings()
    private val texts = Disk()
    private var now = 1_000L
    private var unlocked = true
    private var wifi = true
    private var link = true
    private var contact = true
    private var activeProfile = profileA
    private var wakeups = 0
    private val runtimes = mutableListOf<SimulatedRuntime>()
    private val supervisor: VoiceSupervisor<SimulatedRuntime>

    private inner class SimulatedRuntime(
        override val session: VoiceSession,
        override val gateway: PixelGateway,
    ) : VoiceRuntime {
        val cell = FakeEndpoint("cellular")
        val sip = FakeEndpoint("sip")
        val bridge = digitalBridge(cell, sip, DigitalPolicy({ gateway.canCall(session) && available() }, { now }))
        var started = false
        var stopped = false
        var sipStartedFlag = false
        var controlOk = true
        var audioOk = true
        var helperFailed = false
        var helperWaiting = false
        var cellReady = false
        var regGrantStart: Long? = null
        var regGrantSeconds = REGISTER_SECONDS
        var sipReadyFlag = false

        override fun start() {
            started = true
            bridge.start()
        }

        override fun stop() {
            stopped = true
            gateway.dropVoice(session)
            bridge.stop()
            bridge.drain()
        }

        override fun inCall(): Boolean = bridge.session != null

        override fun available(): Boolean =
            supervisor.isCurrent(this) && sipRegistered() && controlOk && audioOk && !helperFailed

        override fun sipStarted(): Boolean = sipStartedFlag

        override fun sipRegistered(): Boolean {
            val start = regGrantStart ?: return false
            return sipReadyFlag && !stopped &&
                Registration(session.profile.account, true, regGrantSeconds, now - start)
                    .current(session.profile.account)
        }

        override fun control(): Boolean = controlOk
        override fun audioReady(): Boolean = audioOk
        override fun helperError(): Boolean = helperFailed
        override fun waitingForHelper(): Boolean = helperWaiting
        override fun refreshHelper() = Unit
        override fun startSip() { sipStartedFlag = true }
        override fun setCellReadiness(ready: Boolean) { cellReady = ready }

        fun register(seconds: Int = REGISTER_SECONDS) {
            regGrantStart = now
            regGrantSeconds = seconds
            sipReadyFlag = true
            supervisor.onSipStatus(this, ready = true, detail = "registered")
        }

        fun disconnectSip(detail: String = "disconnected") {
            regGrantStart = null
            sipReadyFlag = false
            supervisor.onSipStatus(this, ready = false, detail = detail)
        }

        fun preflight(): VoiceCheck = VoiceCheck(
            helper = if (helperFailed) Signal.unavailable else Signal.ready,
            supported = audioOk,
            control = controlOk,
            registered = sipRegistered(),
        )
    }

    private val evidence = object : Evidence {
        override fun unlocked() = unlocked
        override fun localNetwork() = wifi
        override fun sample(subscription: Int): Readiness {
            val smsSignal = if (unlocked) Signal.ready else Signal.needs_unlock
            val base = Readiness(Selection.matched, Signal.ready, sms = smsSignal)
            val voiceCheck = supervisor.current?.takeIf { it.session.subscription == subscription }?.preflight()
            return if (voiceCheck == null) base else base.withVoice(voiceCheck)
        }
    }

    private val transport = Transport { _, path, _, _ ->
        if (!link) throw IOException()
        when (path) {
            POLL_PATH -> Reply(200, encode(Challenge(checkNotNull(decode<Challenge>(fixture("challenge"))).nonce, Routes(true, true))))
            REPORT_PATH -> Reply(200, encode(Routes(contact, true)))
            VOICE_PATH -> Reply(200, encode(activeProfile), leaf = cert)
            SMS_NEXT_PATH -> Reply(202)
            else -> error("unexpected path $path")
        }
    }

    private val recovery = VoiceRecovery { now }
    private val gateway = PixelGateway(PairingStore(disk, settings), evidence, { now }, { 0L }, transport)

    init {
        supervisor = VoiceSupervisor(recovery, onWake = { wakeups++ }) { session, gw ->
            SimulatedRuntime(session, gw).also { runtimes += it }
        }
    }

    private fun pollAndUpdate(forceStop: Boolean = false): Status {
        val status = gateway.poll()
        val session = if (status.state == State.paired && status.requested.calls &&
            status.evidence.network == Signal.ready
        ) gateway.refreshVoice() else null
        supervisor.update(session, gateway, forceStop = forceStop)
        return status
    }

    /** Brings the simulated runtime up to a registered, admitted steady state. */
    private fun bringUpCalls(): SimulatedRuntime {
        pollAndUpdate()
        val rt = checkNotNull(supervisor.current)
        pollAndUpdate()
        assertTrue(rt.sipStartedFlag)
        rt.register()
        val status = pollAndUpdate()
        assertTrue(status.eligible.calls)
        assertTrue(rt.cellReady)
        return rt
    }

    @Test fun idleSipDisconnectRecoversWithBoundedBackoffAndResetsWhenAdmitted() {
        val first = bringUpCalls()
        val wakesBefore = wakeups

        // Idle SIP TLS disconnect wakes once to report loss to Link and stops the stale runtime.
        first.disconnectSip("disconnected")
        assertTrue(first.stopped)
        assertNull(supervisor.current)
        assertEquals(wakesBefore + 1, wakeups)
        assertEquals(Saved.paired, gateway.local().saved)

        // Repeated registration failures follow strict bounded backoff: 10, 20, 40, 60, 60 s.
        for (delaySeconds in listOf(10, 20, 40, 60, 60)) {
            now += delaySeconds * 1_000L - 1
            pollAndUpdate()
            assertNull("must wait full $delaySeconds s before retry", supervisor.current)

            now += 1
            pollAndUpdate()
            val attempt = checkNotNull(supervisor.current)
            pollAndUpdate()
            assertTrue(attempt.sipStartedFlag)
            // Failed attempt never registered, so it must not spam extra wakeups.
            val wakesBeforeFail = wakeups
            attempt.disconnectSip("registration failed")
            assertNull(supervisor.current)
            assertEquals(wakesBeforeFail, wakeups)
        }

        // Next retry succeeds after the 60 s cap and Link confirms admission -> backoff resets to 10 s.
        now += 60_000L
        val recovered = bringUpCalls()
        assertTrue(recovered.sipRegistered())
        assertEquals(Routes(true, true), gateway.routes())

        // Subsequent single drop starts back at 10 s (not 60 s).
        recovered.disconnectSip("disconnected")
        assertNull(supervisor.current)
        now += 9_999L
        pollAndUpdate()
        assertNull(supervisor.current)
        now += 1L
        pollAndUpdate()
        assertNotNull(supervisor.current)
    }

    @Test fun silentSipGrantExpiryAfterSleepRecoversWhileIdleWithoutThirtySecondStall() {
        val rt = bringUpCalls()

        // Pixel sleeps past the 300 s SIP registration lifetime; no callback fired.
        now += REGISTER_SECONDS * 1_000L + 1_000L
        assertFalse(rt.sipRegistered())

        // The very first poll after wakeup detects the expired grant while idle and recycles it.
        val afterSleep = pollAndUpdate()
        assertFalse(afterSleep.eligible.calls)
        assertTrue(rt.stopped)
        assertNull(supervisor.current)

        // Bounded backoff (10 s) then starts a fresh runtime and restores calling.
        now += 9_999L
        pollAndUpdate()
        assertNull(supervisor.current)
        now += 1L
        val recovered = bringUpCalls()
        assertNotSame(rt, recovered)
        assertTrue(recovered.sipRegistered())
    }

    @Test fun wifiReturnRestartsCappedVoiceBackoffWhileKeepingSubsequentFailuresBounded() {
        val first = bringUpCalls()
        first.disconnectSip()

        // Reach the 60 s backoff cap across repeated failures.
        for (delaySeconds in listOf(10, 20, 40, 60)) {
            now += delaySeconds * 1_000L
            pollAndUpdate()
            val attempt = checkNotNull(supervisor.current)
            pollAndUpdate()
            attempt.disconnectSip("registration failed")
        }
        // Currently waiting 60 s until the next start.
        now += 5_000L
        pollAndUpdate()
        assertNull(supervisor.current)

        // Wi-Fi drops and then returns cleanly: backoff restarts immediately.
        wifi = false
        gateway.disconnect()
        supervisor.update(null, gateway, forceStop = false)
        wifi = true
        gateway.resetBackoff()
        supervisor.onLocalNetworkRestored()

        pollAndUpdate()
        val restarted = checkNotNull(supervisor.current)
        pollAndUpdate()
        assertTrue(restarted.sipStartedFlag)

        // If SIP still fails on the returned Wi-Fi, retries stay bounded starting at 10 s -> 20 s.
        restarted.disconnectSip("registration failed")
        assertNull(supervisor.current)
        now += 9_999L
        pollAndUpdate()
        assertNull(supervisor.current)
        now += 1L
        pollAndUpdate()
        val secondAttempt = checkNotNull(supervisor.current)
        pollAndUpdate()
        secondAttempt.disconnectSip("registration failed")
        now += 19_999L
        pollAndUpdate()
        assertNull(supervisor.current)
        now += 1L
        pollAndUpdate()
        assertNotNull(supervisor.current)
    }

    @Test fun activeCallIsPreservedAcrossSipDropTransientOutageAndWifiReturnThenRecoversOnIdle() {
        val rt = bringUpCalls()

        // Establish a real bridged call between cellular and SIP.
        val incoming = rt.sip.incoming("link", "1233")
        rt.bridge.drain()
        val mobileLeg = rt.cell.dialed.single()
        mobileLeg.remoteAnswered()
        rt.bridge.drain()
        assertEquals(LegState.CONNECTED, mobileLeg.state)
        assertEquals(LegState.CONNECTED, incoming.state)
        assertTrue(supervisor.inCall())

        // 1. SIP registration drops mid-call: active call MUST stay connected; second call gets BUSY.
        rt.disconnectSip("disconnected")
        assertFalse(rt.stopped)
        assertSame(rt, supervisor.current)
        assertEquals(LegState.CONNECTED, mobileLeg.state)
        assertEquals(LegState.CONNECTED, incoming.state)
        assertTrue(rt.cellReady)
        val secondCall = FakeLeg("sip", LegDirection.INBOUND, Party(null), "1233")
        checkNotNull(rt.sip.handler).onIncomingCall(secondCall)
        rt.bridge.drain()
        assertEquals(LegState.ENDED, secondCall.state)
        assertEquals(HangupCause.BUSY, secondCall.endCause)

        // 2. Transient WAN/Link poll failure mid-call: active call MUST stay connected.
        link = false
        pollAndUpdate(forceStop = false)
        assertFalse(rt.stopped)
        assertSame(rt, supervisor.current)
        assertEquals(LegState.CONNECTED, mobileLeg.state)
        assertEquals(LegState.CONNECTED, incoming.state)

        // 3. Wi-Fi drops and returns mid-call: active call MUST stay connected, recovery waits for idle.
        wifi = false
        gateway.disconnect()
        supervisor.update(null, gateway, forceStop = false)
        assertFalse(rt.stopped)
        assertEquals(LegState.CONNECTED, mobileLeg.state)

        wifi = true
        link = true
        gateway.resetBackoff()
        supervisor.onLocalNetworkRestored()
        pollAndUpdate()
        assertFalse(rt.stopped)
        assertSame(rt, supervisor.current)
        assertEquals(LegState.CONNECTED, mobileLeg.state)

        // 4. Active call ends cleanly -> idle recovery runs immediately and restores calling.
        val wakesBeforeEnd = wakeups
        mobileLeg.hangup(HangupCause.NORMAL)
        rt.bridge.drain()
        assertFalse(supervisor.inCall())
        supervisor.onCallEnded(rt)
        assertTrue(rt.stopped)
        assertNull(supervisor.current)
        assertEquals(wakesBeforeEnd + 1, wakeups)

        val recovered = bringUpCalls()
        assertNotSame(rt, recovered)
        assertTrue(recovered.sipRegistered())
    }

    @Test fun activeCallPreservesSipDropRecoveryWithBoundedBackoffWhenIdleWithoutWifiChange() {
        val rt = bringUpCalls()
        val incoming = rt.sip.incoming("link", "1233")
        rt.bridge.drain()
        val mobileLeg = rt.cell.dialed.single()
        mobileLeg.remoteAnswered()
        rt.bridge.drain()

        // SIP drops mid-call on the same Wi-Fi (no network return event).
        rt.disconnectSip("registration failed")
        assertFalse(rt.stopped)
        assertEquals(LegState.CONNECTED, mobileLeg.state)

        // Call finishes cleanly: recovery stops the stale runtime and respects 10 s bounded backoff.
        mobileLeg.hangup(HangupCause.NORMAL)
        rt.bridge.drain()
        supervisor.onCallEnded(rt)
        assertTrue(rt.stopped)
        assertNull(supervisor.current)

        now += 9_999L
        pollAndUpdate()
        assertNull(supervisor.current)
        now += 1L
        val recovered = bringUpCalls()
        assertTrue(recovered.sipRegistered())
    }

    @Test fun activeCallSurvivesCredentialRotationUntilIdleThenSwitchesToNewProfile() {
        val rt = bringUpCalls()
        val incoming = rt.sip.incoming("link", "1233")
        rt.bridge.drain()
        val mobileLeg = rt.cell.dialed.single()
        mobileLeg.remoteAnswered()
        rt.bridge.drain()

        // Link rotates the SIP account mid-call: never move an active call between accounts.
        activeProfile = profileB
        pollAndUpdate()
        assertFalse(rt.stopped)
        assertSame(rt, supervisor.current)
        assertEquals(profileA.account, rt.session.profile.account)
        assertEquals(LegState.CONNECTED, mobileLeg.state)

        // Call ends -> switches cleanly to the rotated profile.
        mobileLeg.hangup(HangupCause.NORMAL)
        rt.bridge.drain()
        supervisor.onCallEnded(rt)
        assertTrue(rt.stopped)
        assertNull(supervisor.current)

        val next = bringUpCalls()
        assertEquals(profileB.account, next.session.profile.account)
    }

    @Test fun forceStopForManualStopOrRevocationTearsDownImmediatelyEvenDuringActiveCall() {
        val rt = bringUpCalls()
        val incoming = rt.sip.incoming("link", "1233")
        rt.bridge.drain()
        val mobileLeg = rt.cell.dialed.single()
        mobileLeg.remoteAnswered()
        rt.bridge.drain()
        assertTrue(supervisor.inCall())

        // Explicit manual stop / revocation / disabled route must tear down immediately.
        supervisor.update(null, gateway, forceStop = true)
        assertTrue(rt.stopped)
        assertNull(supervisor.current)
        assertEquals(LegState.ENDED, mobileLeg.state)
        assertEquals(LegState.ENDED, incoming.state)
    }

    @Test fun beforeFirstUnlockCallingRecoversAcrossDropsWithoutOpeningEncryptedSmsJournal() {
        unlocked = false
        val rt = bringUpCalls()
        assertEquals(Routes(true, false), gateway.routes())
        assertEquals(SmsOutcome.skipped, gateway.exchangeSms(SmsJournal(texts), object : NativeSms {
            override fun divide(subscription: Int, text: String) = listOf(text)
            override fun submit(subscription: Int, recipient: String, parts: List<String>,
                callbacks: List<PartCallbacks>, authorized: () -> Boolean) = error("must not submit")
        }))
        assertEquals(0, texts.reads)

        // SIP drops before first unlock: calling recovers with bounded backoff; SMS journal stays shut.
        rt.disconnectSip("disconnected")
        assertNull(supervisor.current)
        now += 10_000L
        val recovered = bringUpCalls()
        assertTrue(recovered.sipRegistered())
        assertEquals(Routes(true, false), gateway.routes())
        assertEquals(0, texts.reads)
    }
}
