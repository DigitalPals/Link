package nl.digitalpals.link.call

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.domain.CallKey
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.PushDedupe
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.sip.SipConfig
import nl.digitalpals.link.ui.CallActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The ringing notification's buttons against the call manager (contract 4.2, Rings): a button of
 * the first ring's notification, still held when the put-through's notification is posted, does
 * nothing to the put-through. Numbers are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationActionsTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
    private val base = 1_796_936_645_000L

    @Test
    fun soundStateDetectsMissingAndSilentChannels() = runTest {
        val host = AndroidCallHost(context, CallNotifications(context))
        assertEquals("channel_off", host.ringSoundState())
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CallNotifications.CHANNEL_INCOMING, "Calls", NotificationManager.IMPORTANCE_HIGH)
        channel.setSound(null, null)
        manager.createNotificationChannel(channel)
        assertEquals("channel_silent", host.ringSoundState())
    }

    private fun TestScope.ringing(): Pair<CallManager, CallManagerTest.FakeBackend> {
        val backend = CallManagerTest.FakeBackend(SipConfig("10.42.0.40", 5060, "dev-x", "pw", "link", listOf("tcp", "udp")))
        val manager = CallManager(
            scope = backgroundScope,
            backend = { backend },
            sip = CallManagerTest.FakeSip(),
            telecom = CallManagerTest.FakeTelecom(),
            host = CallManagerTest.FakeHost(),
            dedupe = PushDedupe(),
            saveDedupe = {},
            clock = { base + testScheduler.currentTime },
        )
        manager.onPush(push("1", screened = false))
        runCurrent()
        return manager to backend
    }

    private fun push(ring: String, screened: Boolean, sentAtMs: Long = base) = PushMessage.parse(
        mapOf("v" to "1", "kind" to "call.incoming", "call_id" to callId, "expires_at" to "${sentAtMs / 1000 + 20}", "sent_at_ms" to "$sentAtMs", "ring" to ring) +
            (if (screened) mapOf("screened" to "1") else emptyMap()),
    )!!

    private fun buttons(ui: CallUi): Map<String, PendingIntent> =
        CallNotifications(context).build(ui).actions.orEmpty().associate { shadowOf(it.actionIntent).savedIntent.action!! to it.actionIntent }

    /** What pressing [button] delivers. */
    private fun fired(button: PendingIntent): Intent = shadowOf(button).savedIntent

    @Test
    fun theFirstRingsHeldDeclineDoesNothingToThePutThrough() = runTest {
        val (manager, backend) = ringing()
        val first = buttons(manager.call.value!!)
        manager.onPush(push("2", screened = true, sentAtMs = base + 2_000))
        runCurrent()
        assertEquals(2, manager.call.value!!.ring)
        val second = buttons(manager.call.value!!)
        // The first ring's Decline, pressed now: still the first ring's, so nothing is sent and the put-through rings on.
        CallActionReceiver.act(manager, fired(first.getValue(CallActionReceiver.ACTION_DECLINE)))
        runCurrent()
        assertTrue(backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, manager.call.value!!.phase)
        // Each ring has its own PendingIntent: posting the put-through's never rewrote the first ring's.
        assertNotSame(first.getValue(CallActionReceiver.ACTION_DECLINE), second.getValue(CallActionReceiver.ACTION_DECLINE))
        // The put-through's own Decline declines it.
        CallActionReceiver.act(manager, fired(second.getValue(CallActionReceiver.ACTION_DECLINE)))
        runCurrent()
        assertEquals(listOf("decline 2"), backend.rings)
    }

    @Test
    fun theFirstRingsHeldAnswerDoesNothingToThePutThrough() = runTest {
        val (manager, backend) = ringing()
        val firstAnswer = fired(buttons(manager.call.value!!).getValue(CallActivity.ACTION_ANSWER))
        manager.onPush(push("2", screened = true, sentAtMs = base + 2_000))
        runCurrent()
        val secondAnswer = fired(buttons(manager.call.value!!).getValue(CallActivity.ACTION_ANSWER))
        // The call screen answers with the key the notification's Answer carries.
        assertEquals(CallKey(callId, 1, manager.call.value!!.turn - 1), CallKeyExtras.read(firstAnswer))
        manager.answer(CallKeyExtras.read(firstAnswer)!!)
        runCurrent()
        assertTrue(backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, manager.call.value!!.phase)
        assertEquals(manager.call.value!!.key, CallKeyExtras.read(secondAnswer))
    }
}
