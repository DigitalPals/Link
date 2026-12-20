// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import io.github.sparkcyf.voicesipagent.gateway.CallBridge
import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.DigitalPort
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.Party
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import nl.digitalpals.link.gateway.DigitalPolicy
import nl.digitalpals.link.gateway.contract.DigitalAudio
import nl.digitalpals.link.gateway.contract.INCOMING_TARGET
import nl.digitalpals.link.gateway.contract.REPORT_MILLIS
import nl.digitalpals.link.gateway.digitalBridge
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*

/**
 * Offline simulations of incoming cellular calls across deep sleep, authorization boundary expiry,
 * manual decline, and normal routing with a real [CellularEndpoint], [CellularLeg] and [CallBridge].
 */
class IncomingCallHandoffTest {
    private val mainTasks = ConcurrentLinkedQueue<Runnable>()
    private val delayedTasks = ConcurrentLinkedQueue<Runnable>()
    private val audioTasks = ConcurrentLinkedQueue<Runnable>()
    private val callbacks = mutableMapOf<Call, MutableList<Call.Callback>>()
    private val main = mock(Handler::class.java)
    private val context = mock(Context::class.java)
    private val telecom = mock(TelecomManager::class.java)
    private val service = mock(GatewayInCallService::class.java)
    private val simAccount = mock(PhoneAccountHandle::class.java)
    private val sims = object : SimSlots {
        override fun active() = listOf(SimSlot(0, SUBSCRIPTION_ID, "Selected", simAccount))
        override fun slotOf(account: PhoneAccountHandle?) = if (account == simAccount) 0 else null
        override fun defaultAccount() = simAccount
    }

    @Volatile private var elapsedMs = 0L
    @Volatile private var ackAtMs = 0L
    @Volatile private var sipGrantAtMs = 0L
    @Volatile private var sipGrantMs = 300_000L
    @Volatile private var callsAccepted = true
    @Volatile private var online = true
    @Volatile private var helperAlive = true
    @Volatile private var onAdmittedCheck: (() -> Unit)? = null
    private var openCount = 0
    private var opened: TestAudioHandle? = null

    private lateinit var endpoint: CellularEndpoint
    private lateinit var sip: FakeSipEndpoint
    private lateinit var bridge: CallBridge
    private val lastClaimedLeg = AtomicReference<CellularLeg?>()

    private class TestDigitalPort(override val isClockSource: Boolean) : DigitalPort {
        override val format = DigitalAudio.format
        @Volatile var clock: FrameClockListener? = null
        private var frames = 0L
        override fun played() = frames
        override fun setClockListener(listener: FrameClockListener?) { clock = listener }
        override fun readFrame() = ShortArray(320)
        override fun capture() = readFrame()
        override fun writeFrame(frame: ShortArray) { frames++ }
    }

    private class TestAudioHandle : CallAudioHandle {
        override val port = TestDigitalPort(isClockSource = true)
        var closes = 0
        override fun close() { closes++ }
    }

    private class FakeSipLeg(
        id: String,
        direction: LegDirection,
        remote: Party,
        target: String?,
    ) : AbstractCallLeg(id, "sip", direction, remote, target, null) {
        val hangupCauses = CopyOnWriteArrayList<HangupCause>()
        val endedLatch = CountDownLatch(1)
        @Volatile var callId: String? = null
        override val sipCallId: String? get() = callId

        override fun ring() { transition(LegState.RINGING) }
        override fun answer() { transition(LegState.CONNECTED) }
        override fun hangup(cause: HangupCause) {
            hangupCauses += cause
            transition(LegState.ENDED, cause)
            endedLatch.countDown()
        }
        override fun sendDtmf(digit: Char, durationMs: Int) = Unit

        fun remoteAnswered() { transition(LegState.CONNECTED) }
        fun remoteEnded(cause: HangupCause) {
            transition(LegState.ENDED, cause)
            endedLatch.countDown()
        }
        fun mediaUp(port: TestDigitalPort) = publishMedia(port)
    }

    private class FakeSipEndpoint : CallEndpoint {
        override val name = "sip"
        override val status = EndpointStatus(true, "registered")
        val dialed = CopyOnWriteArrayList<FakeSipLeg>()
        @Volatile var onDial: ((FakeSipLeg) -> Unit)? = null
        @Volatile var dialLatch = CountDownLatch(1)
        private var ids = 1

        override fun setIncomingCallHandler(handler: IncomingCallHandler?) = Unit
        override fun addStatusListener(listener: EndpointStatusListener) = Unit
        override fun removeStatusListener(listener: EndpointStatusListener) = Unit
        override fun dial(target: String, caller: Party, line: Int?): CallLeg {
            val leg = FakeSipLeg("s${ids++}", LegDirection.OUTBOUND, caller, target)
            dialed += leg
            onDial?.invoke(leg)
            dialLatch.countDown()
            return leg
        }
    }

    private fun reportFresh() = callsAccepted && online && (elapsedMs - ackAtMs) in 0 until REPORT_MILLIS
    private fun sipRegistered() = (elapsedMs - sipGrantAtMs) in 0 until sipGrantMs
    private fun admittedNow(): Boolean {
        val ok = reportFresh() && sipRegistered() && helperAlive
        onAdmittedCheck?.invoke()
        return ok
    }

    private fun refreshAuthorization() {
        ackAtMs = elapsedMs
        sipGrantAtMs = elapsedMs
        callsAccepted = true
        online = true
        helperAlive = true
    }

    @Before fun setup() {
        doAnswer { mainTasks.add(it.getArgument(0)); true }.`when`(main).post(any(Runnable::class.java))
        doAnswer { delayedTasks.add(it.getArgument(0)); true }.`when`(main).postDelayed(any(Runnable::class.java), anyLong())
        doAnswer { delayedTasks.add(it.getArgument(0)); true }.`when`(main)
            .postDelayed(any(Runnable::class.java), any(), anyLong())
        doReturn(context).`when`(context).applicationContext
        doReturn(PackageManager.PERMISSION_GRANTED).`when`(context).checkSelfPermission(Manifest.permission.CALL_PHONE)
        doReturn(telecom).`when`(context).getSystemService(TelecomManager::class.java)
        doReturn(mock(TelephonyManager::class.java)).`when`(context).getSystemService(TelephonyManager::class.java)
        val account = mock(PhoneAccount::class.java)
        doReturn(true).`when`(account).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(account).`when`(telecom).getPhoneAccount(any(PhoneAccountHandle::class.java))
        doReturn(false).`when`(service).microphoneMuted
        CellularEndpoint.attachService(service)
        startStack()
    }

    private fun startStack(admitted: () -> Boolean = ::admittedNow) {
        if (::bridge.isInitialized) bridge.stop()
        if (::endpoint.isInitialized) {
            endpoint.close()
            drainMain()
        }
        lastClaimedLeg.set(null)
        sip = FakeSipEndpoint()
        endpoint = CellularEndpoint(
            context = context,
            audioOpener = CallAudioOpener {
                openCount++
                TestAudioHandle().also { opened = it }
            },
            logger = {},
            main = main,
            audioExecutor = Executor { audioTasks += it },
            sims = sims,
            subscription = SUBSCRIPTION_ID,
            admitted = admitted,
        )
        endpoint.setReadiness(true, "calling")
        bridge = digitalBridge(endpoint, sip, DigitalPolicy({ reportFresh() && sipRegistered() && helperAlive }, { elapsedMs }))
        bridge.start()
        // Intercept the bridge's registered incoming handler to observe any claimed CellularLeg.
        val bridgeHandlerField = CellularEndpoint::class.java.getDeclaredField("handler").apply { isAccessible = true }
        val bridgeHandler = checkNotNull(bridgeHandlerField.get(endpoint) as IncomingCallHandler?)
        endpoint.setIncomingCallHandler { leg ->
            lastClaimedLeg.set(leg as CellularLeg)
            bridgeHandler.onIncomingCall(leg)
        }
    }

    @After fun teardown() {
        bridge.stop()
        endpoint.close()
        drainMain()
        while (audioTasks.isNotEmpty()) { audioTasks.poll()?.run(); drainMain() }
        while (delayedTasks.isNotEmpty()) { delayedTasks.poll()?.run(); drainMain() }
        CellularEndpoint.detachService(service)
    }

    @Suppress("DEPRECATION")
    private fun incomingCall(number: String = "+31612345678"): Call {
        val c = mock(Call::class.java)
        val details = mock(Call.Details::class.java)
        val uri = mock(Uri::class.java)
        doReturn(Call.STATE_RINGING).`when`(c).state
        doReturn(details).`when`(c).details
        doReturn(Call.Details.DIRECTION_INCOMING).`when`(details).callDirection
        doReturn(CREATED_AT).`when`(details).creationTimeMillis
        doReturn(simAccount).`when`(details).accountHandle
        doReturn(TelecomManager.PRESENTATION_ALLOWED).`when`(details).handlePresentation
        doReturn(number).`when`(uri).schemeSpecificPart
        doReturn(uri).`when`(details).handle
        callbacks[c] = mutableListOf()
        doAnswer { callbacks.getValue(c).add(it.getArgument(0)); null }.`when`(c)
            .registerCallback(any(Call.Callback::class.java), eq(main))
        doAnswer { callbacks.getValue(c).remove(it.getArgument<Call.Callback>(0)); null }.`when`(c)
            .unregisterCallback(any(Call.Callback::class.java))
        return c
    }

    @Suppress("DEPRECATION")
    private fun state(c: Call, value: Int) {
        doReturn(value).`when`(c).state
        callbacks.getValue(c).toList().forEach { it.onStateChanged(c, value) }
    }

    private fun drainMain() {
        while (true) {
            val task = mainTasks.poll() ?: break
            task.run()
        }
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            drainMain()
            if (System.nanoTime() >= deadline) fail("Timed out waiting for: $description")
            Thread.yield()
        }
        drainMain()
    }

    private fun assertUntouched(c: Call) {
        verify(c, never()).answer(anyInt())
        verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
        verify(c, never()).disconnect()
        verify(service, never()).setMuted(anyBoolean())
        assertEquals(0, openCount)
    }

    // ------------------------------------------------------------ Deep sleep

    @Test fun deepSleepStaleReadinessLeavesIncomingCallRingingWithoutOwnership() {
        assertTrue("precondition: readiness is stale true from before sleep", endpoint.status.ready)

        // Simulate 2 minutes of deep sleep: monotonic clock advances past REPORT_MILLIS,
        // while Handler-based polling has not run to flip status.ready to false.
        elapsedMs += 120_000L
        assertFalse(reportFresh())
        assertTrue(endpoint.status.ready)

        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        drainMain()

        assertNull("must not claim ownership after deep sleep", lastClaimedLeg.get())
        assertTrue(sip.dialed.isEmpty())
        assertNull(bridge.session)
        assertTrue("unowned ringing call remains observed as foreign", endpoint.hasCalls)
        assertFalse("authorization must never be extended", reportFresh())
        assertUntouched(call)

        // User answers on the Pixel handset while Link wakes up and re-authorizes.
        state(call, Call.STATE_ACTIVE)
        drainMain()
        refreshAuthorization()
        val outboundDuringUserCall = endpoint.dial("1233", Party(null))
        drainMain()
        assertEquals(HangupCause.BUSY, outboundDuringUserCall.endCause)
        verify(telecom, never()).placeCall(any(Uri::class.java), any(Bundle::class.java))
        assertUntouched(call)

        // Once the handset call finishes, fresh authorization routes the next incoming call normally.
        state(call, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, call)
        assertFalse(endpoint.hasCalls)

        val next = incomingCall()
        endpoint.onCallAdded(service, next)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        assertNotNull(lastClaimedLeg.get())
        assertEquals(INCOMING_TARGET, sip.dialed.single().target)
    }

    @Test fun deepSleepExpiredSipGrantLeavesIncomingCallRingingBeforeReportExpires() {
        sipGrantMs = 15_000L
        elapsedMs = 20_000L // Within REPORT_MILLIS (30s), but SIP grant expired during sleep.
        assertTrue(reportFresh())
        assertFalse(sipRegistered())

        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        drainMain()

        assertNull(lastClaimedLeg.get())
        assertTrue(sip.dialed.isEmpty())
        assertTrue(endpoint.hasCalls)
        assertUntouched(call)
    }

    @Test fun throwingAdmittedCheckFailsClosedAndKeepsIncomingCallRinging() {
        startStack(admitted = { error("binder died") })

        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        drainMain()

        assertNull(lastClaimedLeg.get())
        assertTrue(sip.dialed.isEmpty())
        assertTrue(endpoint.hasCalls)
        assertUntouched(call)
    }

    // ------------------------------------------------------------ Boundary expiry

    @Test fun exactReportMillisBoundaryAtArrivalLeavesIncomingCallRinging() {
        elapsedMs = REPORT_MILLIS
        assertFalse(reportFresh())

        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        drainMain()

        assertNull(lastClaimedLeg.get())
        assertTrue(sip.dialed.isEmpty())
        assertTrue(endpoint.hasCalls)
        assertFalse(reportFresh())
        assertUntouched(call)
    }

    @Test fun boundaryExpiryBeforeBridgeInboundReleasesRingingCallWithoutRejecting() {
        // Authorization is fresh at onCallAdded (REPORT_MILLIS - 1), then expires 1 ms later
        // before CallBridge.onInbound checks DigitalPolicy.ready().
        elapsedMs = REPORT_MILLIS - 1
        onAdmittedCheck = { elapsedMs = REPORT_MILLIS }

        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        val leg = checkNotNull(lastClaimedLeg.get())
        waitFor("leg ended without rejection") { leg.state == LegState.ENDED }

        assertEquals(HangupCause.UNAVAILABLE, leg.endCause)
        assertFalse(endpoint.owns(leg))
        assertTrue("call remains observed while still ringing on handset", endpoint.hasCalls)
        assertTrue(sip.dialed.isEmpty())
        assertNull(bridge.session)
        assertFalse(reportFresh())
        assertUntouched(call)
    }

    @Test fun boundaryExpiryBeforeBridgeAnswerReleasesRingingCallWithoutRejecting() {
        elapsedMs = REPORT_MILLIS - 1
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val leg = checkNotNull(lastClaimedLeg.get())
        val sipLeg = sip.dialed.single()

        // Authorization expires while ringing, before the Link device answers.
        elapsedMs = REPORT_MILLIS
        sipLeg.remoteAnswered()
        waitFor("leg and bridge released on expiry before answer") {
            leg.state == LegState.ENDED && sipLeg.state == LegState.ENDED && bridge.session == null
        }

        assertEquals(HangupCause.UNAVAILABLE, leg.endCause)
        assertFalse(endpoint.owns(leg))
        assertTrue(endpoint.hasCalls)
        assertFalse(reportFresh())
        assertUntouched(call)
    }

    @Test fun boundaryExpiryBeforeMainThreadAnswerReleasesRingingCallWithoutRejecting() {
        elapsedMs = REPORT_MILLIS - 1
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val leg = checkNotNull(lastClaimedLeg.get())
        val sipLeg = sip.dialed.single()

        // Bridge sees fresh authorization and queues leg.answer() onto main.
        sipLeg.remoteAnswered()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (mainTasks.isEmpty()) {
            if (System.nanoTime() >= deadline) fail("Timed out waiting for leg.answer() task on main")
            Thread.yield()
        }

        // Authorization expires right before the queued main-thread answer executes.
        elapsedMs = REPORT_MILLIS
        drainMain()
        waitFor("SIP leg torn down after cellular release") {
            leg.state == LegState.ENDED && sipLeg.state == LegState.ENDED && bridge.session == null
        }

        assertEquals(HangupCause.UNAVAILABLE, leg.endCause)
        assertFalse(endpoint.owns(leg))
        assertTrue(endpoint.hasCalls)
        assertFalse(reportFresh())
        assertUntouched(call)
    }

    @Test fun nonDeclineHandoffFailuresAndShutdownKeepIncomingCallRinging() {
        val nonDeclineCauses = listOf(
            HangupCause.UNAVAILABLE,
            HangupCause.NETWORK_ERROR,
            HangupCause.INTERNAL_ERROR,
            HangupCause.NO_ANSWER,
            HangupCause.FORBIDDEN,
            HangupCause.NOT_FOUND,
            HangupCause.NORMAL,
        )
        for (cause in nonDeclineCauses) {
            refreshAuthorization()
            sip.dialLatch = CountDownLatch(1)
            val call = incomingCall()
            endpoint.onCallAdded(service, call)
            assertTrue("dial for $cause", sip.dialLatch.await(5, TimeUnit.SECONDS))
            val leg = checkNotNull(lastClaimedLeg.get())
            val sipLeg = sip.dialed.last()

            sipLeg.remoteEnded(cause)
            waitFor("release on $cause") { leg.state == LegState.ENDED && bridge.session == null }

            assertEquals("cause preserved for $cause", cause, leg.endCause)
            assertFalse("ownership released for $cause", endpoint.owns(leg))
            assertUntouched(call)

            state(call, Call.STATE_DISCONNECTED)
            endpoint.onCallRemoved(service, call)
            assertFalse(endpoint.hasCalls)
        }

        // Readiness drop while ringing also releases without rejecting.
        refreshAuthorization()
        sip.dialLatch = CountDownLatch(1)
        val readinessCall = incomingCall()
        endpoint.onCallAdded(service, readinessCall)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val readinessLeg = checkNotNull(lastClaimedLeg.get())
        val readinessSip = sip.dialed.last()

        endpoint.setReadiness(false, "helper unavailable")
        waitFor("readiness drop release") {
            readinessLeg.state == LegState.ENDED && readinessSip.state == LegState.ENDED && bridge.session == null
        }
        assertUntouched(readinessCall)
        state(readinessCall, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, readinessCall)
        endpoint.setReadiness(true, "calling")

        // Bridge stop + endpoint close (e.g. Wi-Fi loss or manual stop) while ringing never rejects.
        refreshAuthorization()
        sip.dialLatch = CountDownLatch(1)
        val stopCall = incomingCall()
        endpoint.onCallAdded(service, stopCall)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val stopLeg = checkNotNull(lastClaimedLeg.get())
        val stopSip = sip.dialed.last()

        bridge.stop()
        endpoint.close()
        waitFor("stop release") { stopLeg.state == LegState.ENDED && stopSip.state == LegState.ENDED }
        assertUntouched(stopCall)
    }

    @Test fun failureAfterTelecomAnswerWasRequestedDisconnectsCall() {
        elapsedMs = REPORT_MILLIS - 1
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val leg = checkNotNull(lastClaimedLeg.get())
        val sipLeg = sip.dialed.single()

        // Telecom.answer() actually executes while authorization is still valid.
        sipLeg.remoteAnswered()
        waitFor("answer sent to Telecom") {
            runCatching { verify(call).answer(VideoProfile.STATE_AUDIO_ONLY); true }.getOrDefault(false)
        }

        // Now authorization expires and SIP drops before STATE_ACTIVE arrives:
        // we already asked Telecom to answer, so leaving the call unrejected would abandon it.
        elapsedMs = REPORT_MILLIS
        sipLeg.remoteEnded(HangupCause.NETWORK_ERROR)
        waitFor("disconnect sent after answer requested") {
            runCatching { verify(call).reject(false, null); true }.getOrDefault(false)
        }
        state(call, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, call)
        waitFor("session cleared") { leg.state == LegState.ENDED && bridge.session == null }
    }

    // ------------------------------------------------------------ Manual decline

    @Test fun manualDeclineBusyAndRejectedStillRejectRingingCellularCall() {
        for (declineCause in listOf(HangupCause.BUSY, HangupCause.REJECTED)) {
            refreshAuthorization()
            sip.dialLatch = CountDownLatch(1)
            val call = incomingCall()
            endpoint.onCallAdded(service, call)
            assertTrue("dial for $declineCause", sip.dialLatch.await(5, TimeUnit.SECONDS))
            val leg = checkNotNull(lastClaimedLeg.get())
            val sipLeg = sip.dialed.last()

            sipLeg.remoteEnded(declineCause)
            waitFor("cellular reject for $declineCause") {
                runCatching { verify(call).reject(false, null); true }.getOrDefault(false)
            }
            verify(call, never()).answer(anyInt())
            verify(service, never()).setMuted(anyBoolean())

            state(call, Call.STATE_DISCONNECTED)
            endpoint.onCallRemoved(service, call)
            waitFor("session cleared for $declineCause") { leg.state == LegState.ENDED && bridge.session == null }
            assertEquals(declineCause, leg.endCause)
            assertFalse(endpoint.hasCalls)
        }
    }

    @Test fun localHandsetAnswerRacingManualDeclineDoesNotDisconnectUserCall() {
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val leg = checkNotNull(lastClaimedLeg.get())
        val sipLeg = sip.dialed.single()

        // Manual decline posts hangup(BUSY) onto main, but the user answers on the Pixel first.
        sipLeg.remoteEnded(HangupCause.BUSY)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (mainTasks.isEmpty()) {
            if (System.nanoTime() >= deadline) fail("Timed out waiting for hangup(BUSY) on main")
            Thread.yield()
        }
        state(call, Call.STATE_ACTIVE)
        drainMain()
        waitFor("session cleared after local answer") { leg.state == LegState.ENDED && bridge.session == null }

        assertEquals(HangupCause.CANCELLED, leg.endCause)
        assertFalse(endpoint.owns(leg))
        assertTrue(endpoint.hasCalls)
        assertUntouched(call)
    }

    // ------------------------------------------------------------ Normal routing & active calls

    /**
     * A suspected spam label names the one ringing call this Gateway took over, by the Call-ID of the
     * INVITE the bridge sent for it (gateway contract README, "Suspected spam").
     */
    @Test fun theRingingCallIsNamedByItsInvitesCallId() {
        elapsedMs = 5_000L
        assertNull(endpoint.ringingInbound())
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        val leg = checkNotNull(lastClaimedLeg.get())
        assertSame(leg, endpoint.ringingInbound()?.leg)
        // When it started ringing, as Telecom says: a notification posted before belongs to another ring.
        assertEquals(CREATED_AT, endpoint.ringingInbound()?.sinceMillis)
        // On the Pixel while it rings, so a label may be tried again.
        assertTrue(endpoint.onPixel(leg))
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val sipLeg = sip.dialed.single()
        // Until the INVITE exists there is no Call-ID to name.
        waitFor("session") { bridge.session?.outbound === sipLeg }
        assertNull(bridge.sipCallId(leg))
        sipLeg.callId = CALL_ID
        assertEquals(CALL_ID, bridge.sipCallId(leg))
        // Never another leg's.
        assertNull(bridge.sipCallId(sipLeg))

        // A second incoming call ringing beside it: no single call to name. Nor once it has gone: its
        // notification, perhaps labelled, may still be on show. That ring never gets a label.
        val waiting = incomingCall("+31687654321")
        endpoint.onCallAdded(service, waiting)
        verify(waiting).reject(false, null)
        assertNull(endpoint.ringingInbound())
        state(waiting, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, waiting)
        assertNull(endpoint.ringingInbound())
        assertTrue(endpoint.onPixel(leg))

        // Answered, it no longer rings.
        sipLeg.remoteAnswered()
        waitFor("cellular answer sent") {
            runCatching { verify(call).answer(VideoProfile.STATE_AUDIO_ONLY); true }.getOrDefault(false)
        }
        state(call, Call.STATE_ACTIVE)
        assertNull(endpoint.ringingInbound())
        assertTrue(endpoint.onPixel(leg))
        assertFalse(endpoint.onPixel(sipLeg))
        sipLeg.remoteEnded(HangupCause.NORMAL)
        waitFor("active call disconnected") {
            runCatching { verify(call).disconnect(); true }.getOrDefault(false)
        }
        state(call, Call.STATE_DISCONNECTED)
        assertFalse(endpoint.onPixel(leg))
        endpoint.onCallRemoved(service, call)
        waitFor("session ended") { bridge.session == null }
        // Kept for the leg after the session: Link keeps a refused call too, and a late look finds it.
        assertEquals(CALL_ID, bridge.sipCallId(leg))
        assertFalse(endpoint.onPixel(leg))
    }

    /** A ringing call left to the phone app is not this Gateway's: it names nothing. */
    @Test fun aCallLeftToThePhoneAppIsNeverNamed() {
        startStack(admitted = { false })
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        drainMain()
        assertNull(lastClaimedLeg.get())
        assertNull(endpoint.ringingInbound())
    }

    @Test fun normalRoutingAnswersBridgesAudioAndPreservesActiveCallPastExpiry() {
        elapsedMs = 5_000L
        val call = incomingCall()
        endpoint.onCallAdded(service, call)
        assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
        val leg = checkNotNull(lastClaimedLeg.get())
        val sipLeg = sip.dialed.single()
        assertEquals(INCOMING_TARGET, sipLeg.target)

        // Link answers while authorization is fresh.
        sipLeg.remoteAnswered()
        waitFor("cellular answer sent") {
            runCatching { verify(call).answer(VideoProfile.STATE_AUDIO_ONLY); true }.getOrDefault(false)
        }
        verify(call, never()).reject(anyBoolean(), nullable(String::class.java))

        // Cellular call becomes active, microphone mutes, digital audio bridges.
        state(call, Call.STATE_ACTIVE)
        assertEquals(1, audioTasks.size)
        audioTasks.poll()!!.run()
        drainMain()
        sipLeg.mediaUp(TestDigitalPort(isClockSource = false))
        waitFor("media bridged") { bridge.session?.media != null }
        opened!!.port.clock!!.onFrame()

        verify(service).setMuted(true)
        assertEquals(1, openCount)
        assertEquals(LegState.CONNECTED, leg.state)

        // Authorization expires mid-call: active call must stay up and waiting calls still get busy.
        elapsedMs += REPORT_MILLIS
        assertFalse(reportFresh())
        assertEquals(LegState.CONNECTED, leg.state)
        assertEquals(0, opened!!.closes)
        verify(call, never()).disconnect()

        val waiting = incomingCall("+31687654321")
        endpoint.onCallAdded(service, waiting)
        verify(waiting).reject(false, null)
        state(waiting, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, waiting)
        assertEquals(LegState.CONNECTED, leg.state)
        assertEquals(0, opened!!.closes)

        // Normal end of call disconnects Telecom and restores mute after STATE_DISCONNECTED.
        sipLeg.remoteEnded(HangupCause.NORMAL)
        waitFor("active call disconnected") {
            runCatching { verify(call).disconnect(); true }.getOrDefault(false)
        }
        verify(service, never()).setMuted(false)
        state(call, Call.STATE_DISCONNECTED)
        verify(service).setMuted(false)
        endpoint.onCallRemoved(service, call)
        waitFor("session ended cleanly") { leg.state == LegState.ENDED && bridge.session == null }
        assertEquals(1, opened!!.closes)
        assertFalse(endpoint.hasCalls)
    }

    private companion object {
        const val SUBSCRIPTION_ID = 7
        const val CALL_ID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
        const val CREATED_AT = 1_765_800_000_000L
    }
}
