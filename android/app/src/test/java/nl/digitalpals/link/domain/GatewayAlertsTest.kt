package nl.digitalpals.link.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** gateway.changed pushes (contract section 5) and the Gateway notifications they post. */
class GatewayAlertsTest {
    private class Shown : GatewayNotifier {
        val alerts = mutableListOf<GatewayAlert>()
        var cancelled = 0
        override fun show(alert: GatewayAlert) { alerts += alert }
        override fun cancelAll() { cancelled++ }
    }

    private val now = 1_796_936_700_000L

    private inner class Rig(var enrolled: Boolean = true) {
        val shown = Shown()
        var saved: Map<String, Long> = emptyMap()
        val alerts = GatewayAlerts({ enrolled }, PushDedupe(), { saved = it }, shown, clock = { now })
    }

    private fun push(change: String, sentAtMs: Long, expiresAtS: Long = now / 1000 + 3600) =
        PushMessage.parse(
            mapOf("v" to "1", "kind" to "gateway.changed", "change" to change, "expires_at" to "$expiresAtS", "sent_at_ms" to "$sentAtMs"),
        )!!

    /** contract.GatewayAlertText, word for word: the iPhone shows the server's copy of these. */
    @Test
    fun textsAreTheContractsWordForWord() {
        assertEquals("Gateway paired" to "A Pixel is now Link's Gateway. If you didn't pair it, remove it in Settings › Gateway.", GatewayAlerts.text("paired"))
        assertEquals("Gateway removed" to "The Pixel is no longer Link's Gateway.", GatewayAlerts.text("removed"))
        assertEquals("Gateway calls on" to "Calls can now go through the Gateway.", GatewayAlerts.text("calls_on"))
        assertEquals("Gateway calls off" to "Calls no longer go through the Gateway.", GatewayAlerts.text("calls_off"))
        assertEquals("Gateway texts on" to "Texts can now go through the Gateway.", GatewayAlerts.text("sms_on"))
        assertEquals("Gateway texts off" to "Texts no longer go through the Gateway.", GatewayAlerts.text("sms_off"))
        assertEquals(
            "Missed call on the Pixel" to "A call rang only on the Pixel and didn't reach Link. Check the Pixel's recent calls.",
            GatewayAlerts.text("call_missed"),
        )
        assertEquals("Check the Pixel" to "Open Gateway in Link to check power and device settings.", GatewayAlerts.text("warning"))
        assertEquals("Pixel warning cleared" to "The Pixel no longer reports a problem with power or device settings.", GatewayAlerts.text("recovered"))
        assertNull(GatewayAlerts.text("teleported"))
        // contract.AllGatewayChanges: every one has words.
        assertEquals(listOf("paired", "removed", "calls_on", "calls_off", "sms_on", "sms_off", "call_missed", "warning", "recovered"), GatewayAlerts.CHANGES)
        GatewayAlerts.CHANGES.forEach { assertNotNull(it, GatewayAlerts.text(it)) }
    }

    @Test
    fun everyChangeShowsItsText() {
        val r = Rig()
        GatewayAlerts.CHANGES.forEachIndexed { i, change ->
            val alert = r.alerts.onPush(push(change, now - 60_000 + i))!!
            assertEquals(GatewayAlerts.text(change), alert.title to alert.body)
        }
        assertEquals(GatewayAlerts.CHANGES, r.shown.alerts.map { it.change })
    }

    @Test
    fun showsOncePerChangeAndTime() {
        val r = Rig()
        val paired = push("paired", now - 60_000)
        assertNotNull(r.alerts.onPush(paired))
        // FCM delivers it again: shown once.
        assertNull(r.alerts.onPush(paired))
        assertEquals(1, r.shown.alerts.size)
        assertTrue(r.saved.containsKey("paired|${now - 60_000}|gateway.changed"))
        // Paired again later is a new alert.
        assertNotNull(r.alerts.onPush(push("paired", now - 1_000)))
        assertEquals(2, r.shown.alerts.size)
    }

    @Test
    fun aLaterChangeDoesNotReplaceAnEarlierOne() {
        val r = Rig()
        val paired = r.alerts.onPush(push("paired", now - 60_000))!!
        val callsOn = r.alerts.onPush(push("calls_on", now - 59_000))!!
        val callsOff = r.alerts.onPush(push("calls_off", now - 1_000))!!
        val callsOnAgain = r.alerts.onPush(push("calls_on", now - 500))!!
        val ids = listOf(paired, callsOn, callsOff, callsOnAgain).map { it.notificationId }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun anUnknownChangeIsIgnored() {
        val r = Rig()
        // The parser drops it; a message built some other way is ignored here too.
        assertNull(
            PushMessage.parse(mapOf("v" to "1", "kind" to "gateway.changed", "change" to "teleported", "expires_at" to "${now / 1000 + 60}")),
        )
        val odd = PushMessage(PushMessage.Kind.GATEWAY_CHANGED, "", now / 1000 + 60, now, null, change = "teleported")
        assertNull(r.alerts.onPush(odd))
        assertNull(r.alerts.onPush(odd.copy(change = null)))
        assertTrue(r.shown.alerts.isEmpty())
    }

    @Test
    fun ignoredWhenExpiredSignedOutOrNotAGatewayChange() {
        val r = Rig()
        assertNull(r.alerts.onPush(push("paired", now - 60_000, expiresAtS = now / 1000)))
        val signedOut = Rig(enrolled = false)
        assertNull(signedOut.alerts.onPush(push("paired", now - 60_000)))
        val line = PushMessage.parse(
            mapOf("v" to "1", "kind" to "line.status", "issue" to "trunk_unregistered", "status" to "down", "expires_at" to "${now / 1000 + 60}"),
        )!!
        assertNull(r.alerts.onPush(line))
        assertTrue(r.shown.alerts.isEmpty() && signedOut.shown.alerts.isEmpty())
    }

    @Test
    fun signOutClearsTheNotifications() {
        val r = Rig()
        r.alerts.onPush(push("removed", now - 60_000))
        r.alerts.clear()
        assertEquals(1, r.shown.cancelled)
    }
}
