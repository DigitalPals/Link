package nl.digitalpals.link.domain

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** server.changed pushes (docs/server-settings.md, sections A and B) and the notifications they post. */
class ServerAlertsTest {
    private class Shown : ServerNotifier {
        val alerts = mutableListOf<ServerAlert>()
        var cancelled = 0
        var keptPhones = false
        override fun show(alert: ServerAlert) { alerts += alert }
        override fun cancelAll(keepPhones: Boolean) {
            cancelled++
            keptPhones = keepPhones
        }
    }

    private val now = 1_796_936_700_000L

    private inner class Rig(var enrolled: Boolean = true) {
        val shown = Shown()
        var saved: Map<String, Long> = emptyMap()
        val alerts = ServerAlerts({ enrolled }, PushDedupe(), { saved = it }, shown, clock = { now })
    }

    private fun push(change: String?, sentAtMs: Long, expiresAtS: Long = now / 1000 + 3600) =
        PushMessage.parse(
            mapOf("v" to "1", "kind" to "server.changed", "expires_at" to "$expiresAtS", "sent_at_ms" to "$sentAtMs") +
                (if (change != null) mapOf("server_change" to change) else emptyMap()),
        )!!

    /** contract.ServerAlertText, word for word: the iPhone shows the server's copy of these. */
    @Test
    fun textsAreTheContractsWordForWord() {
        assertEquals(
            "Quiet hours on" to "Changed on another phone. Calls are silenced unless you allow Favourites.",
            ServerAlerts.text("quiet_hours_on"),
        )
        assertEquals(
            "Quiet hours scheduled" to "Changed on another phone. During quiet hours, only allowed Favourites can ring.",
            ServerAlerts.text("quiet_hours_scheduled"),
        )
        assertEquals("Quiet hours off" to "Changed on another phone. Your phones ring again.", ServerAlerts.text("quiet_hours_off"))
        assertEquals(
            "Transcripts on" to "Changed on another phone. Calls are now recorded, transcribed and summarised at home, and the audio is deleted afterwards.",
            ServerAlerts.text("transcripts_on"),
        )
        assertEquals("Transcripts off" to "Changed on another phone. Calls are no longer recorded or transcribed.", ServerAlerts.text("transcripts_off"))
        assertEquals(
            "Assistant on" to "Changed on another phone. The assistant answers calls you don't pick up and takes a message.",
            ServerAlerts.text("receptionist_on"),
        )
        assertEquals("Assistant off" to "Changed on another phone. Calls you don't pick up go to voicemail again.", ServerAlerts.text("receptionist_off"))
        assertNull(ServerAlerts.text("phone_lost"))
        ServerAlerts.CHANGES.forEach { assertNotNull(it, ServerAlerts.text(it)) }
    }

    /** contract/testdata/server_alerts.json: every server_change, in order, with the same words. */
    @Test
    fun textsMatchTheContractsFile() {
        val alerts = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/server_alerts.json"))
            .jsonObject.getValue("alerts").jsonArray.map { it.jsonObject }
        assertEquals(alerts.map { it.getValue("server_change").jsonPrimitive.content }, ServerAlerts.CHANGES)
        for (a in alerts) {
            val change = a.getValue("server_change").jsonPrimitive.content
            assertEquals(change, a.getValue("title").jsonPrimitive.content to a.getValue("body").jsonPrimitive.content, ServerAlerts.text(change))
        }
    }

    /** Each notice opens its own place: quiet hours, the Gateway page, or Phones. */
    @Test
    fun everyChangeHasOneKind() {
        for (change in ServerAlerts.CHANGES) {
            val kinds = listOf(
                ServerAlerts.aboutQuietHours(change),
                ServerAlerts.aboutBatteryCare(change),
                ServerAlerts.aboutTranscripts(change),
                ServerAlerts.aboutReceptionist(change),
                ServerAlerts.aboutPhones(change),
                ServerAlerts.aboutAi(change),
                ServerAlerts.aboutServer(change),
            )
            assertEquals(change, 1, kinds.count { it })
        }
        assertTrue(ServerAlerts.aboutPhones(ServerAlerts.ENROLLMENT_CODE_CREATED))
        assertTrue(ServerAlerts.aboutBatteryCare(ServerAlerts.BATTERY_CARE_OFF))
        assertTrue(ServerAlerts.aboutTranscripts(ServerAlerts.TRANSCRIPTS_ON))
        assertTrue(ServerAlerts.aboutTranscripts(ServerAlerts.TRANSCRIPTS_OFF))
        assertTrue(ServerAlerts.aboutReceptionist(ServerAlerts.RECEPTIONIST_ON))
        assertTrue(ServerAlerts.aboutReceptionist(ServerAlerts.RECEPTIONIST_OFF))
        assertTrue(ServerAlerts.aboutServer(ServerAlerts.SERVER_RESTART))
    }

    @Test
    fun everyChangeShowsItsTextOnce() {
        val r = Rig()
        ServerAlerts.CHANGES.forEachIndexed { i, change ->
            val alert = r.alerts.onPush(push(change, now - 60_000 + i))!!
            assertEquals(ServerAlerts.text(change), alert.title to alert.body)
        }
        assertEquals(ServerAlerts.CHANGES, r.shown.alerts.map { it.change })
        // FCM delivers one again: shown once, and the dedupe is saved.
        assertNull(r.alerts.onPush(push(ServerAlerts.QUIET_HOURS_ON, now - 60_000)))
        assertEquals(ServerAlerts.CHANGES.size, r.shown.alerts.size)
        assertTrue(r.saved.containsKey("quiet_hours_on|${now - 60_000}|server.changed"))
        // On again later is a new notice, with its own notification.
        val again = r.alerts.onPush(push(ServerAlerts.QUIET_HOURS_ON, now - 1_000))!!
        assertEquals(ServerAlerts.CHANGES.size + 1, r.shown.alerts.map { it.notificationId }.toSet().size)
        assertEquals(ServerAlerts.QUIET_HOURS_ON, again.change)
    }

    @Test
    fun anUnknownOrMissingChangeShowsNothing() {
        val r = Rig()
        // Parsed all the same (the app still reloads the settings), but no notice.
        val unknown = push("voicemail_on", now - 60_000)
        assertEquals("voicemail_on", unknown.serverChange)
        assertNull(r.alerts.onPush(unknown))
        assertNull(r.alerts.onPush(push(null, now - 60_000)))
        assertTrue(r.shown.alerts.isEmpty())
    }

    @Test
    fun ignoredWhenExpiredSignedOutOrNotASettingsChange() {
        val r = Rig()
        assertNull(r.alerts.onPush(push(ServerAlerts.QUIET_HOURS_OFF, now - 60_000, expiresAtS = now / 1000)))
        val signedOut = Rig(enrolled = false)
        assertNull(signedOut.alerts.onPush(push(ServerAlerts.QUIET_HOURS_OFF, now - 60_000)))
        val gateway = PushMessage.parse(
            mapOf("v" to "1", "kind" to "gateway.changed", "change" to "paired", "expires_at" to "${now / 1000 + 60}"),
        )!!
        assertNull(r.alerts.onPush(gateway))
        assertTrue(r.shown.alerts.isEmpty() && signedOut.shown.alerts.isEmpty())
    }

    @Test
    fun signOutClearsTheNotifications() {
        val r = Rig()
        r.alerts.onPush(push(ServerAlerts.QUIET_HOURS_ON, now - 60_000))
        r.alerts.clear()
        assertEquals(1, r.shown.cancelled)
        assertEquals(false, r.shown.keptPhones)
    }

    /** Signed out by the server: “Phone removed” stays on screen, because it says why. */
    @Test
    fun aServerSignOutKeepsThePhoneNotices() {
        val r = Rig()
        r.alerts.onPush(push(ServerAlerts.PHONE_REMOVED, now - 60_000))
        r.alerts.clear(keepPhones = true)
        assertEquals(true, r.shown.keptPhones)
    }
}
