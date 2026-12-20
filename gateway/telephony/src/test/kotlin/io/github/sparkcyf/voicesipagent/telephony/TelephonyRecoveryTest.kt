// Modified by DigitalPals for Link Gateway, 2026-12-12. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.Party
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*

/** Crash and restart fault simulations for surviving calls and pending dials. */
class TelephonyRecoveryTest {
    private val mainTasks = ArrayDeque<Runnable>()
    private val delayedTasks = ArrayDeque<Runnable>()
    private val audioTasks = ArrayDeque<Runnable>()
    private val callbacks = mutableMapOf<Call, MutableList<Call.Callback>>()
    private val main = mock(Handler::class.java)
    private val context = mock(Context::class.java)
    private val telecom = mock(TelecomManager::class.java)
    private val service = mock(GatewayInCallService::class.java)
    private val simAccount = mock(PhoneAccountHandle::class.java)
    private val sims = object : SimSlots {
        override fun active() = listOf(SimSlot(0, 7, "Selected", simAccount))
        override fun slotOf(account: PhoneAccountHandle?) = if (account == simAccount) 0 else null
        override fun defaultAccount() = simAccount
    }
    private var openCount = 0
    private var endpoint: CellularEndpoint? = null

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
    }

    @After fun teardown() {
        endpoint?.close()
        drainMain()
        while (audioTasks.isNotEmpty()) { audioTasks.removeFirst().run(); drainMain() }
        while (delayedTasks.isNotEmpty()) { delayedTasks.removeFirst().run(); drainMain() }
        CellularEndpoint.detachService(service)
    }

    private fun drainMain() { while (mainTasks.isNotEmpty()) mainTasks.removeFirst().run() }

    @Suppress("DEPRECATION")
    private fun makeCall(initial: Int, direction: Int, number: String = "+31612345678"): Call {
        val c = mock(Call::class.java)
        val details = mock(Call.Details::class.java)
        val uri = mock(Uri::class.java)
        doReturn(initial).`when`(c).state
        doReturn(details).`when`(c).details
        doReturn(direction).`when`(details).callDirection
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

    private fun startEndpoint(): CellularEndpoint {
        val ep = CellularEndpoint(context, CallAudioOpener {
            openCount++
            object : CallAudioHandle {
                override val port = mock(MediaPort::class.java)
                override fun close() = Unit
            }
        }, {}, main, Executor { audioTasks += it }, sims, subscription = 7, admitted = { true })
        ep.setReadiness(true, "ready")
        endpoint = ep
        return ep
    }

    @Test fun survivingCallAfterCrashBlocksNewIncomingAndOutgoingCallsUntilEnded() {
        val surviving = makeCall(Call.STATE_ACTIVE, Call.Details.DIRECTION_OUTGOING)
        doReturn(listOf(surviving)).`when`(service).calls
        doReturn(true).`when`(telecom).isInCall

        val ep = startEndpoint()
        var claimed = 0
        ep.setIncomingCallHandler { claimed++ }

        // Even before the startup reconciliation task runs on main, a new incoming call
        // must see the surviving call and stay with the phone app without opening audio.
        val incoming = makeCall(Call.STATE_RINGING, Call.Details.DIRECTION_INCOMING)
        doReturn(listOf(surviving, incoming)).`when`(service).calls
        ep.onCallAdded(service, incoming)
        assertEquals(0, claimed)
        assertTrue(ep.hasCalls)
        assertEquals(0, openCount)
        verify(surviving, never()).disconnect()
        verify(incoming, never()).answer(anyInt())
        verify(incoming, never()).disconnect()
        verify(incoming, never()).reject(anyBoolean(), nullable(String::class.java))
        verify(service, never()).setMuted(anyBoolean())

        // Outbound call from Link must get BUSY without touching Telecom.
        val outbound = ep.dial("1233", Party(null))
        drainMain()
        assertEquals(LegState.ENDED, outbound.state)
        assertEquals(HangupCause.BUSY, outbound.endCause)
        verify(telecom, never()).placeCall(any(Uri::class.java), any(Bundle::class.java))

        // Both pre-existing calls end: the line clears and normal incoming calling resumes.
        state(incoming, Call.STATE_DISCONNECTED)
        ep.onCallRemoved(service, incoming)
        assertTrue(ep.hasCalls)
        state(surviving, Call.STATE_DISCONNECTED)
        ep.onCallRemoved(service, surviving)
        doReturn(emptyList<Call>()).`when`(service).calls
        doReturn(false).`when`(telecom).isInCall
        assertFalse(ep.hasCalls)

        val fresh = makeCall(Call.STATE_RINGING, Call.Details.DIRECTION_INCOMING)
        ep.onCallAdded(service, fresh)
        assertEquals(1, claimed)
    }

    @Test fun lateCancelledDialAfterCrashDisconnectsOnlyThatCallOnce() {
        doReturn(emptyList<Call>()).`when`(service).calls
        doReturn(false).`when`(telecom).isInCall
        val ep = startEndpoint()
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use {
                    val late = makeCall(Call.STATE_DIALING, Call.Details.DIRECTION_OUTGOING, "1233")
                    val uri = late.details.handle
                    uris.`when`<Uri> { Uri.fromParts("tel", "1233", null) }.thenReturn(uri)
                    val outgoing = ep.dial("1233", Party(null))
                    drainMain()
                    verify(telecom, times(1)).placeCall(eq(uri), any(Bundle::class.java))
                    ep.close()
                    drainMain()
                    doCallRealMethod().`when`(service).onCallAdded(late)
                    service.onCallAdded(late)
                    service.onCallAdded(late)
                    verify(late, times(1)).disconnect()
                    assertEquals(LegState.ENDED, outgoing.state)
                    assertEquals(0, openCount)
                    assertTrue(audioTasks.isEmpty())
                    verify(service, never()).setMuted(anyBoolean())
                }
            }
        }
    }
}
