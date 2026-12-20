package nl.digitalpals.link.domain

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `assistant.message` pushes (contract 5.6): one notice per call, with fixed words. */
class AssistantAlertsTest {
    private class Shown : AssistantNotifier {
        val alerts = mutableListOf<AssistantAlert>()
        var cancelled = 0
        override fun show(alert: AssistantAlert) { alerts += alert }
        override fun cancelAll() { cancelled++ }
    }

    private val fixture = PushMessage.parse(
        Json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), RepoFiles.fixture("push_fcm_assistant_message.json")),
    )!!

    private inner class Rig(var enrolled: Boolean = true, val now: Long = fixture.sentAtMs + 1_000) {
        val shown = Shown()
        var saved: Map<String, Long> = emptyMap()
        val alerts = AssistantAlerts({ enrolled }, PushDedupe(), { saved = it }, shown, clock = { now })
    }

    @Test
    fun onceACallWithTheFixedWords() {
        val r = Rig()
        val alert = r.alerts.onPush(fixture)!!
        assertEquals(AssistantAlert(fixture.callId, "The assistant took a message", "Open Link to read it."), alert)
        // FCM delivers it again: shown once, and the dedupe is saved.
        assertNull(r.alerts.onPush(fixture))
        assertEquals(1, r.shown.alerts.size)
        assertTrue(r.saved.containsKey("${fixture.callId}|assistant.message"))
        // Another call's message is its own notice.
        val other = fixture.copy(callId = "8d9e0f1a-2b3c-4d4e-9f5a-6b7c8d9e0f1a")
        r.alerts.onPush(other)
        assertEquals(2, r.shown.alerts.map { it.notificationId }.toSet().size)
    }

    @Test
    fun ignoredWhenExpiredSignedOutOrAnotherKind() {
        assertNull(Rig(now = fixture.expiresAtS * 1000).alerts.onPush(fixture))
        assertNull(Rig(enrolled = false).alerts.onPush(fixture))
        val r = Rig()
        assertNull(r.alerts.onPush(fixture.copy(kind = PushMessage.Kind.SMS_RECEIVED)))
        assertTrue(r.shown.alerts.isEmpty())
        r.alerts.clear()
        assertEquals(1, r.shown.cancelled)
    }
}
