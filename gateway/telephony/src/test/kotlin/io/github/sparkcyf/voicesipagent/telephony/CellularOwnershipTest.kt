// Modified by DigitalPals for Link Gateway, 2026-12-13. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.content.Context
import android.os.Handler
import android.os.Bundle
import android.os.SystemClock
import android.net.Uri
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.Party
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*
import java.util.ArrayDeque
import java.util.concurrent.Executor

/** Real controller/leg callback sequences with a deterministic main queue and audio executor. */
class CellularOwnershipTest {
    private val mainTasks = ArrayDeque<Runnable>()
    private val delayedTasks = ArrayDeque<Runnable>()
    private val audioTasks = ArrayDeque<Runnable>()
    private val callbacks = mutableMapOf<Call, MutableList<Call.Callback>>()
    private val main = mock(Handler::class.java)
    private val context = mock(Context::class.java)
    private val telecom = mock(TelecomManager::class.java)
    private val service = mock(GatewayInCallService::class.java)
    private lateinit var endpoint: CellularEndpoint
    private lateinit var leg: CellularLeg
    private lateinit var call: Call
    private var openCount = 0
    private var openFailure = false
    private var failHandleClose = false
    private var earlyLoss = false
    private var opened: Handle? = null
    private var lost: ((String) -> Unit)? = null
    private var originalMute = false
    private val simAccount = mock(PhoneAccountHandle::class.java)
    private val sim1Account = mock(PhoneAccountHandle::class.java)
    private val unknownSlotAccount = mock(PhoneAccountHandle::class.java)
    private var defaultSim: PhoneAccountHandle? = simAccount
    private var defaultSlot = DefaultSim.SYSTEM
    private var inboundExcluded = emptySet<Int>()
    private val sims = object : SimSlots {
        override fun active() = listOf(SimSlot(0, 1, "Test", simAccount), SimSlot(1, 5, "Other", sim1Account))
        override fun slotOf(account: PhoneAccountHandle?) = when (account) {
            null, unknownSlotAccount -> null; sim1Account -> 1; else -> 0
        }
        override fun defaultAccount() = defaultSim
    }

    private class Handle(private val failClose: Boolean) : CallAudioHandle {
        override val port = mock(MediaPort::class.java)
        var closes = 0
        override fun close() { closes++; if (failClose) error("close failed") }
    }

    @Before fun setup() {
        doAnswer { mainTasks.add(it.getArgument(0)); true }.`when`(main).post(any(Runnable::class.java))
        doAnswer { delayedTasks.add(it.getArgument(0)); true }.`when`(main).postDelayed(any(Runnable::class.java), anyLong())
        doAnswer { delayedTasks.add(it.getArgument(0)); true }.`when`(main)
            .postDelayed(any(Runnable::class.java), any(), anyLong())
        doReturn(context).`when`(context).applicationContext
        doReturn(telecom).`when`(context).getSystemService(TelecomManager::class.java)
        doReturn(mock(TelephonyManager::class.java)).`when`(context).getSystemService(TelephonyManager::class.java)
        val account = mock(PhoneAccount::class.java)
        doReturn(true).`when`(account).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(account).`when`(telecom).getPhoneAccount(any(PhoneAccountHandle::class.java))
        doAnswer { originalMute }.`when`(service).microphoneMuted
        endpoint = CellularEndpoint(context, CallAudioOpener { onLost ->
            openCount++
            lost = onLost
            if (earlyLoss) onLost("socket died during open")
            if (openFailure) error("mode not settled")
            Handle(failHandleClose).also { opened = it }
        }, {}, main, Executor { audioTasks += it }, sims, { defaultSlot }, { inboundExcluded })
        endpoint.setReadiness(true, "ready")
        endpoint.setIncomingCallHandler { leg = it as CellularLeg }
        CellularEndpoint.attachService(service)
        call = makeCall(Call.STATE_RINGING)
    }

    @After fun teardown() {
        endpoint.close()
        drainMain()
        while (audioTasks.isNotEmpty()) { audioTasks.removeFirst().run(); drainMain() }
        while (delayedTasks.isNotEmpty()) { delayedTasks.removeFirst().run(); drainMain() }
        CellularEndpoint.detachService(service)
    }

    @Suppress("DEPRECATION") // Stub the getter used on API 30.
    private fun makeCall(initial: Int, direction: Int = Call.Details.DIRECTION_INCOMING): Call {
        val c = mock(Call::class.java)
        val details = mock(Call.Details::class.java)
        doReturn(initial).`when`(c).state
        doReturn(details).`when`(c).details
        doReturn(direction).`when`(details).callDirection
        doReturn(mock(PhoneAccountHandle::class.java)).`when`(details).accountHandle
        callbacks[c] = mutableListOf()
        doAnswer { callbacks.getValue(c).add(it.getArgument(0)); null }.`when`(c)
            .registerCallback(any(Call.Callback::class.java), eq(main))
        doAnswer { callbacks.getValue(c).remove(it.getArgument<Call.Callback>(0)); null }.`when`(c)
            .unregisterCallback(any(Call.Callback::class.java))
        return c
    }

    @Suppress("DEPRECATION") // Keep the API 30 getter in step with the state callback.
    private fun state(c: Call, value: Int) {
        doReturn(value).`when`(c).state
        callbacks.getValue(c).toList().forEach { it.onStateChanged(c, value) }
    }

    private fun drainMain() { while (mainTasks.isNotEmpty()) mainTasks.removeFirst().run() }
    private fun active() {
        endpoint.onCallAdded(service, call)
        leg.answer(); drainMain()
        state(call, Call.STATE_ACTIVE)
    }
    private fun open() { audioTasks.removeFirst().run(); drainMain() }

    private fun confirmDisconnectBeforeRestore() {
        verify(service, never()).setMuted(false)
        state(call, Call.STATE_DISCONNECTED)
        verify(service).setMuted(false)
        endpoint.onCallRemoved(service, call)
        verify(service, times(1)).setMuted(false)
    }

    @Test fun locallyAnsweredCallIsReleasedWithoutMuteTapOrDisconnect() {
        endpoint.onCallAdded(service, call)
        state(call, Call.STATE_ACTIVE)
        state(call, Call.STATE_ACTIVE) // A duplicate callback must not reclaim the call.
        drainMain()

        assertEquals(LegState.ENDED, leg.state)
        assertEquals(HangupCause.CANCELLED, leg.endCause)
        assertFalse(endpoint.owns(leg))
        assertTrue(endpoint.hasCalls)
        assertTrue(audioTasks.isEmpty())
        assertEquals(0, openCount)
        assertNull(leg.media)
        verify(service, never()).setMuted(anyBoolean())
        verify(call, never()).answer(anyInt())
        verify(call, never()).disconnect()
        verify(call, never()).reject(anyBoolean(), nullable(String::class.java))

        // Later gateway cleanup must leave the released handset call alone.
        leg.hangup(); drainMain()
        endpoint.setReadiness(false, "gateway disabled"); drainMain()
        state(call, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, call)
        assertEquals(HangupCause.CANCELLED, leg.endCause)
        assertFalse(endpoint.hasCalls)
        verify(call, never()).disconnect()
    }

    @Test fun queuedGatewayAnswerAfterLocalAnswerDoesNotReclaimCall() {
        endpoint.onCallAdded(service, call)
        leg.answer() // Gateway acceptance is queued on main, but the user answers first.
        state(call, Call.STATE_ACTIVE)
        drainMain()

        assertEquals(HangupCause.CANCELLED, leg.endCause)
        assertFalse(endpoint.owns(leg))
        assertTrue(audioTasks.isEmpty())
        verify(call, never()).answer(anyInt())
        verify(call, never()).disconnect()
        verify(service, never()).setMuted(anyBoolean())
    }

    @Suppress("DEPRECATION") // Simulate Telecom updating state before delivering its callback.
    @Test fun alreadyActiveCallDoesNotBecomeGatewayOwnedWhenAnswerTaskRuns() {
        endpoint.onCallAdded(service, call)
        leg.answer()
        doReturn(Call.STATE_ACTIVE).`when`(call).state
        drainMain()
        state(call, Call.STATE_ACTIVE)

        assertEquals(HangupCause.CANCELLED, leg.endCause)
        assertTrue(audioTasks.isEmpty())
        verify(call, never()).answer(anyInt())
        verify(call, never()).disconnect()
        verify(service, never()).setMuted(anyBoolean())
    }

    @Test fun hangupCancelsQueuedOpenBeforeTelecomDisconnects() {
        active()
        leg.hangup(HangupCause.NORMAL)
        drainMain()
        open()
        assertEquals(0, openCount)
        assertNull(leg.media)
        verify(call).disconnect()
        confirmDisconnectBeforeRestore()
    }

    @Test fun lateCompletionAfterHangupIsClosedWithoutPublication() {
        active()
        audioTasks.removeFirst().run() // completion is waiting on the main queue
        // A real hangup runs on main while the audio executor is blocked; put it before completion.
        val completion = mainTasks.removeFirst()
        leg.hangup(HangupCause.NORMAL)
        drainMain()
        mainTasks.add(completion)
        drainMain()
        assertEquals(1, opened!!.closes)
        assertNull(leg.media)
    }

    @Test fun hangupCancelsScheduledRetry() {
        openFailure = true
        active(); open()
        assertEquals(1, openCount)
        leg.hangup(HangupCause.NORMAL); drainMain()
        verify(main).removeCallbacksAndMessages(leg)
        delayedTasks.removeFirst().run()
        assertTrue(audioTasks.isEmpty())
        assertEquals(1, openCount)
    }

    @Test fun staleLossFromFailedAttemptDoesNotKillSuccessfulRetry() {
        openFailure = true
        active(); open()
        val oldLost = lost!!
        openFailure = false
        delayedTasks.removeFirst().run()
        open()
        oldLost("late failure"); drainMain()
        assertEquals(LegState.CONNECTED, leg.state)
        assertNotNull(leg.media)
        verify(call, never()).disconnect()
    }

    @Test fun repeatedLossAndThrowingCloseStillRestoreMuteAndEndOnce() {
        failHandleClose = true
        active(); open()
        lost!!("helper died"); lost!!("socket eof"); drainMain()
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(HangupCause.NETWORK_ERROR, leg.endCause)
        assertEquals(1, opened!!.closes)
        verify(call).disconnect()
        confirmDisconnectBeforeRestore()
    }

    @Test fun additionalManualCallStopsOwnedTapAndLeavesForeignCallUntouched() {
        active(); open()
        val manual = makeCall(Call.STATE_ACTIVE, Call.Details.DIRECTION_OUTGOING)
        endpoint.onCallAdded(service, manual)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(1, opened!!.closes)
        verify(call).disconnect()
        verify(manual, never()).disconnect()
        confirmDisconnectBeforeRestore()
        assertTrue(endpoint.hasCalls)
    }

    @Test fun originalUserMuteSurvivesGatewayHangup() {
        originalMute = true
        active(); open()
        leg.hangup(); drainMain()
        state(call, Call.STATE_DISCONNECTED)
        endpoint.onCallRemoved(service, call)
        verify(service, never()).setMuted(anyBoolean())
    }

    @Test fun activeIncomingCallOnRebindIsObservedWithoutBeingClaimed() {
        state(call, Call.STATE_ACTIVE)
        endpoint.onCallAdded(service, call)
        assertTrue(endpoint.hasCalls)
        assertFalse(::leg.isInitialized)
        assertTrue(audioTasks.isEmpty())
        verify(call, never()).disconnect()
        verify(service, never()).setMuted(anyBoolean())
    }

    @Test fun managedVoipCallIsNotClaimedEvenWhenRinging() {
        doReturn(null).`when`(telecom).getPhoneAccount(any(PhoneAccountHandle::class.java))
        endpoint.onCallAdded(service, call)
        assertFalse(::leg.isInitialized)
        assertTrue(endpoint.hasCalls)
        verify(call, never()).disconnect()
    }

    @Test fun readinessLossClosesAudioAndRefusesLaterCompletion() {
        active(); open()
        endpoint.setReadiness(false, "helper unavailable"); drainMain()
        assertEquals(LegState.ENDED, leg.state)
        assertNull(leg.media)
        assertEquals(1, opened!!.closes)
        confirmDisconnectBeforeRestore()
    }

    @Test fun lossBeforeInstallationDiscardsTheReturningHandle() {
        earlyLoss = true
        active(); open()
        assertEquals(LegState.ENDED, leg.state)
        assertNull(leg.media)
        assertEquals(1, opened!!.closes)
        verify(call).disconnect()
    }

    @Test fun cancelledPlacementDisconnectsItsLateCallWithoutOpeningAudio() {
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use {
                    val number = "5551234567"
                    val uri = mock(Uri::class.java)
                    doReturn(number).`when`(uri).schemeSpecificPart
                    uris.`when`<Uri> { Uri.fromParts("tel", number, null) }.thenReturn(uri)
                    val outgoing = endpoint.dial(number, Party(null))
                    drainMain()
                    verify(telecom).placeCall(eq(uri), any(Bundle::class.java))
                    outgoing.hangup(HangupCause.CANCELLED); drainMain()
                    assertEquals(LegState.ENDED, outgoing.state)
                    val late = makeCall(Call.STATE_DIALING, Call.Details.DIRECTION_OUTGOING)
                    val details = late.details
                    doReturn(uri).`when`(details).handle
                    endpoint.onCallAdded(service, late)
                    verify(late).disconnect()
                    assertTrue(audioTasks.isEmpty())
                    verify(service, never()).setMuted(anyBoolean())
                }
            }
        }
    }

    private fun selectPixel(subscription: Int = 5, denyAudio: Boolean = true, admitted: () -> Boolean = { true }) {
        endpoint.close()
        drainMain()
        endpoint = CellularEndpoint(context, CallAudioOpener { onLost ->
            openCount++
            lost = onLost
            if (denyAudio) throw SecurityException()
            Handle(false).also { opened = it }
        }, {}, main, Executor { audioTasks += it }, sims, subscription = subscription, admitted = admitted)
        endpoint.setReadiness(true, "ready")
        endpoint.setIncomingCallHandler { leg = it as CellularLeg }
    }

    private fun pixelCall(c: Call): Call {
        val details = c.details
        doReturn(sim1Account).`when`(details).accountHandle
        return c
    }

    private fun outgoingCall(number: String, account: PhoneAccountHandle = sim1Account): Call {
        val c = makeCall(Call.STATE_DIALING, Call.Details.DIRECTION_OUTGOING)
        val details = c.details
        val uri = mock(Uri::class.java)
        doReturn(number).`when`(uri).schemeSpecificPart
        doReturn(uri).`when`(details).handle
        doReturn(account).`when`(details).accountHandle
        return c
    }

    private fun pendingPixelDial(check: (CellularLeg, Call) -> Unit) {
        selectPixel(denyAudio = false)
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use {
                    val late = outgoingCall("1233")
                    val uri = late.details.handle
                    uris.`when`<Uri> { Uri.fromParts("tel", "1233", null) }.thenReturn(uri)
                    val outgoing = endpoint.dial("1233", Party(null)) as CellularLeg
                    drainMain()
                    verify(telecom).placeCall(eq(uri), any(Bundle::class.java))
                    check(outgoing, late)
                    assertEquals(LegState.ENDED, outgoing.state)
                    verify(telecom, times(1)).placeCall(any(Uri::class.java), any(Bundle::class.java))
                    verify(service, never()).setMuted(anyBoolean())
                    assertTrue(audioTasks.isEmpty())
                }
            }
        }
    }

    // Exercise the same dispatch as Telecom, including lookup after shutdown.
    private fun deliver(c: Call, source: GatewayInCallService = service) {
        doCallRealMethod().`when`(source).onCallAdded(c)
        source.onCallAdded(c)
    }

    @Test fun shutdownDisconnectsOnlyTheLatePixelDialOnce() = pendingPixelDial { outgoing, late ->
        outgoing.hangup(HangupCause.CANCELLED)
        drainMain()
        endpoint.close()
        drainMain()
        val manual = outgoingCall("1234")
        val other = outgoingCall("1233", simAccount)
        val incoming = pixelCall(makeCall(Call.STATE_RINGING))
        for (c in listOf(manual, other, incoming)) {
            deliver(c)
            verify(c, never()).disconnect()
            verify(c, never()).reject(anyBoolean(), nullable(String::class.java))
        }
        deliver(late)
        deliver(late)
        verify(late, times(1)).disconnect()
        assertTrue(callbacks.getValue(late).isEmpty())
        assertFalse(endpoint.hasCalls)
        assertNull(CellularEndpoint.current)
    }

    @Test fun latePixelDialCanArriveBeforePostedShutdownCleanup() = pendingPixelDial { _, late ->
        endpoint.close()
        deliver(late)
        drainMain()
        verify(late, times(1)).disconnect()
        assertNull(CellularEndpoint.current)
    }

    @Test fun latePixelDialBetweenCancellationAndShutdownDisconnectsOnce() = pendingPixelDial { outgoing, late ->
        outgoing.hangup(HangupCause.CANCELLED)
        deliver(late)
        endpoint.close()
        drainMain()
        verify(late, times(1)).disconnect()
        assertTrue(callbacks.getValue(late).isEmpty())
    }

    @Test fun replacementCannotTakeOverPendingPixelDial() = pendingPixelDial { _, late ->
        selectPixel(denyAudio = false)
        val replacement = mock(GatewayInCallService::class.java)
        CellularEndpoint.attachService(replacement)
        try {
            val next = endpoint.dial("1233", Party(null))
            drainMain()
            assertEquals(HangupCause.BUSY, next.endCause)
            deliver(late) // stale service
            verify(late, never()).disconnect()
            deliver(late, replacement)
            verify(late, times(1)).disconnect()
            verify(replacement, never()).setMuted(anyBoolean())
            delayedTasks.removeFirst().run()
            drainMain()
            assertSame(endpoint, CellularEndpoint.current)
        } finally {
            CellularEndpoint.detachService(replacement)
        }
    }

    @Test fun shutdownReleasesUnreportedDialAtOriginalTimeout() = pendingPixelDial { _, late ->
        endpoint.close()
        drainMain()
        delayedTasks.removeFirst().run()
        drainMain()
        assertNull(CellularEndpoint.current)
        assertFalse(endpoint.hasCalls)
        deliver(late)
        verify(late, never()).disconnect()
    }

    private fun activePixel() {
        selectPixel(denyAudio = false)
        pixelCall(call)
        active(); open()
        verify(service).setMuted(true)
        assertTrue(endpoint.canTap(leg))
    }

    @Test fun pixelAudioLossKeepsMuteUntilTelecomConfirmsEvenIfHangupThrows() {
        activePixel()
        doThrow(IllegalStateException()).`when`(call).disconnect()
        lost!!("audio unavailable")
        drainMain()
        assertEquals(LegState.ENDED, leg.state)
        assertNull(leg.media)
        assertEquals(1, opened!!.closes)
        verify(call).disconnect()
        assertTrue(endpoint.hasCalls)
        state(call, Call.STATE_ACTIVE)
        delayedTasks.removeFirst().run()
        verify(call, times(2)).disconnect()
        assertTrue(delayedTasks.isEmpty())
        state(call, Call.STATE_DISCONNECTING)
        confirmDisconnectBeforeRestore()
        assertFalse(endpoint.hasCalls)
    }

    @Test fun removalWhileStillActiveCannotRestoreMuteOrRetryOnAStaleCall() {
        activePixel()
        doThrow(IllegalStateException()).`when`(call).disconnect()
        lost!!("audio unavailable")
        drainMain()
        val stale = callbacks.getValue(call).single()
        endpoint.onCallRemoved(service, call)
        delayedTasks.removeFirst().run()
        stale.onStateChanged(call, Call.STATE_DISCONNECTED)
        verify(call, times(1)).disconnect()
        verify(service, never()).setMuted(false)
    }

    @Test fun pixelRejectsWaitingCallWithoutInterruptingTheOwner() {
        activePixel()
        val waiting = pixelCall(makeCall(Call.STATE_RINGING))
        endpoint.onCallAdded(service, waiting)
        verify(waiting).reject(false, null)
        callbacks.getValue(waiting).toList().forEach { it.onDetailsChanged(waiting, waiting.details) }
        for (next in listOf(Call.STATE_RINGING, Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED)) {
            state(waiting, next)
            assertTrue(endpoint.canTap(leg))
            assertEquals(LegState.CONNECTED, leg.state)
            assertEquals(0, opened!!.closes)
        }
        endpoint.onCallRemoved(service, waiting)
        verify(call, never()).disconnect()
        verify(service, never()).setMuted(false)
        assertEquals(1, openCount)
        confirmDisconnectBeforeRestore()
    }

    @Test fun waitingCallThatActuallyConnectsStillStopsTheDigitalTap() {
        activePixel()
        val waiting = pixelCall(makeCall(Call.STATE_RINGING))
        endpoint.onCallAdded(service, waiting)
        state(waiting, Call.STATE_ACTIVE)
        verify(call).disconnect()
        verify(waiting, never()).disconnect()
        assertEquals(1, opened!!.closes)
        verify(service, never()).setMuted(false)
    }

    @Test fun selectedSubscriptionOnlyAndWithheldCallerNeverLeaks() {
        selectPixel()
        val other = makeCall(Call.STATE_RINGING)
        val otherDetails = other.details
        doReturn(simAccount).`when`(otherDetails).accountHandle
        endpoint.onCallAdded(service, other)
        assertFalse(::leg.isInitialized)
        endpoint.onCallRemoved(service, other)
        val uri = mock(Uri::class.java)
        doReturn("+31612345678").`when`(uri).schemeSpecificPart
        val callDetails = call.details
        doReturn(uri).`when`(callDetails).handle
        doReturn(sim1Account).`when`(callDetails).accountHandle
        doReturn(TelecomManager.PRESENTATION_RESTRICTED).`when`(callDetails).handlePresentation
        endpoint.onCallAdded(service, call)
        assertNull(leg.line)
        assertEquals("restricted", leg.remote.number)
        assertTrue(audioTasks.isEmpty())
        leg.answer()
        drainMain()
        verify(call).answer(anyInt())
        assertTrue(audioTasks.isEmpty())
        state(call, Call.STATE_ACTIVE)
        open()
        assertEquals(1, openCount)
        assertTrue(audioTasks.isEmpty())
        assertTrue(delayedTasks.isEmpty())
        verify(call).disconnect()
        assertNull(leg.media)
    }

    /** The supervised trial's one-caller limit is retired: any caller on the selected SIM, also a withheld one. */
    @Test fun anyCallerOnTheSelectedSimIsAnswered() {
        selectPixel()
        val digits = mock(Uri::class.java)
        val details = call.details
        doReturn(sim1Account).`when`(details).accountHandle
        doReturn(digits).`when`(details).handle
        doReturn(TelecomManager.PRESENTATION_ALLOWED).`when`(details).handlePresentation
        doReturn("+31687654321").`when`(digits).schemeSpecificPart
        assertTrue(endpoint.mayAnswer(call))
        doReturn(TelecomManager.PRESENTATION_RESTRICTED).`when`(details).handlePresentation
        assertTrue(endpoint.mayAnswer(call))
        endpoint.onCallAdded(service, call)
        assertTrue(::leg.isInitialized)
        // The checks that stay: another SIM's account, or Link's admission gone, is still refused.
        doReturn(simAccount).`when`(details).accountHandle
        assertFalse(endpoint.mayAnswer(call))
        doReturn(sim1Account).`when`(details).accountHandle
        selectPixel { false }
        assertFalse(endpoint.mayAnswer(call))
    }

    @Test fun selectedAccountOverridesNeitherMissingSimNorExpiredAdmission() {
        selectPixel(99)
        val missing = endpoint.dial("1233", Party(null))
        drainMain()
        assertEquals(HangupCause.UNAVAILABLE, missing.endCause)
        var ready = true
        selectPixel { ready }
        val override = endpoint.dial("1233", Party(null), line = 0)
        val race = endpoint.dial("1233", Party(null))
        ready = false
        drainMain()
        assertEquals(HangupCause.FORBIDDEN, override.endCause)
        assertEquals(HangupCause.UNAVAILABLE, race.endCause)
        verify(telecom, never()).placeCall(any(Uri::class.java), any(Bundle::class.java))
    }

    @Test fun selectedAccountIsExplicitAndAChangedAccountEndsTheCall() {
        selectPixel()
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use { bundles ->
                    val uri = mock(Uri::class.java)
                    doReturn("1233").`when`(uri).schemeSpecificPart
                    uris.`when`<Uri> { Uri.fromParts("tel", "1233", null) }.thenReturn(uri)
                    val outgoing = endpoint.dial("1233", Party(null))
                    drainMain()
                    verify(bundles.constructed().single()).putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim1Account)
                    verify(telecom).placeCall(eq(uri), any(Bundle::class.java))
                    val wrong = makeCall(Call.STATE_DIALING, Call.Details.DIRECTION_OUTGOING)
                    val wrongDetails = wrong.details
                    doReturn(uri).`when`(wrongDetails).handle
                    doReturn(simAccount).`when`(wrongDetails).accountHandle
                    endpoint.onCallAdded(service, wrong)
                    drainMain()
                    verify(wrong).disconnect()
                    assertEquals(HangupCause.UNAVAILABLE, outgoing.endCause)
                    assertTrue(audioTasks.isEmpty())
                }
            }
        }
    }

    @Test fun inboundLegReportsItsSimSlot() {
        endpoint.onCallAdded(service, call)
        assertEquals(0, leg.line)
    }

    @Test fun incomingCallOnExcludedSlotIsLeftToThePhoneApp() {
        inboundExcluded = setOf(0)
        endpoint.onCallAdded(service, call)
        assertFalse(::leg.isInitialized)
        verify(call, never()).answer(anyInt())
        verify(service, never()).setMuted(anyBoolean())
    }

    @Test fun unknownSlotIsLeftAloneOnlyWhileASimIsExcluded() {
        val details = call.details
        doReturn(unknownSlotAccount).`when`(details).accountHandle
        inboundExcluded = setOf(1)
        endpoint.onCallAdded(service, call)
        assertFalse(::leg.isInitialized)

        inboundExcluded = emptySet()
        val second = makeCall(Call.STATE_RINGING)
        val secondDetails = second.details
        doReturn(unknownSlotAccount).`when`(secondDetails).accountHandle
        endpoint.onCallRemoved(service, call)
        endpoint.onCallAdded(service, second)
        assertNull(leg.line)
    }

    @Test fun incomingCallOnOtherSlotIsStillTakenOver() {
        inboundExcluded = setOf(1)
        endpoint.onCallAdded(service, call)
        assertEquals(0, leg.line)
    }

    @Test fun missingSlotOrDefaultSimRefusesPlacement() {
        val unknown = endpoint.dial("5551234567", Party(null), line = 2)
        drainMain()
        assertEquals(HangupCause.UNAVAILABLE, unknown.endCause)
        defaultSim = null
        val noDefault = endpoint.dial("5551234567", Party(null))
        drainMain()
        assertEquals(HangupCause.UNAVAILABLE, noDefault.endCause)
        verify(telecom, never()).placeCall(any(Uri::class.java), any(Bundle::class.java))
        assertFalse(endpoint.hasCalls)
    }

    @Test fun configuredDefaultSlotRefusesWithoutFallingBack() {
        defaultSlot = DefaultSim.REFUSE
        val refused = endpoint.dial("5551234567", Party(null))
        drainMain()
        assertEquals(HangupCause.UNAVAILABLE, refused.endCause)
        defaultSlot = 2 // no SIM there; the system default must not be used instead
        val missing = endpoint.dial("5551234567", Party(null))
        drainMain()
        assertEquals(HangupCause.UNAVAILABLE, missing.endCause)
        verify(telecom, never()).placeCall(any(Uri::class.java), any(Bundle::class.java))
    }

    @Test fun configuredDefaultSlotSelectsItsAccount() {
        defaultSlot = 1
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use { bundles ->
                    uris.`when`<Uri> { Uri.fromParts(anyString(), anyString(), any()) }.thenReturn(mock(Uri::class.java))
                    endpoint.dial("5551234567", Party(null))
                    drainMain()
                    verify(bundles.constructed().single()).putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim1Account)
                    verify(telecom).placeCall(any(Uri::class.java), any(Bundle::class.java))
                }
            }
        }
    }

    @Test fun permissionRevocationBeforeQueuedPlacementRefusesCall() {
        val outgoing = endpoint.dial("5551234567", Party(null))
        doReturn(android.content.pm.PackageManager.PERMISSION_DENIED).`when`(context)
            .checkSelfPermission(android.Manifest.permission.CALL_PHONE)
        drainMain()
        assertEquals(LegState.ENDED, outgoing.state)
        assertEquals(HangupCause.FORBIDDEN, outgoing.endCause)
        verify(telecom, never()).placeCall(any(Uri::class.java), any(Bundle::class.java))
        assertFalse(endpoint.hasCalls)
    }

    @Test fun disconnectingInvalidatesAudioBeforeDisconnected() {
        active(); open()
        state(call, Call.STATE_DISCONNECTING)
        assertNull(leg.media)
        assertEquals(1, opened!!.closes)
        confirmDisconnectBeforeRestore()
        assertEquals(LegState.ENDED, leg.state)
    }

    @Test fun holdStopsOwnedCallAndCancelsAudio() {
        active(); open()
        state(call, Call.STATE_HOLDING)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(1, opened!!.closes)
        assertNull(leg.media)
        verify(call).disconnect()
        confirmDisconnectBeforeRestore()
    }

    @Test fun exhaustedRetriesEndCallAndRestoreMute() {
        openFailure = true
        active(); open()
        repeat(4) { delayedTasks.removeFirst().run(); open() }
        assertEquals(5, openCount)
        assertEquals(LegState.ENDED, leg.state)
        assertTrue(delayedTasks.isEmpty())
        verify(call).disconnect()
        confirmDisconnectBeforeRestore()
    }

    @Test fun disconnectFailureCannotPreventAudioCleanupOrLegTermination() {
        active(); open()
        doThrow(IllegalStateException("Telecom disconnected")).`when`(call).disconnect()
        lost!!("helper lost"); drainMain()
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(1, opened!!.closes)
        confirmDisconnectBeforeRestore()
    }

    @Test fun muteRestoreFailureCannotPreventLegTermination() {
        active(); open()
        doThrow(IllegalStateException("service disconnected")).`when`(service).setMuted(false)
        lost!!("helper lost"); drainMain()
        confirmDisconnectBeforeRestore()
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(1, opened!!.closes)
        verify(call).disconnect()
    }

    @Test fun serviceLossFinishesLegAlreadyWaitingForDisconnect() {
        active(); open()
        leg.hangup(); drainMain()
        CellularEndpoint.detachService(service)
        verify(service, never()).setMuted(false)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(1, opened!!.closes)
        assertFalse(endpoint.hasCalls)
    }

    @Test fun oldServiceCallbacksCannotClearReplacementCalls() {
        active(); open()
        val replacement = mock(GatewayInCallService::class.java)
        CellularEndpoint.attachService(replacement)
        assertEquals(LegState.ENDED, leg.state)
        val manual = makeCall(Call.STATE_ACTIVE, Call.Details.DIRECTION_OUTGOING)
        endpoint.onCallAdded(replacement, manual)
        endpoint.onCallRemoved(service, manual)
        CellularEndpoint.detachService(service)
        assertTrue(endpoint.hasCalls)
        assertTrue(CellularEndpoint.isInCallServiceBound)
        verify(manual, never()).disconnect()
        CellularEndpoint.detachService(replacement)
    }

    @Test fun dialerBindingDuringCallDoesNotReplaceOwnerOrOpenDuplicateAudio() {
        val dialer = mock(GatewayInCallService::class.java)
        CellularEndpoint.attachManagedService(service, false)
        try {
            active(); open()
            endpoint.setPreferredDialerService(true); drainMain()
            CellularEndpoint.attachManagedService(dialer, true)
            val duplicate = makeCall(Call.STATE_ACTIVE)
            endpoint.onCallAdded(dialer, duplicate)
            assertEquals(LegState.CONNECTED, leg.state)
            assertEquals(0, opened!!.closes)
            assertEquals(1, openCount)
            verify(call, never()).disconnect()
            verify(duplicate, never()).disconnect()
            state(call, Call.STATE_DISCONNECTED)
            endpoint.onCallRemoved(service, call)
            endpoint.setPreferredDialerService(true); drainMain()
            val manual = makeCall(Call.STATE_ACTIVE, Call.Details.DIRECTION_OUTGOING)
            endpoint.onCallAdded(dialer, manual)
            assertTrue(endpoint.hasCalls)
            assertEquals(1, openCount)
            verify(manual, never()).disconnect()
        } finally {
            CellularEndpoint.detachManagedService(dialer)
            CellularEndpoint.detachManagedService(service)
            endpoint.setPreferredDialerService(false); drainMain()
        }
    }
}
