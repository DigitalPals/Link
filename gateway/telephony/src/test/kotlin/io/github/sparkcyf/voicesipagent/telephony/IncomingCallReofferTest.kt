// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import io.github.sparkcyf.voicesipagent.gateway.CallBridge
import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.Party
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import nl.digitalpals.link.gateway.DigitalPolicy
import nl.digitalpals.link.gateway.IncomingCalls
import nl.digitalpals.link.gateway.Unforwarded
import nl.digitalpals.link.gateway.callNote
import nl.digitalpals.link.gateway.contract.INCOMING_TARGET
import nl.digitalpals.link.gateway.contract.MissedEnd
import nl.digitalpals.link.gateway.digitalBridge
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*

/**
 * An incoming call on the paired SIM that arrives while calling isn't ready, or that the bridge refuses
 * before it dials Link, is offered again while it still rings untouched, within its window and attempts;
 * and every call Link never took is told with fixed words. The 15 Dec 2026 missed call, and its fences.
 */
class IncomingCallReofferTest {
    private val mainTasks = ArrayDeque<Runnable>()
    private val delayedTasks = ArrayDeque<Runnable>()
    private val audioTasks = ArrayDeque<Runnable>()
    private val callbacks = mutableMapOf<Call, MutableList<Call.Callback>>()
    private val main = mock(Handler::class.java)
    private val context = mock(Context::class.java)
    private val telecom = mock(TelecomManager::class.java)
    private val telephony = mock(TelephonyManager::class.java)
    private val service = mock(GatewayInCallService::class.java)
    private val selected = mock(PhoneAccountHandle::class.java)
    private val other = mock(PhoneAccountHandle::class.java)
    /** False: Telecom hasn't registered the paired SIM's account yet. */
    private var simResolved = true
    /** False: Android lists no SIM at all for a moment, as in a radio restart. */
    private var simsListed = true
    private val sims = object : SimSlots {
        override fun active() = if (!simsListed) emptyList() else listOf(
            SimSlot(0, SUBSCRIPTION, "Selected", selected.takeIf { simResolved }), SimSlot(1, 8, "Other", other))
        override fun slotOf(account: PhoneAccountHandle?) = when (account) { selected -> 0; other -> 1; else -> null }
        override fun defaultAccount() = selected
    }
    /** What Telecom lists now. */
    private val live = mutableListOf<Call>()
    private val savedClock = CellularEndpoint.clock

    @Volatile private var elapsedMs = 1_000_000L
    private var admitted = false
    private var admittedAsked = 0
    private var admissible = false
    private var admissibleAsked = 0
    @Volatile private var bridgeReady = true
    /** The bridge's free-form log, on its own thread. */
    @Volatile private var bridgeLog: (String) -> Unit = {}
    /** Runs as the bridge checks it can call, on its own thread. */
    @Volatile private var bridgeChecking: () -> Unit = {}
    private var inboundExcluded = emptySet<Int>()
    private var opened = 0

    private val notes = CopyOnWriteArrayList<String>()
    private val unforwarded = CopyOnWriteArrayList<String>()
    private var waits = 0
    private val sink = object : IncomingCalls {
        override fun note(line: String) { notes += line }
        override fun unforwarded(end: MissedEnd, reason: Unforwarded, ringMs: Long, endedElapsedMs: Long) {
            unforwarded += "${end.name} ${reason.name} $ringMs ${endedElapsedMs - START}"
        }
        override fun waiting() { waits++ }
    }

    private val offers = CopyOnWriteArrayList<CellularLeg>()
    private var endpoint: CellularEndpoint? = null
    private var bridge: CallBridge? = null
    private val sip = FakeSip()

    private class SipLeg(id: String, remote: Party, target: String?, private val slow: () -> Boolean) :
        AbstractCallLeg(id, "sip", LegDirection.OUTBOUND, remote, target, null) {
        override fun ring() { transition(LegState.RINGING) }
        override fun answer() { transition(LegState.CONNECTED) }
        /** A slow hangup ends only once [remoteEnded] confirms it, as PJSUA does. */
        override fun hangup(cause: HangupCause) { if (!slow()) transition(LegState.ENDED, cause) }
        override fun sendDtmf(digit: Char, durationMs: Int) = Unit
        /** The INVITE's Call-ID, once it exists. */
        @Volatile var callId: String? = null
        override val sipCallId: String? get() = callId
        fun remoteRinging() = transition(LegState.RINGING)
        fun remoteEnded(cause: HangupCause) = transition(LegState.ENDED, cause)
    }

    private class FakeSip : CallEndpoint {
        override val name = "sip"
        override val status = EndpointStatus(true, "registered")
        val dialed = CopyOnWriteArrayList<SipLeg>()
        @Volatile var slowHangup = false
        private var ids = 1
        override fun setIncomingCallHandler(handler: IncomingCallHandler?) = Unit
        override fun addStatusListener(listener: EndpointStatusListener) = Unit
        override fun removeStatusListener(listener: EndpointStatusListener) = Unit
        override fun dial(target: String, caller: Party, line: Int?): CallLeg =
            SipLeg("s${ids++}", caller, target) { slowHangup }.also { dialed += it }
    }

    @Before fun setup() {
        doAnswer { mainTasks.add(it.getArgument(0)); true }.`when`(main).post(any(Runnable::class.java))
        doAnswer { delayedTasks.add(it.getArgument(0)); true }.`when`(main).postDelayed(any(Runnable::class.java), anyLong())
        doAnswer { delayedTasks.add(it.getArgument(0)); true }.`when`(main)
            .postDelayed(any(Runnable::class.java), any(), anyLong())
        doReturn(context).`when`(context).applicationContext
        doReturn(PackageManager.PERMISSION_GRANTED).`when`(context).checkSelfPermission(Manifest.permission.CALL_PHONE)
        doReturn(telecom).`when`(context).getSystemService(TelecomManager::class.java)
        doReturn(telephony).`when`(context).getSystemService(TelephonyManager::class.java)
        doReturn(telephony).`when`(service).getSystemService(TelephonyManager::class.java)
        doReturn(true).`when`(telephony).isEmergencyNumber("112")
        val account = mock(PhoneAccount::class.java)
        doReturn(true).`when`(account).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(account).`when`(telecom).getPhoneAccount(any(PhoneAccountHandle::class.java))
        doReturn(false).`when`(service).microphoneMuted
        doAnswer { live.toList() }.`when`(service).calls
        CellularEndpoint.clock = { elapsedMs }
        elapsedMs = START
        CellularEndpoint.attachService(service)
    }

    @After fun teardown() {
        try {
            // Every note is a fixed line: words, and small counts only outside its reason.
            for (line in notes) {
                assertTrue(line, callNote(line))
                assertTrue(line, Regex("^call (waiting|left|rejected|adopted) reason=[a-z][a-z_]{0,31}$|^call offered attempt=[1-3]$|^call emergency check=failed$").matches(line))
            }
        } finally {
            bridge?.stop()
            endpoint?.close()
            drainMain()
            while (audioTasks.isNotEmpty()) { audioTasks.removeFirst().run(); drainMain() }
            while (delayedTasks.isNotEmpty()) { delayedTasks.removeFirst().run(); drainMain() }
            CellularEndpoint.detachService(service)
            CellularEndpoint.clock = savedClock
            CellularEndpoint.paired = null
        }
    }

    private fun drainMain() { while (mainTasks.isNotEmpty()) mainTasks.removeFirst().run() }

    /** One re-offer period passes: the clock moves on and what was due runs. */
    private fun tick() {
        elapsedMs += CellularEndpoint.REOFFER_TICK_MS
        repeat(delayedTasks.size) { delayedTasks.removeFirst().run() }
        drainMain()
    }

    private fun advance(ms: Long) = repeat((ms / CellularEndpoint.REOFFER_TICK_MS).toInt()) { tick() }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            drainMain()
            if (System.nanoTime() >= deadline) fail("Timed out waiting for: $description")
            Thread.yield()
        }
        drainMain()
    }

    /** [drain]: false leaves what the endpoint posted on the main thread queued. */
    private fun start(handler: Boolean = true, bridged: Boolean = false, drain: Boolean = true): CellularEndpoint {
        val ep = CellularEndpoint(context, CallAudioOpener {
            opened++
            object : CallAudioHandle {
                override val port = mock(MediaPort::class.java)
                override fun close() = Unit
            }
        }, {}, main, Executor { audioTasks += it }, sims, inboundExcluded = { inboundExcluded }, subscription = SUBSCRIPTION,
            admitted = { admittedAsked++; admitted }, admissible = { admissibleAsked++; admissible }, calls = sink)
        ep.setReadiness(true, "calling")
        endpoint = ep
        if (bridged) {
            val b = digitalBridge(ep, sip, DigitalPolicy({ bridgeChecking(); bridgeReady }, { elapsedMs })) { bridgeLog(it) }
            b.start()
            bridge = b
            val field = CellularEndpoint::class.java.getDeclaredField("handler").apply { isAccessible = true }
            val inner = checkNotNull(field.get(ep) as IncomingCallHandler?)
            ep.setIncomingCallHandler { leg -> offers += leg as CellularLeg; inner.onIncomingCall(leg) }
        } else if (handler) {
            ep.setIncomingCallHandler { offers += it as CellularLeg }
        }
        if (drain) drainMain()
        return ep
    }

    @Suppress("DEPRECATION")
    private fun call(state: Int = Call.STATE_RINGING, account: PhoneAccountHandle = selected, number: String = "+31612345678",
                     direction: Int = Call.Details.DIRECTION_INCOMING): Call {
        val c = mock(Call::class.java)
        val details = mock(Call.Details::class.java)
        val uri = mock(Uri::class.java)
        doReturn(state).`when`(c).state
        doReturn(details).`when`(c).details
        doReturn(direction).`when`(details).callDirection
        doReturn(account).`when`(details).accountHandle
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

    /** Telecom adds [c], through the service as on the Pixel. */
    private fun add(c: Call) {
        live += c
        CellularEndpoint.callAdded(service, c) { main }
        drainMain()
    }

    @Suppress("DEPRECATION")
    private fun state(c: Call, value: Int) {
        doReturn(value).`when`(c).state
        callbacks.getValue(c).toList().forEach { it.onStateChanged(c, value) }
        drainMain()
    }

    /** The call ends ([cause] as Telecom tells it) and Telecom removes it. */
    private fun end(c: Call, cause: Int? = null) {
        if (cause != null) {
            val disconnect = mock(DisconnectCause::class.java)
            doReturn(cause).`when`(disconnect).code
            val details = c.details
            doReturn(disconnect).`when`(details).disconnectCause
        }
        state(c, Call.STATE_DISCONNECTED)
        live.remove(c)
        CellularEndpoint.callRemoved(service, c)
        drainMain()
    }

    private fun assertUntouched(c: Call) {
        verify(c, never()).answer(anyInt())
        verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
        verify(c, never()).disconnect()
        verify(service, never()).setMuted(anyBoolean())
        assertEquals(0, opened)
    }

    // ------------------------------------------------------------ Offered again

    /** The 15 Dec 2026 call: not admitted as it arrived, admitted a second later, and Link gets it once. */
    @Test fun aCallNotAdmittedOnArrivalIsOfferedOnceAdmissionComes() {
        start()
        assertTrue("no timer while nothing waits", delayedTasks.isEmpty())
        val c = call()
        add(c)
        assertTrue(offers.isEmpty())
        assertEquals(listOf("call waiting reason=not_admitted"), notes)
        assertEquals("a poll is asked for at once", 1, waits)
        assertEquals(1, admittedAsked)
        tick()
        assertTrue(offers.isEmpty())
        admissible = true
        tick()
        tick()
        assertEquals(1, offers.size)
        assertSame(c, offers.single().call)
        assertEquals("call offered attempt=1", notes.last())
        assertEquals("later looks never ask the helper", 1, admittedAsked)
        assertTrue(admissibleAsked > 0)
        advance(5_000)
        assertEquals("claimed once", 1, offers.size)
        assertTrue("the timer stops once nothing waits", delayedTasks.isEmpty())
        assertEquals(1, waits)
        verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
        // This handler never dialed Link, so Link never heard it ring: still a call to tell Link of.
        end(c)
        assertEquals(listOf("missed not_admitted 6500 6500"), unforwarded)
    }

    @Test fun readinessComingBackOffersAWaitingCallAtOnce() {
        val ep = start()
        admitted = true
        admissible = true
        ep.setReadiness(false, "helper restarting")
        drainMain()
        val c = call()
        add(c)
        assertTrue(offers.isEmpty())
        assertEquals(listOf("call waiting reason=not_ready"), notes)
        ep.setReadiness(true, "calling")
        drainMain()
        assertEquals("without waiting for the timer", 1, offers.size)
        assertSame(c, offers.single().call)
    }

    @Test fun theBridgeStartingListeningOffersAWaitingCallAtOnce() {
        val ep = start(handler = false)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        assertEquals(listOf("call waiting reason=no_handler"), notes)
        assertEquals("no poll helps a missing handler", 0, waits)
        ep.setIncomingCallHandler { offers += it as CellularLeg }
        drainMain()
        assertEquals(1, offers.size)
    }

    @Test fun aCallNotRingingYetIsOfferedOnceItRings() {
        start()
        admitted = true
        admissible = true
        val c = call(Call.STATE_NEW)
        add(c)
        assertTrue(offers.isEmpty())
        assertEquals(listOf("call waiting reason=not_ringing"), notes)
        state(c, Call.STATE_RINGING)
        assertEquals(1, offers.size)
        assertSame(c, offers.single().call)
    }

    @Test fun aCallJustInsideItsWindowIsStillOffered() {
        start()
        val c = call()
        add(c)
        advance(CellularEndpoint.REOFFER_WINDOW_MS - 2 * CellularEndpoint.REOFFER_TICK_MS)
        assertTrue(offers.isEmpty())
        admissible = true
        tick()
        assertEquals(1, offers.size)
    }

    // ------------------------------------------------------------ Never offered, and what Link hears

    /** Never admitted while it rang: left for good after its window, and reported missed with its ring. */
    @Test fun aCallPastItsWindowIsLeftForGoodAndReportedMissed() {
        start()
        val c = call()
        add(c)
        advance(CellularEndpoint.REOFFER_WINDOW_MS)
        assertEquals(listOf("call waiting reason=not_admitted", "call left reason=not_admitted"), notes)
        assertTrue("no timer once nothing waits", delayedTasks.isEmpty())
        admissible = true
        admitted = true
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        advance(4_000)
        end(c)
        assertEquals(listOf("missed not_admitted 26000 26000"), unforwarded)
    }

    @Test fun aCallAnsweredOnThePixelIsNeverTakenAndReportedAnswered() {
        start()
        val c = call()
        add(c)
        advance(4_000)
        state(c, Call.STATE_ACTIVE)
        assertEquals("call left reason=not_admitted", notes.last())
        admissible = true
        admitted = true
        advance(3_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        advance(60_000)
        end(c)
        assertEquals("its ring ends when it was answered", listOf("answered not_admitted 4000 67000"), unforwarded)
    }

    @Test fun aCallDeclinedOnThePixelIsNeverTakenAndReportedDeclined() {
        start()
        val c = call()
        add(c)
        advance(3_000)
        end(c, DisconnectCause.REJECTED)
        admissible = true
        advance(1_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        assertEquals(listOf("declined not_admitted 3000 3000"), unforwarded)
        assertTrue(delayedTasks.isEmpty())
    }

    /** Another SIM, a slot kept for the phone app, an emergency number: never queued, offered or reported. */
    @Test fun finalReasonsAreNeverQueuedOfferedOrReported() {
        start()
        admitted = true
        admissible = true
        for ((c, reason) in listOf(
            call(account = other) to Unforwarded.wrong_sim,
            call(number = "112") to Unforwarded.emergency,
        )) {
            notes.clear()
            add(c)
            assertEquals(listOf("call left reason=${reason.name}"), notes)
            assertTrue(reason.name, delayedTasks.isEmpty())
            advance(2_000)
            assertTrue(reason.name, offers.isEmpty())
            assertUntouched(c)
            end(c)
            assertTrue(reason.name, unforwarded.isEmpty())
        }
        inboundExcluded = setOf(0)
        notes.clear()
        val excluded = call()
        add(excluded)
        assertEquals(listOf("call left reason=slot_excluded"), notes)
        assertTrue(delayedTasks.isEmpty())
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(excluded)
        end(excluded)
        assertTrue(unforwarded.isEmpty())
        assertEquals(0, waits)
    }

    /** Beside the owner's own call on the Pixel: never offered, even once that call ends; Link hears it rang. */
    @Test fun aCallBesideAnotherCallIsNeverOffered() {
        start()
        admitted = true
        admissible = true
        val own = call(Call.STATE_ACTIVE, direction = Call.Details.DIRECTION_OUTGOING)
        add(own)
        val c = call()
        add(c)
        assertEquals(listOf("call left reason=foreign_call"), notes)
        assertTrue(delayedTasks.isEmpty())
        end(own)
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        end(c)
        assertEquals(listOf("missed foreign_call 2000 2000"), unforwarded)
    }

    /**
     * A call arriving as the owner's own call hangs up isn't beside another call: it waits for that call (and
     * whatever sound it still holds) to go, then is offered. Never left for good.
     */
    @Test fun aCallArrivingAsAnotherHangsUpIsOfferedOnceThatCallIsGone() {
        start()
        admitted = true
        admissible = true
        val own = call(Call.STATE_ACTIVE, direction = Call.Details.DIRECTION_OUTGOING)
        add(own)
        state(own, Call.STATE_DISCONNECTING)
        val c = call()
        add(c)
        assertTrue("not while the other call may still carry sound", offers.isEmpty())
        assertEquals(listOf("call waiting reason=not_ready"), notes)
        end(own)
        tick()
        assertEquals(1, offers.size)
        assertSame(c, offers.single().call)
        verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
    }

    /** While Link's call holds the line a waiting call is declined at once: never queued, offered or reported. */
    @Test fun aWaitingCallIsDeclinedNeverQueued() {
        start()
        admitted = true
        admissible = true
        val first = call()
        add(first)
        assertEquals(1, offers.size)
        val waiting = call(number = "+31687654321")
        add(waiting)
        verify(waiting).reject(false, null)
        assertEquals("call rejected reason=line_busy", notes.last())
        advance(2_000)
        assertEquals(1, offers.size)
        end(waiting, DisconnectCause.REJECTED)
        assertTrue(unforwarded.isEmpty())
    }

    /**
     * A waiting call seen before its SIM resolved, while Link's call held the line, is never declined
     * (its SIM wasn't known) and never offered, even once Link's call ends and the SIM resolves.
     */
    @Test fun aWaitingCallStaysOneWhenItsSimResolvesAfterLinksCallEnds() {
        start()
        admitted = true
        admissible = true
        val first = call()
        add(first)
        assertEquals(1, offers.size)
        simResolved = false
        val waiting = call(number = "+31687654321")
        add(waiting)
        // Two calls that may carry sound: Link's call lets go of the line, as for any second call.
        assertTrue(notes.toString(), "call left reason=line_busy" in notes)
        end(first)
        simResolved = true
        advance(3_000)
        assertEquals(1, offers.size)
        verify(waiting, never()).reject(anyBoolean(), nullable(String::class.java))
        verify(waiting, never()).answer(anyInt())
    }

    /** A call that arrived beside another while no endpoint ran is never adopted, even once that call ends. */
    @Test fun aCallBesideAnotherCallIsNeverAdopted() {
        admitted = true
        admissible = true
        val own = call(Call.STATE_ACTIVE, direction = Call.Details.DIRECTION_OUTGOING)
        add(own)
        val c = call()
        add(c)
        end(own)
        start()
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
    }

    /** Left for a reason that can't pass (another call came up while it waited): never adopted after. */
    @Test fun aCallLeftForGoodIsNeverAdoptedByTheNextEndpoint() {
        val ep = start()
        val c = call()
        add(c)
        val own = call(Call.STATE_ACTIVE, direction = Call.Details.DIRECTION_OUTGOING)
        add(own)
        tick()
        assertEquals("call left reason=foreign_call", notes.last())
        end(own)
        ep.close()
        drainMain()
        admitted = true
        admissible = true
        start()
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
    }

    /** The next endpoint starting before the closing one's cleanup ran still adopts its waiting call. */
    @Test fun aClosingEndpointCannotHoldBackItsWaitingCall() {
        val old = start()
        val c = call()
        add(c)
        admitted = true
        admissible = true
        start(drain = false)
        old.close()
        drainMain()
        assertEquals(1, offers.size)
        assertSame(c, offers.single().call)
        assertTrue(notes.toString(), "call adopted reason=not_admitted" in notes)
    }

    // ------------------------------------------------------------ With no endpoint, while paired

    private fun paired() { CellularEndpoint.paired = PairedSim(context, SUBSCRIPTION, sims, sink) }

    /**
     * The outage itself: calling is off or restarting, so no endpoint runs. A call on the paired SIM that
     * rings and ends is still told; one on another SIM, from an emergency number, not a SIM call, or with
     * no pairing never is.
     */
    @Test fun aCallWithNoEndpointIsToldWhilePaired() {
        paired()
        val c = call()
        add(c)
        elapsedMs += 5_000
        end(c)
        assertEquals(listOf("missed no_endpoint 5000 5000"), unforwarded)
        unforwarded.clear()
        val external = call()
        val externalDetails = external.details
        doReturn(true).`when`(externalDetails).hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL)
        for (never in listOf(call(account = other), call(number = "112"), external)) {
            add(never)
            elapsedMs += 1_000
            end(never)
        }
        doThrow(IllegalStateException()).`when`(telephony).isEmergencyNumber("+31600000000")
        val unsure = call(number = "+31600000000")
        add(unsure)
        end(unsure)
        assertTrue("another SIM, an emergency number, not a SIM call: $unforwarded", unforwarded.isEmpty())
        CellularEndpoint.paired = null
        val unpaired = call()
        add(unpaired)
        elapsedMs += 1_000
        end(unpaired)
        assertTrue("no pairing: $unforwarded", unforwarded.isEmpty())
        assertEquals(0, waits)
    }

    /** Declined or answered on the Pixel with no endpoint: told so. */
    @Test fun aCallWithNoEndpointAnsweredOrDeclinedIsToldSo() {
        paired()
        val declined = call()
        add(declined)
        elapsedMs += 2_000
        end(declined, DisconnectCause.REJECTED)
        val answered = call()
        add(answered)
        elapsedMs += 3_000
        state(answered, Call.STATE_ACTIVE)
        elapsedMs += 30_000
        end(answered)
        assertEquals(listOf("declined no_endpoint 2000 2000", "answered no_endpoint 3000 35000"), unforwarded)
    }

    /** Found by an endpoint after its window, so never adopted: still told as it ends. */
    @Test fun aCallFoundTooLateToAdoptIsStillTold() {
        paired()
        val c = call()
        add(c)
        elapsedMs += CellularEndpoint.REOFFER_WINDOW_MS
        admitted = true
        admissible = true
        start()
        advance(1_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        end(c)
        assertEquals(listOf("missed no_endpoint 21000 21000"), unforwarded)
    }

    /** A standby service taking over with a call already ringing on it: never offered, still told. */
    @Test fun aCallRingingOnAServiceThatTakesOverIsStillTold() {
        paired()
        val standby = mock(GatewayInCallService::class.java)
        val c = call()
        doReturn(listOf(c)).`when`(standby).calls
        try {
            CellularEndpoint.attachService(standby)
            admitted = true
            admissible = true
            elapsedMs += 2_000
            CellularEndpoint.callRemoved(standby, c.also { doReturn(Call.STATE_DISCONNECTED).`when`(it).state })
            assertEquals(listOf("missed no_endpoint 2000 2000"), unforwarded)
        } finally {
            CellularEndpoint.detachService(standby)
            CellularEndpoint.attachService(service)
        }
        assertUntouched(c)
    }

    /** A waiting call beside Link's call, left with its SIM unresolved, is told as one that rang beside Link's call. */
    @Test fun aWaitingCallLeftUnverifiedIsToldAgainstThePairedSim() {
        paired()
        start()
        admitted = true
        admissible = true
        val first = call()
        add(first)
        simResolved = false
        val waiting = call(number = "+31687654321")
        add(waiting)
        simResolved = true
        elapsedMs += 4_000
        end(waiting)
        assertEquals(listOf("missed line_busy 4000 4000"), unforwarded)
    }

    /**
     * A call that waited for its SIM's account while Android listed no SIM at all (a radio restart) and ended
     * so: checked as it ends by the subscription of its own account. Another SIM's account, or one Telephony
     * can't place, is never told.
     */
    @Test fun aCallEndingWhileNoSimIsListedIsCheckedByItsOwnAccount() {
        paired()
        start()
        admitted = true
        admissible = true
        simsListed = false
        doReturn(SUBSCRIPTION).`when`(telephony).getSubscriptionId(selected)
        val c = call()
        add(c)
        assertEquals(listOf("call waiting reason=sim_unknown"), notes)
        elapsedMs += 4_000
        end(c)
        assertEquals(listOf("missed sim_unknown 4000 4000"), unforwarded)
        unforwarded.clear()
        doReturn(8).`when`(telephony).getSubscriptionId(other)
        doThrow(SecurityException()).`when`(telephony).getSubscriptionId(selected)
        for (never in listOf(call(account = other), call())) {
            add(never)
            elapsedMs += 1_000
            end(never)
        }
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
        assertTrue(offers.isEmpty())
    }

    /** Telecom tells whoever watches [c] that its details changed (a leg's own callback doesn't listen). */
    private fun detailsChanged(c: Call) {
        callbacks.getValue(c).toList()
            .filter { callback -> callback.javaClass.declaredMethods.any { it.name == "onDetailsChanged" } }
            .forEach { it.onDetailsChanged(c, c.details) }
        drainMain()
    }

    /**
     * A call verified on the paired SIM whose details then say another SIM's account, or an external call,
     * is checked again as it ends: never told. One ending while Android lists no SIM is still told, by its
     * own account.
     */
    @Test fun aVerifiedCallIsCheckedAgainAsItEnds() {
        paired()
        start()
        val moved = call()
        add(moved)
        assertEquals("call waiting reason=not_admitted", notes.last())
        val movedDetails = moved.details
        doReturn(other).`when`(movedDetails).accountHandle
        detailsChanged(moved)
        elapsedMs += 2_000
        end(moved)
        val external = call()
        add(external)
        val externalDetails = external.details
        doReturn(true).`when`(externalDetails).hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL)
        detailsChanged(external)
        elapsedMs += 2_000
        end(external)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
        val unlisted = call()
        add(unlisted)
        simsListed = false
        doReturn(SUBSCRIPTION).`when`(telephony).getSubscriptionId(selected)
        elapsedMs += 2_000
        end(unlisted)
        assertEquals(listOf("missed not_admitted 2000 6000"), unforwarded)
        assertTrue(offers.isEmpty())
    }

    // ------------------------------------------------------------ Emergency numbers

    /** Telecom fills in [c]'s number late, and tells whoever watches the call (a leg's own callback doesn't). */
    private fun number(c: Call, value: String) {
        val handle = c.details.handle
        doReturn(value).`when`(handle).schemeSpecificPart
        callbacks.getValue(c).toList()
            .filter { callback -> callback.javaClass.declaredMethods.any { it.name == "onDetailsChanged" } }
            .forEach { it.onDetailsChanged(c, c.details) }
        drainMain()
    }

    /** A call from an emergency number that arrived with no endpoint is adopted by none, and never reported. */
    @Test fun anEmergencyCallFoundByTheNextEndpointIsNeverOfferedOrReported() {
        val c = call(number = "112")
        add(c)
        start()
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertFalse(notes.toString(), notes.any { "not_admitted" in it })
        assertUntouched(c)
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /**
     * With no endpoint running, an emergency number filled in late and gone again before one starts is
     * latched as it came: the call is never adopted, offered or told. An ordinary late number latches nothing.
     */
    @Test fun anEmergencyNumberSeenWithNoEndpointIsNeverForgotten() {
        paired()
        val ordinary = call(number = "")
        add(ordinary)
        number(ordinary, "+31612345678")
        elapsedMs += 2_000
        end(ordinary)
        assertEquals(listOf("missed no_endpoint 2000 2000"), unforwarded)
        unforwarded.clear()
        val c = call(number = "")
        add(c)
        number(c, "112")
        number(c, "")
        admitted = true
        admissible = true
        start()
        advance(2_000)
        assertTrue("never offered: ${offers.size}", offers.isEmpty())
        assertUntouched(c)
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /** An emergency number that arrives late, while the call waits, is caught on the next look: never reported. */
    @Test fun aLateEmergencyNumberIsCaughtOnTheNextLook() {
        start()
        val c = call(number = "")
        add(c)
        assertEquals(listOf("call waiting reason=not_admitted"), notes)
        number(c, "112")
        assertEquals("call left reason=emergency", notes.last())
        admitted = true
        admissible = true
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /**
     * An emergency number filled in while the bridge still decides on the call's offer: the offer is taken
     * back before Link is dialed, the call left ringing untouched (never declined), and never told.
     */
    @Test fun aLateEmergencyNumberTakesBackAnOfferNotYetDialed() {
        val checking = CountDownLatch(1)
        val resume = CountDownLatch(1)
        bridgeChecking = {
            if (checking.count > 0) {
                checking.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        start(bridged = true)
        admitted = true
        admissible = true
        val c = call(number = "")
        add(c)
        assertTrue("the bridge is checking", checking.await(5, TimeUnit.SECONDS))
        number(c, "112")
        assertEquals("taken back at once", LegState.ENDED, offers.single().state)
        assertEquals("call left reason=emergency", notes.last())
        resume.countDown()
        advance(2_000)
        assertEquals("never offered again", 1, offers.size)
        assertUntouched(c)
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
        // The bridge moved on without dialing for it: the next call is Link's only INVITE.
        val next = call()
        add(next)
        waitFor("Link dialed for the next call") { sip.dialed.isNotEmpty() }
        assertEquals(1, sip.dialed.size)
        assertSame(next, offers.last().call)
    }

    /** An emergency number filled in after the call's window ran out, or once its endpoint closed: never told. */
    @Test fun aLateEmergencyNumberAfterTheWindowIsNeverTold() {
        val ep = start()
        val c = call(number = "")
        add(c)
        advance(CellularEndpoint.REOFFER_WINDOW_MS)
        assertEquals("call left reason=not_admitted", notes.last())
        number(c, "112")
        assertEquals("call left reason=emergency", notes.last())
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
        assertUntouched(c)
        // With its endpoint gone nobody watches its number: checked again as it ends, failing closed.
        val late = call(number = "")
        add(late)
        ep.close()
        drainMain()
        val handle = late.details.handle
        doReturn("+31600000000").`when`(handle).schemeSpecificPart
        doThrow(IllegalStateException()).`when`(telephony).isEmergencyNumber("+31600000000")
        elapsedMs += 3_000
        end(late)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /** An emergency call arriving before the paired SIM's account is known is left for good at once: it never waits for it. */
    @Test fun anEmergencyCallNeverWaitsForItsSim() {
        start()
        admitted = true
        admissible = true
        simResolved = false
        val c = call(number = "112")
        add(c)
        assertEquals(listOf("call left reason=emergency"), notes)
        assertTrue("no timer for it", delayedTasks.isEmpty())
        simResolved = true
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /**
     * A number whose emergency check fails counts as an emergency number, as it arrives or comes late: noted
     * once with fixed words, never the number, so the call left to the phone app for it can be found.
     */
    @Test fun aFailedEmergencyCheckIsNotedOnceWithoutTheNumber() {
        doThrow(IllegalStateException()).`when`(telephony).isEmergencyNumber("+31600000000")
        start()
        val c = call(number = "+31600000000")
        add(c)
        assertEquals(listOf("call emergency check=failed", "call left reason=emergency"), notes)
        end(c)
        notes.clear()
        val late = call(number = "")
        add(late)
        number(late, "+31600000000")
        admitted = true
        admissible = true
        advance(2_000)
        assertEquals(listOf("call waiting reason=not_admitted", "call emergency check=failed", "call left reason=emergency"), notes)
        end(late)
        assertTrue(offers.isEmpty())
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /** An emergency callback while Link's call holds the line is left to the phone app, never declined. */
    @Test fun anEmergencyCallbackDuringALinkCallIsNeverDeclined() {
        start()
        admitted = true
        admissible = true
        val first = call()
        add(first)
        assertEquals(1, offers.size)
        val callback = call(number = "112")
        add(callback)
        verify(callback, never()).reject(anyBoolean(), nullable(String::class.java))
        assertTrue(notes.toString(), "call left reason=emergency" in notes)
        end(callback)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    // ------------------------------------------------------------ The bridge's refusals

    /** Refused by the bridge before Link was dialed: offered again while it rings, three times at most. */
    @Test fun aBridgeRefusalBeforeDialingIsOfferedAgainAtMostThreeTimes() {
        start(bridged = true)
        admitted = true
        admissible = true
        bridgeReady = false
        val c = call()
        add(c)
        for (attempt in 1..CellularEndpoint.MAX_OFFERS) {
            waitFor("offer $attempt refused") { offers.size == attempt && offers.last().state == LegState.ENDED }
            assertEquals(HangupCause.UNAVAILABLE, offers.last().endCause)
            tick()
        }
        advance(5_000)
        assertEquals(CellularEndpoint.MAX_OFFERS, offers.size)
        assertTrue(sip.dialed.isEmpty())
        assertUntouched(c)
        assertEquals(listOf("call offered attempt=1", "call waiting reason=bridge_not_ready", "call offered attempt=2",
            "call offered attempt=3", "call left reason=bridge_not_ready"), notes.distinct())
        assertEquals(1, waits)
        assertTrue(delayedTasks.isEmpty())
        end(c)
        assertEquals(1, unforwarded.size)
        assertTrue(unforwarded.single(), unforwarded.single().startsWith("missed bridge_not_ready "))
    }

    /** Refused once, admitted on the next look: Link gets it on the second offer. */
    @Test fun aBridgeRefusalThatPassesIsTakenOnTheNextOffer() {
        start(bridged = true)
        admitted = true
        admissible = true
        bridgeReady = false
        val c = call()
        add(c)
        waitFor("first offer refused") { offers.size == 1 && offers.last().state == LegState.ENDED }
        bridgeReady = true
        tick()
        waitFor("Link dialed") { sip.dialed.size == 1 }
        assertEquals(2, offers.size)
        assertEquals(INCOMING_TARGET, sip.dialed.single().target)
        sip.dialed.single().remoteRinging()
        waitFor("bridged") { bridge?.session != null }
        verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
    }

    /** Link was dialed but its side never rang: never offered again, and reported as such. */
    @Test fun aRefusalAfterLinkWasDialedIsNeverOfferedAgain() {
        start(bridged = true)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        waitFor("Link dialed") { sip.dialed.size == 1 }
        sip.dialed.single().remoteEnded(HangupCause.NETWORK_ERROR)
        waitFor("leg released") { offers.single().state == LegState.ENDED && bridge?.session == null }
        advance(5_000)
        assertEquals(1, offers.size)
        assertEquals(1, sip.dialed.size)
        assertUntouched(c)
        end(c)
        assertEquals(1, unforwarded.size)
        assertTrue(unforwarded.single(), unforwarded.single().startsWith("missed sip_failed "))

        // Once Link's side rang, the call was Link's: nothing to report when it ends unanswered.
        val next = call()
        add(next)
        waitFor("Link dialed again") { sip.dialed.size == 2 }
        sip.dialed.last().remoteRinging()
        waitFor("bridged") { bridge?.session != null }
        sip.dialed.last().remoteEnded(HangupCause.NO_ANSWER)
        waitFor("leg released") { offers.last().state == LegState.ENDED && bridge?.session == null }
        advance(5_000)
        assertEquals(2, offers.size)
        end(next)
        assertEquals(1, unforwarded.size)
    }

    /**
     * The bridge paused between its last check and dialing while the main thread releases the call
     * (readiness dropped): it dials nothing, and the call's next offer is the only INVITE Link ever gets.
     */
    @Test fun aCallReleasedWhileTheBridgeIsAboutToDialIsNeverDialedTwice() {
        val reached = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val lines = CopyOnWriteArrayList<String>()
        bridgeLog = { line ->
            lines += line
            if ("-> sip" in line && reached.count > 0) {
                reached.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        val ep = start(bridged = true)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        assertTrue("the bridge is about to dial", reached.await(5, TimeUnit.SECONDS))
        assertNull("not the bridge's call until it dials, so a call side asking is told no", bridge?.session)
        // Meanwhile on the main thread: calling stops being ready, and the ringing call is released.
        ep.setReadiness(false, "helper restarting")
        drainMain()
        assertEquals(LegState.ENDED, offers.single().state)
        resume.countDown()
        waitFor("the bridge gave up") { lines.any { it.endsWith("call ended before dialing") } }
        assertTrue("no INVITE for a released call", sip.dialed.isEmpty())
        // Calling is back: offered again after its pause, and Link is dialed once.
        ep.setReadiness(true, "calling")
        drainMain()
        tick()
        waitFor("Link dialed") { sip.dialed.size == 1 }
        assertEquals(2, offers.size)
        assertSame(offers.last(), bridge?.session?.inbound)
        advance(3_000)
        assertEquals("one INVITE, ever", 1, sip.dialed.size)
        verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
        verify(c, never()).answer(anyInt())
    }

    // ------------------------------------------------------------ Suspected spam labels

    /**
     * A spam label seen while the first offer rang names the Telecom call, not the offer: the bridge refused
     * that offer before dialing, so it has no INVITE, and the call's next offer is the one Link is dialed
     * for. The label finds that offer's Call-ID through the call, the same for both offers.
     */
    @Test fun aSpamLabelFollowsTheCallToTheOfferLinkIsDialedFor() {
        val checking = CountDownLatch(1)
        val resume = CountDownLatch(1)
        bridgeChecking = {
            if (checking.count > 0) {
                checking.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        val ep = start(bridged = true)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        assertTrue("the bridge checks the first offer", checking.await(5, TimeUnit.SECONDS))
        val first = checkNotNull(ep.ringingInbound())
        assertSame(offers.single(), first.leg)
        assertSame(c, first.call)
        assertSame(offers.single(), CellularEndpoint.newestOffer(c))
        assertTrue(CellularEndpoint.callOnPixel(c))
        // Refused before dialing: no INVITE for this offer, ever.
        bridgeReady = false
        resume.countDown()
        waitFor("first offer refused") { offers.single().state == LegState.ENDED }
        assertNull("between offers nothing rings for a label", ep.ringingInbound())
        assertSame("the refused offer stays the newest until the next", offers.single(), CellularEndpoint.newestOffer(c))
        assertNull(bridge?.sipCallId(offers.single()))
        // Offered again: Link is dialed for it.
        bridgeReady = true
        tick()
        waitFor("Link dialed") { sip.dialed.size == 1 }
        val invite = sip.dialed.single()
        invite.callId = CALL_ID
        invite.remoteRinging()
        waitFor("bridged") { bridge?.session != null }
        assertEquals(2, offers.size)
        val second = checkNotNull(ep.ringingInbound())
        assertSame(offers.last(), second.leg)
        assertSame("one call, one label key", first.call, second.call)
        val newest = checkNotNull(CellularEndpoint.newestOffer(first.call))
        assertSame(offers.last(), newest)
        assertEquals(CALL_ID, bridge?.sipCallId(newest))
        assertNull("the first offer never had an INVITE", bridge?.sipCallId(offers.first()))
        // Not another call's, and gone from the Pixel once Telecom ended it.
        assertNull(CellularEndpoint.newestOffer(call()))
        assertFalse(CellularEndpoint.callOnPixel(Any()))
        state(c, Call.STATE_DISCONNECTED)
        assertFalse(CellularEndpoint.callOnPixel(c))
    }

    /**
     * A call that rang beside another is never named by a spam label, also when the next endpoint adopts
     * it after the other call has gone: whether no endpoint ran as the second call came, or one that closed.
     */
    @Test fun aCallThatRangBesideAnotherIsNeverNamedOnceAdopted() {
        // Alone, with no endpoint as it arrived: the adopting endpoint names it.
        admitted = true
        admissible = true
        val alone = call()
        add(alone)
        start()
        assertSame(alone, offers.single().call)
        assertSame(alone, endpoint?.ringingInbound()?.call)
        endpoint?.close()
        drainMain()
        end(alone)

        // Another call came while no endpoint ran, and went before one started.
        offers.clear()
        val first = call()
        add(first)
        val second = call(number = "+31687654321")
        add(second)
        end(second)
        start()
        assertSame(first, offers.single().call)
        assertNull(endpoint?.ringingInbound())
        endpoint?.close()
        drainMain()
        end(first)

        // Another call came while an endpoint ran, which then closed; the next one adopts the first call.
        offers.clear()
        admitted = false
        admissible = false
        val waiting = call()
        start()
        add(waiting)
        assertTrue(offers.isEmpty())
        val beside = call(number = "+31687654321")
        add(beside)
        endpoint?.close()
        drainMain()
        end(beside)
        admitted = true
        admissible = true
        start()
        assertSame(waiting, offers.single().call)
        assertNull(endpoint?.ringingInbound())
    }

    /**
     * Link was dialed, then the caller hung up before Link's side rang: Link already told the phones of
     * it. Link declining it (486) before it rang is Link's own answer. Neither is reported.
     */
    @Test fun aCallLinkWasDialedForIsNotReportedUnlessTheBridgeGaveUp() {
        start(bridged = true)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        waitFor("Link dialed") { sip.dialed.size == 1 }
        advance(2_000)
        end(c)
        waitFor("the bridge is free") { bridge?.session == null }
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
        assertFalse(notes.toString(), notes.any { "sip_failed" in it })

        val declined = call()
        add(declined)
        waitFor("Link dialed again") { sip.dialed.size == 2 }
        sip.dialed.last().remoteEnded(HangupCause.BUSY)
        waitFor("declined on the Pixel") { offers.last().rejected }
        verify(declined).reject(false, null)
        end(declined, DisconnectCause.REJECTED)
        waitFor("the bridge is free") { bridge?.session == null }
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
    }

    /**
     * Link was dialed and the call is already hanging up (the caller ended it) as Link's side ends too: it
     * was never left ringing, so it is never taken for one the bridge gave up on, or reported.
     */
    @Test fun aCallHangingUpAsLinksSideEndsIsNotReported() {
        start(bridged = true)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        waitFor("Link dialed") { sip.dialed.size == 1 }
        state(c, Call.STATE_DISCONNECTING)
        sip.dialed.single().remoteEnded(HangupCause.NORMAL)
        waitFor("the bridge is free") { offers.single().state == LegState.ENDED && bridge?.session == null }
        elapsedMs += 2_000
        end(c)
        assertTrue(unforwarded.toString(), unforwarded.isEmpty())
        assertFalse(notes.toString(), notes.any { "sip_failed" in it })
        assertFalse("not left ringing", offers.single().released)
    }

    /** The caller hangs up while the bridge still checks it can call: Link never heard of it, so it is reported. */
    @Test fun aCallEndingWhileTheBridgeDecidesIsReported() {
        val checking = CountDownLatch(1)
        val resume = CountDownLatch(1)
        bridgeChecking = {
            if (checking.count > 0) {
                checking.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        start(bridged = true)
        admitted = true
        admissible = true
        val c = call()
        add(c)
        assertTrue("the bridge is checking", checking.await(5, TimeUnit.SECONDS))
        elapsedMs += 4_000
        end(c)
        assertEquals(listOf("missed bridge_not_ready 4000 4000"), unforwarded)
        resume.countDown()
        // The bridge moves on to the next call without dialing for the ended one.
        val next = call()
        add(next)
        waitFor("Link dialed for the next call") { sip.dialed.isNotEmpty() }
        assertEquals(1, sip.dialed.size)
        assertSame(offers.last(), bridge?.session?.inbound)
        assertSame(next, offers.last().call)
    }

    /**
     * A call arriving while the bridge still tears down the last one (its SIP hangup unconfirmed) keeps
     * ringing and is offered again once the bridge is free: never declined, never lost.
     */
    @Test fun aCallDuringTheLastCallsTeardownIsOfferedAgainNotDeclined() {
        start(bridged = true)
        admitted = true
        admissible = true
        sip.slowHangup = true
        val first = call()
        add(first)
        waitFor("Link dialed") { sip.dialed.size == 1 }
        sip.dialed.single().remoteRinging()
        waitFor("Link's side rang") { offers.single().taken }
        end(first)
        waitFor("the last call ended, its teardown not yet") { bridge?.session?.endedAtMs != null }
        val next = call(number = "+31687654321")
        add(next)
        waitFor("refused while the bridge finishes") { offers.size == 2 && offers.last().state == LegState.ENDED }
        assertTrue(notes.toString(), "call waiting reason=bridge_busy" in notes)
        verify(next, never()).reject(anyBoolean(), nullable(String::class.java))
        assertEquals(1, sip.dialed.size)
        // Link confirms the hangup: the bridge is free, and the next look offers the call again.
        sip.dialed.single().remoteEnded(HangupCause.NORMAL)
        waitFor("the bridge is free") { bridge?.session == null }
        tick()
        waitFor("Link dialed for the next call") { sip.dialed.size == 2 }
        assertSame(next, offers.last().call)
        assertEquals(3, offers.size)
        verify(next, never()).reject(anyBoolean(), nullable(String::class.java))
    }

    /**
     * The last call's teardown takes seconds: a caller ringing straight back is turned away on every look
     * meanwhile, yet none of that counts as an offer. Noted once, never left, and Link gets it once free.
     */
    @Test fun aLongTeardownNeverUsesUpACallsOffers() {
        start(bridged = true)
        admitted = true
        admissible = true
        sip.slowHangup = true
        val first = call()
        add(first)
        waitFor("Link dialed") { sip.dialed.size == 1 }
        sip.dialed.single().remoteRinging()
        waitFor("Link's side rang") { offers.single().taken }
        end(first)
        waitFor("the last call ended, its teardown not yet") { bridge?.session?.endedAtMs != null }
        notes.clear()
        val next = call(number = "+31687654321")
        add(next)
        waitFor("refused while the bridge finishes") { offers.size == 2 && offers.last().state == LegState.ENDED }
        // Three seconds of teardown, twice as many looks as a call has offers: each refused, none counted.
        val looks = 2 * CellularEndpoint.MAX_OFFERS
        for (look in 1..looks) {
            tick()
            waitFor("refused again ($look)") { offers.size == 2 + look && offers.last().state == LegState.ENDED }
        }
        assertEquals(listOf("call offered attempt=1", "call waiting reason=bridge_busy"), notes)
        verify(next, never()).reject(anyBoolean(), nullable(String::class.java))
        sip.dialed.single().remoteEnded(HangupCause.NORMAL)
        waitFor("the bridge is free") { bridge?.session == null }
        tick()
        waitFor("Link dialed for the next call") { sip.dialed.size == 2 }
        assertSame(next, offers.last().call)
        assertEquals(3 + looks, offers.size)
        verify(next, never()).reject(anyBoolean(), nullable(String::class.java))
    }

    // ------------------------------------------------------------ Endpoints coming and going

    /**
     * Many calls known on one service as their endpoint closes and the service goes: each is handed on, then
     * let go, every one; none read from a table slot another removal shifted.
     */
    @Test fun everyKnownCallIsHandedOnAndLetGo() {
        val ep = start()
        val calls = List(200) { call() }
        calls.forEach(::add)
        ep.close()
        drainMain()
        assertTrue("each followed once its endpoint closed", calls.all { callbacks.getValue(it).size == 1 })
        CellularEndpoint.detachService(service)
        try {
            assertTrue("each let go", calls.all { callbacks.getValue(it).isEmpty() })
        } finally { CellularEndpoint.attachService(service) }
    }

    @Test fun aClosedEndpointOffersNothingAndStopsItsTimer() {
        val ep = start()
        val c = call()
        add(c)
        assertFalse(delayedTasks.isEmpty())
        ep.close()
        drainMain()
        admitted = true
        admissible = true
        tick()
        assertTrue("its timer is gone", delayedTasks.isEmpty())
        advance(2_000)
        assertTrue(offers.isEmpty())
        assertUntouched(c)
    }

    /**
     * A call that arrived while no endpoint ran is adopted by the next one while it still rings, fresh;
     * a call answered or held by hand, an outgoing one, one past its window or one found after a
     * restart never is.
     */
    @Test fun anEndpointStartingAdoptsOnlyAFreshRingingCallItSawArrive() {
        admitted = true
        admissible = true
        val fresh = call()
        add(fresh)
        assertNull(CellularEndpoint.current)
        advance(3_000)
        start()
        assertEquals(1, offers.size)
        assertSame(fresh, offers.single().call)
        assertTrue(notes.toString(), "call adopted reason=no_endpoint" in notes)
        endpoint?.close()
        drainMain()
        end(fresh)
        assertEquals("offered, never dialed, and its endpoint closed", listOf("missed endpoint_closed 3000 3000"), unforwarded)
        unforwarded.clear()

        fun neverAdopted(name: String, setup: () -> Call) {
            offers.clear()
            val c = setup()
            start()
            advance(2_000)
            assertTrue(name, offers.isEmpty())
            verify(c, never()).answer(anyInt())
            verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
            verify(c, never()).disconnect()
            endpoint?.close()
            drainMain()
            end(c)
        }
        neverAdopted("answered") { call().also { add(it); state(it, Call.STATE_ACTIVE) } }
        neverAdopted("held") { call().also { add(it); state(it, Call.STATE_ACTIVE); state(it, Call.STATE_HOLDING) } }
        neverAdopted("outgoing") { call(Call.STATE_DIALING, direction = Call.Details.DIRECTION_OUTGOING).also(::add) }
        neverAdopted("past its window") { call().also { add(it); elapsedMs += CellularEndpoint.REOFFER_WINDOW_MS } }
        neverAdopted("after a restart") { call().also { live += it } }
        assertEquals(0, opened)
        verify(service, never()).setMuted(anyBoolean())
        assertTrue("none of them verified on the paired SIM, none reported", unforwarded.isEmpty())
    }

    /** A closing endpoint hands its waiting call on: the next one offers it while it still rings. */
    @Test fun aWaitingCallOutlivesItsEndpoint() {
        val ep = start()
        val c = call()
        add(c)
        ep.close()
        drainMain()
        admitted = true
        admissible = true
        tick()
        assertTrue(offers.isEmpty())
        start()
        assertEquals(1, offers.size)
        assertSame(c, offers.single().call)
        assertTrue(notes.toString(), "call adopted reason=not_admitted" in notes)
    }

    /**
     * Calls arriving while a closed endpoint still owns a placement Telecom hasn't reported go to that
     * endpoint: the running one sees them too, offers one that rings, and lets go of it as it ends.
     */
    @Test fun aCallReachingAClosedEndpointStillPlacingIsOfferedByTheRunningOne() {
        val old = start()
        admitted = true
        admissible = true
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use {
                    uris.`when`<Uri> { Uri.fromParts("tel", "+31687654321", null) }.thenReturn(mock(Uri::class.java))
                    old.dial("+31687654321", Party(null), null)
                    drainMain()
                }
            }
        }
        verify(telecom).placeCall(any(Uri::class.java), any(Bundle::class.java))
        old.close()
        drainMain()
        start()
        assertSame("the closed endpoint still owns its placement", old, CellularEndpoint.current)
        val c = call()
        add(c)
        assertEquals(1, offers.size)
        assertSame(c, offers.single().call)
        assertTrue(notes.toString(), "call adopted reason=endpoint_closed" in notes)
        end(c)
        assertEquals(LegState.ENDED, offers.single().state)
        assertTrue("no watcher left on it", callbacks.getValue(c).isEmpty())
    }
}

private const val SUBSCRIPTION = 7
private const val START = 1_000_000L
private const val CALL_ID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
