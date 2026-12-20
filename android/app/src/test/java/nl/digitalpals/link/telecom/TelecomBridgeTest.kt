package nl.digitalpals.link.telecom

import android.app.Application
import android.os.ParcelUuid
import android.telecom.DisconnectCause
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.call.TelecomCaller
import nl.digitalpals.link.call.TelecomPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The bridge against a stand-in for Core-Telecom that keeps the platform's rules: a self-managed
 * call is disconnected only with LOCAL, REMOTE, MISSED or REJECTED (CallControl throws for any
 * other cause), and Android rings one self-managed call at a time. Numbers are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TelecomBridgeTest {
    private val allowed = setOf(DisconnectCause.LOCAL, DisconnectCause.REMOTE, DisconnectCause.MISSED, DisconnectCause.REJECTED)

    /** Core-Telecom as the platform runs it: what happened, in order ("add A", "disconnect 2 A", "gone A"). */
    private inner class FakeCalls : TelecomBridge.CallAdder {
        val events = mutableListOf<String>()

        /** Telecom takes this long to disconnect a call. */
        var disconnectMs = 50L

        /** Set: a disconnect that never answers. */
        var stuck: CompletableDeferred<Unit>? = null

        override suspend fun addCall(
            attributes: CallAttributesCompat,
            onAnswer: suspend (Int) -> Unit,
            onDisconnect: suspend (DisconnectCause) -> Unit,
            onSetActive: suspend () -> Unit,
            onSetInactive: suspend () -> Unit,
            block: CallControlScope.() -> Unit,
        ) {
            val name = attributes.displayName.toString()
            events += "add $name"
            try {
                coroutineScope { Control(this, name).block() }
            } finally {
                events += "gone $name"
            }
        }

        private inner class Control(scope: CoroutineScope, private val name: String) : CallControlScope, CoroutineScope by scope {
            override fun getCallId(): ParcelUuid = ParcelUuid(UUID(0, 1))
            override suspend fun setActive(): CallControlResult = CallControlResult.Success()
            override suspend fun setInactive(): CallControlResult = CallControlResult.Success()
            override suspend fun answer(callType: Int): CallControlResult = CallControlResult.Success()
            override suspend fun disconnect(disconnectCause: DisconnectCause): CallControlResult {
                // As android.telecom.CallControl.disconnect.
                require(disconnectCause.code in allowed) { "invalid disconnect cause ${disconnectCause.code}" }
                events += "disconnect ${disconnectCause.code} $name"
                stuck?.await()
                delay(disconnectMs)
                return CallControlResult.Success()
            }
            override suspend fun requestEndpointChange(endpoint: CallEndpointCompat): CallControlResult = CallControlResult.Success()
            override val currentCallEndpoint: Flow<CallEndpointCompat> = emptyFlow()
            override val availableEndpoints: Flow<List<CallEndpointCompat>> = emptyFlow()
            override val isMuted: Flow<Boolean> = emptyFlow()
        }
    }

    private val callbacks = object : TelecomPort.Callbacks {
        override suspend fun onAnswer() = Unit
        override suspend fun onDisconnect() = Unit
        override fun onMuteChanged(muted: Boolean) = Unit
    }

    private val callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"

    @Test
    fun everyEndReachesTelecomWithACauseItTakes() = runTest {
        val causes = listOf(
            TelecomPort.LOCAL to DisconnectCause.LOCAL,
            TelecomPort.REMOTE to DisconnectCause.REMOTE,
            TelecomPort.REJECTED to DisconnectCause.REJECTED,
            TelecomPort.MISSED to DisconnectCause.MISSED,
            // Another phone or the assistant took the call: not missed.
            TelecomPort.ANSWERED_ELSEWHERE to DisconnectCause.REMOTE,
            TelecomPort.BUSY to DisconnectCause.REMOTE,
            TelecomPort.ERROR to DisconnectCause.LOCAL,
        )
        for ((cause, sent) in causes) {
            val calls = FakeCalls()
            val bridge = TelecomBridge(backgroundScope, calls)
            bridge.addIncoming(callId, TelecomCaller("Anna de Vries", "+31612345678"), callbacks)
            runCurrent()
            bridge.disconnect(callId, cause)
            advanceTimeBy(1_000)
            assertEquals("cause $cause", listOf("add Anna de Vries", "disconnect $sent Anna de Vries", "gone Anna de Vries"), calls.events)
            assertTrue(sent in allowed)
        }
    }

    @Test
    fun aStaleTelecomCallIsClosedWithACauseItTakes() = runTest {
        val calls = FakeCalls()
        val bridge = TelecomBridge(backgroundScope, calls)
        bridge.addIncoming(callId, TelecomCaller("Ring 1", "+31612345678"), callbacks)
        runCurrent()
        bridge.close(callbacks, TelecomPort.ANSWERED_ELSEWHERE)
        advanceTimeBy(1_000)
        assertEquals(listOf("add Ring 1", "disconnect ${DisconnectCause.REMOTE} Ring 1", "gone Ring 1"), calls.events)
    }

    @Test
    fun thePutThroughsTelecomCallIsAddedOnlyOnceTheFirstRingsIsGone() = runTest {
        // CallManager closes the first ring's Telecom call and adds the put-through's at once: Android
        // rings one self-managed call at a time, so the second waits until the first is really gone.
        val calls = FakeCalls()
        val bridge = TelecomBridge(backgroundScope, calls)
        bridge.addIncoming(callId, TelecomCaller("Ring 1", "+31612345678"), callbacks)
        runCurrent()
        val second = object : TelecomPort.Callbacks by callbacks {}
        bridge.disconnect(callId, TelecomPort.ANSWERED_ELSEWHERE)
        bridge.addIncoming(callId, TelecomCaller("Ring 2", "+31612345678"), second)
        advanceTimeBy(1_000)
        assertEquals(
            listOf("add Ring 1", "disconnect ${DisconnectCause.REMOTE} Ring 1", "gone Ring 1", "add Ring 2"),
            calls.events,
        )
        // The put-through's own call is the one the bridge now has.
        bridge.disconnect(callId, TelecomPort.REJECTED)
        advanceTimeBy(1_000)
        assertEquals(listOf("disconnect ${DisconnectCause.REJECTED} Ring 2", "gone Ring 2"), calls.events.drop(4))
    }

    @Test
    fun aDisconnectThatNeverAnswersHoldsTheNextCallOnlyBriefly() = runTest {
        val calls = FakeCalls()
        calls.stuck = CompletableDeferred()
        val bridge = TelecomBridge(backgroundScope, calls)
        bridge.addIncoming(callId, TelecomCaller("Ring 1", "+31612345678"), callbacks)
        runCurrent()
        bridge.disconnect(callId, TelecomPort.ANSWERED_ELSEWHERE)
        bridge.addIncoming(callId, TelecomCaller("Ring 2", "+31612345678"), object : TelecomPort.Callbacks by callbacks {})
        advanceTimeBy(TelecomBridge.END_WAIT_MS - 1)
        assertTrue("add Ring 2" !in calls.events)
        advanceTimeBy(2)
        assertTrue("add Ring 2" in calls.events)
    }
}
