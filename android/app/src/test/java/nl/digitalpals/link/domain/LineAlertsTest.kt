package nl.digitalpals.link.domain

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** line.status pushes (contract section 5.3) and the Line status notifications they post. */
class LineAlertsTest {
    private class Shown : LineNotifier {
        val alerts = mutableListOf<LineAlert>()
        var cancelled = 0
        override fun show(alert: LineAlert) { alerts += alert }
        override fun cancelAll() { cancelled++ }
    }

    private class Marks : LineMarks {
        override var shown: Map<String, Long> = emptyMap()
    }

    private val now = 1_796_936_700_000L

    private inner class Rig(var enrolled: Boolean = true) {
        val shown = Shown()
        val marks = Marks()
        var saved: Map<String, Long> = emptyMap()
        val alerts = LineAlerts({ enrolled }, PushDedupe(), { saved = it }, shown, marks, clock = { now })
    }

    private fun push(issue: String, status: String, sentAtMs: Long, expiresAtS: Long = now / 1000 + 3600) =
        PushMessage.parse(
            mapOf("v" to "1", "kind" to "line.status", "issue" to issue, "status" to status, "expires_at" to "$expiresAtS", "sent_at_ms" to "$sentAtMs"),
        )!!

    @Test
    fun textsAreTheContractsWordForWord() {
        assertEquals("Calls can't reach you" to "The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones.", LineAlerts.text("trunk_unregistered", "down"))
        assertEquals("Pixel reconnected for calls" to "The Pixel is connected to Link for calls again.", LineAlerts.text("trunk_unregistered", "restored"))
        assertEquals("Calls can't reach you" to "The call service lost Asterisk. Calls won't ring your phones.", LineAlerts.text("asterisk_unreachable", "down"))
        assertEquals("Asterisk reconnected" to "The call service reaches Asterisk again.", LineAlerts.text("asterisk_unreachable", "restored"))
        assertEquals("Texts aren't working" to "Link can't send or receive texts through the Pixel.", LineAlerts.text("sms_unavailable", "down"))
        assertEquals("Texts work again" to "Link can send and receive texts again.", LineAlerts.text("sms_unavailable", "restored"))
        assertEquals("Calls can't reach you" to "The Pixel has no mobile signal. Calls to your number go to voicemail.", LineAlerts.text("gateway_no_service", "down"))
        assertEquals("Mobile signal restored" to "The Pixel has mobile signal again.", LineAlerts.text("gateway_no_service", "restored"))
        assertNull(LineAlerts.text("trunk_unregistered", "flapping"))
        assertNull(LineAlerts.text("power_cut", "down"))
    }

    @Test
    fun eachIssueHasItsOwnNotification() {
        assertEquals(listOf("trunk_unregistered", "asterisk_unreachable", "sms_unavailable", "gateway_no_service"), LineAlerts.ISSUES)
        val ids = LineAlerts.ISSUES.map(LineAlerts::notificationId)
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it > 0 })
    }

    @Test
    fun showsOncePerIssueStatusAndTime() {
        val r = Rig()
        val down = push("trunk_unregistered", "down", now - 60_000)
        assertNotNull(r.alerts.onPush(down))
        // FCM delivers it again: shown once.
        assertNull(r.alerts.onPush(down))
        assertEquals(1, r.shown.alerts.size)
        assertTrue(r.saved.containsKey("trunk_unregistered|down|${now - 60_000}|line.status"))
        // The same issue going down again later is a new alert.
        assertNotNull(r.alerts.onPush(push("trunk_unregistered", "down", now - 1_000)))
        assertEquals(2, r.shown.alerts.size)
    }

    @Test
    fun restoredReplacesDown() {
        val r = Rig()
        val down = r.alerts.onPush(push("trunk_unregistered", "down", now - 300_000))!!
        val restored = r.alerts.onPush(push("trunk_unregistered", "restored", now - 10_000))!!
        assertEquals("Calls can't reach you", down.title)
        assertEquals("Pixel reconnected for calls", restored.title)
        assertEquals(down.notificationId, restored.notificationId)
        // Another issue doesn't replace it.
        val sms = r.alerts.onPush(push("sms_unavailable", "down", now - 5_000))!!
        assertTrue(sms.notificationId != restored.notificationId)
    }

    @Test
    fun aLateRetryOfAnOlderTransitionIsNotShown() {
        val r = Rig()
        r.alerts.onPush(push("trunk_unregistered", "down", now - 300_000))
        r.alerts.onPush(push("trunk_unregistered", "restored", now - 10_000))
        // The "down" push of an earlier outage, delivered late: "Pixel reconnected for calls" stays.
        assertNull(r.alerts.onPush(push("trunk_unregistered", "down", now - 400_000)))
        assertEquals("Pixel reconnected for calls", r.shown.alerts.last().title)
        // Other issues keep their own order.
        assertNotNull(r.alerts.onPush(push("asterisk_unreachable", "down", now - 400_000)))
    }

    @Test
    fun ignoredWhenExpiredSignedOutOrNotALineStatus() {
        val r = Rig()
        assertNull(r.alerts.onPush(push("trunk_unregistered", "down", now - 60_000, expiresAtS = now / 1000)))
        val signedOut = Rig(enrolled = false)
        assertNull(signedOut.alerts.onPush(push("trunk_unregistered", "down", now - 60_000)))
        val call = PushMessage.parse(
            mapOf("v" to "1", "kind" to "call.incoming", "call_id" to "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", "expires_at" to "${now / 1000 + 60}"),
        )!!
        assertNull(r.alerts.onPush(call))
        assertTrue(r.shown.alerts.isEmpty() && signedOut.shown.alerts.isEmpty())
    }

    @Test
    fun signOutClearsTheMarksAndTheNotifications() {
        val r = Rig()
        r.alerts.onPush(push("trunk_unregistered", "down", now - 60_000))
        r.alerts.clear()
        assertEquals(emptyMap<String, Long>(), r.marks.shown)
        assertEquals(1, r.shown.cancelled)
    }

    @Test
    fun signOutWaitsForAPushBeingHandled() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val inShow = CountDownLatch(1)
        val release = CountDownLatch(1)
        val notifier = object : LineNotifier {
            override fun show(alert: LineAlert) {
                inShow.countDown()
                release.await(5, TimeUnit.SECONDS)
                events += "show"
            }
            override fun cancelAll() { events += "cancelAll" }
        }
        val marks = Marks()
        val alerts = LineAlerts({ true }, PushDedupe(), {}, notifier, marks, clock = { now })
        val handler = thread { alerts.onPush(push("trunk_unregistered", "down", now - 60_000)) }
        assertTrue(inShow.await(5, TimeUnit.SECONDS))
        // Sign-out while the push is posting: the clear waits for it (without the lock it would run at once) …
        val signOut = thread { alerts.clear() }
        signOut.join(300)
        release.countDown()
        handler.join()
        signOut.join()
        // … so the alert is cancelled and its mark doesn't come back.
        assertEquals(listOf("show", "cancelAll"), events.toList())
        assertEquals(emptyMap<String, Long>(), marks.shown)
    }
}
