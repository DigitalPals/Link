package nl.digitalpals.link.push

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.call.CallActionReceiver
import nl.digitalpals.link.call.CallKeyExtras
import nl.digitalpals.link.call.CallNotifications
import nl.digitalpals.link.domain.AnsweringAlert
import nl.digitalpals.link.domain.AssistantAlert
import nl.digitalpals.link.domain.CallEnd
import nl.digitalpals.link.domain.CallKey
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.ContactMatch
import nl.digitalpals.link.domain.GatewayAlert
import nl.digitalpals.link.domain.GatewayAlerts
import nl.digitalpals.link.domain.LineAlert
import nl.digitalpals.link.domain.LineAlerts
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.ServerAlert
import nl.digitalpals.link.domain.ServerAlerts
import nl.digitalpals.link.ui.AssistantCallActivity
import nl.digitalpals.link.ui.CallActivity
import nl.digitalpals.link.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What the notifications carry: the caller as a Person with a `tel:` URI (what Do Not
 * Disturb's “calls/messages from contacts” matches), names only in the private versions,
 * and the Line status alerts. Names are made up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationsTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun whatsAppKeepsTheChatNamePrivateAndNeverUsesANumberAsTheTitle() {
        val notifications = WhatsAppNotifications(context)
        val chat = "wc_" + "1".repeat(32)
        fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        val named = notifications.build(chat, "Anna", 2)
        assertEquals("Anna", title(named))
        assertEquals("New WhatsApp message", title(named.publicVersion!!))
        assertEquals("2 new WhatsApp messages", named.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        for (unknown in listOf("", "06 1234 5678", "+31612345678", "Anna (+31) 6-1234-5678")) {
            assertEquals("WhatsApp", title(notifications.build(chat, unknown, 1)))
        }
    }

    @Test
    fun tappingOrDismissingAWhatsAppAlertCannotOpenOrDismissADifferentChat() {
        val notifications = WhatsAppNotifications(context)
        notifications.createChannel()
        val manager = context.getSystemService(NotificationManager::class.java)
        val first = "wc_000000000001257c14819fbdda79f3db"
        val second = "wc_000000000000e35930de707e78e90f03"
        assertEquals(first.hashCode(), second.hashCode())
        fun chats() = manager.activeNotifications.filter { it.notification.channelId == WhatsAppNotifications.CHANNEL }
            .map { shadowOf(it.notification.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_CHAT_ID) }
        notifications.show(first, "Anna", 1)
        notifications.show(second, "Jan", 1)
        notifications.show(first, "Anna", 2)
        assertEquals(setOf(first, second), chats().toSet())
        notifications.cancel(first)
        assertEquals(listOf(second), chats())
        notifications.showUnknown()
        assertEquals(2, chats().size)
        notifications.cancelAll()
        assertTrue(chats().isEmpty())
    }

    private val ringing = CallUi(
        callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70",
        direction = Direction.INBOUND,
        phase = CallPhase.RINGING,
        number = "+31612345678",
        name = "Anna de Vries",
        contactLabel = "Mobile",
        numberLoaded = true,
        ringing = true,
    )

    @Test
    fun theOngoingCallSaysConnectingWithoutATimerWhileLinkWaitsForTheAudio() {
        val connected = ringing.copy(phase = CallPhase.CONNECTED, ringing = false, connectedAtMs = 1_796_932_800_000L, codec = "HD voice · Opus")
        fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

        val waiting = CallNotifications(context).build(connected.copy(audioPending = true))
        assertEquals("Connecting…", text(waiting))
        assertFalse(waiting.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        val placed = CallNotifications(context).build(connected.copy(direction = Direction.OUTBOUND, audioPending = true))
        assertEquals("Calling…", text(placed))
        assertFalse(placed.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))

        // The audio came: the codec, and the chronometer from the leg's connect.
        val flowing = CallNotifications(context).build(connected)
        assertEquals("HD voice · Opus", text(flowing))
        assertTrue(flowing.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals(connected.connectedAtMs, flowing.`when`)
    }

    private fun Notification.people(): List<android.app.Person> =
        extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, android.app.Person::class.java).orEmpty()

    @Test
    fun incomingCallStyleHasTheContactAndItsTelUri() {
        val n = CallNotifications(context).build(ringing)
        val caller = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)!!
        assertEquals("Anna de Vries", caller.name)
        assertEquals("tel:+31612345678", caller.uri)
        assertTrue(n.people().any { it.uri == "tel:+31612345678" })
        assertEquals("Anna de Vries", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("06 1234 5678 · Mobile · Incoming call", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.CATEGORY_CALL, n.category)
    }

    /**
     * A put-through shows who is calling and why, as the caller told the assistant, with
     * “Screened by the assistant” beside the app's name; before the view has them, it says so.
     */
    @Test
    fun aScreenedRingShowsTheNameAndReason() {
        val n = CallNotifications(context).build(ringing.copy(screened = true, screenedName = "Jan de Vries", screenedReason = "Over de offerte"))
        assertEquals("Jan de Vries: Over de offerte", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Screened by the assistant", n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        val reasonOnly = CallNotifications(context).build(ringing.copy(screened = true, screenedReason = "Over de offerte"))
        assertEquals("Over de offerte", reasonOnly.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val nothingYet = CallNotifications(context).build(ringing.copy(screened = true))
        assertEquals("06 1234 5678 · Mobile · Screened by the assistant", nothingYet.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNull(nothingYet.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        // The screened ring is never sent to the assistant again.
        assertTrue(n.actions.orEmpty().none { it.title.toString() == "Assistant" })
    }

    /** Suspected spam (4.19): the label goes before the number, never instead of the caller. */
    @Test
    fun aSuspectedSpamRingSaysSoBesideTheCaller() {
        val n = CallNotifications(context).build(ringing.copy(suspectedSpam = true))
        assertEquals("Anna de Vries", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Suspected spam · 06 1234 5678 · Mobile · Incoming call", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val caller = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)!!
        assertEquals("tel:+31612345678", caller.uri)
        // A number nobody saved: the number stays the title, the label comes before the line.
        val unknown = CallNotifications(context).build(ringing.copy(name = null, contactLabel = null, suspectedSpam = true))
        assertEquals("06 1234 5678", unknown.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(unknown.extras.getCharSequence(Notification.EXTRA_TEXT).toString().startsWith("Suspected spam · "))
        // Without the label: the text as before.
        assertEquals(
            "06 1234 5678 · Mobile · Incoming call",
            CallNotifications(context).build(ringing).extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        // Link out of reach: the label stays.
        assertEquals(
            "Suspected spam · Link server out of reach",
            CallNotifications(context).build(ringing.copy(suspectedSpam = true, serverReachable = false)).extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertEquals(
            "Link server out of reach",
            CallNotifications(context).build(ringing.copy(serverReachable = false)).extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }

    /** The first ring offers Assistant between Decline and Answer, only while Link has an assistant. */
    @Test
    fun theFirstRingOffersTheAssistant() {
        fun titles(ui: CallUi) = CallNotifications(context).build(ui).actions.orEmpty().map { it.title.toString() }
        val offered = titles(ringing.copy(assistantOffered = true))
        assertEquals(3, offered.size)
        assertEquals("Assistant", offered[1])
        val intent = CallNotifications(context).build(ringing.copy(assistantOffered = true)).actions[1].actionIntent
        assertEquals(CallActionReceiver.ACTION_ASSISTANT, shadowOf(intent).savedIntent.action)
        assertFalse("Assistant" in titles(ringing))
        assertFalse("Assistant" in titles(ringing.copy(assistantOffered = true, serverReachable = false)))
        assertFalse("Assistant" in titles(ringing.copy(assistantOffered = true, sendingToAssistant = true)))
    }

    /**
     * Answer, Decline and Assistant carry the ring they were posted for (contract 4.2, Rings): one
     * pressed after the put-through started does nothing to it (CallManager checks the key).
     */
    @Test
    fun theRingingNotificationsActionsCarryTheirRing() {
        val first = ringing.copy(ring = 1, turn = 3, assistantOffered = true)
        fun keys(ui: CallUi) = CallNotifications(context).build(ui).actions.orEmpty().map { CallKeyExtras.read(shadowOf(it.actionIntent).savedIntent) }
        val firstKeys = keys(first)
        assertEquals(3, firstKeys.size)
        assertTrue(firstKeys.all { it == CallKey(first.callId, 1, 3) })
        val answer = CallNotifications(context).build(first).actions.orEmpty().map { shadowOf(it.actionIntent).savedIntent }.single { it.action == CallActivity.ACTION_ANSWER }
        assertEquals(CallKey(first.callId, 1, 3), CallKeyExtras.read(answer))
        val decline = CallNotifications(context).build(first).actions.orEmpty().map { shadowOf(it.actionIntent).savedIntent }.single { it.action == CallActionReceiver.ACTION_DECLINE }
        assertEquals(CallKey(first.callId, 1, 3), CallKeyExtras.read(decline))
        // The put-through's notification: its own ring and turn.
        assertTrue(keys(first.copy(screened = true, assistantOffered = false, ring = 2, turn = 4)).all { it == CallKey(first.callId, 2, 4) })
        // A Link before rings: the turn alone.
        assertTrue(keys(ringing.copy(turn = 7)).all { it == CallKey(ringing.callId, null, 7) })
    }

    /** “The assistant is answering Anna de Vries”: the neutral words on the lock screen; a tap opens the live view. */
    @Test
    fun theAssistantAnsweringOpensTheLiveView() {
        val notifications = AnsweringNotifications(context)
        notifications.createChannel()
        val callA = "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"
        val now = 1_796_936_306_000L
        val named = AnsweringAlert(callA, ReceptionistRules.ANSWERING_TITLE, "Anna de Vries", private = true, expiresAtMs = now + 299_000)
        val n = notifications.build(named, nowMs = now)
        assertEquals("The assistant is answering", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Anna de Vries", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("The assistant is answering a call", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Open Link to follow it or pick up.", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertFalse(n.publicVersion.extras.toString().contains("Anna"))
        assertEquals(AnsweringNotifications.CHANNEL, n.channelId)
        assertEquals(299_000L, n.timeoutAfter)
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(AssistantCallActivity::class.java.name, intent.component!!.className)
        assertEquals(callA, intent.getStringExtra(AssistantCallActivity.EXTRA_CALL_ID))
        // The neutral words are public.
        val neutral = notifications.build(AnsweringAlert(callA, ReceptionistRules.ANSWERING_ALERT_TITLE, ReceptionistRules.ANSWERING_ALERT_BODY, private = false, expiresAtMs = now + 1), nowMs = now)
        assertEquals(Notification.VISIBILITY_PUBLIC, neutral.visibility)
        val manager = context.getSystemService(NotificationManager::class.java)
        notifications.show(named)
        assertEquals(1, manager.activeNotifications.count { it.tag == AnsweringNotifications.TAG })
        notifications.cancel(callA)
        assertTrue(manager.activeNotifications.none { it.tag == AnsweringNotifications.TAG })
        notifications.show(named)
        notifications.cancelAll()
        assertTrue(manager.activeNotifications.none { it.tag == AnsweringNotifications.TAG })
    }

    /**
     * “Suspected spam call”: the contract's words, the caller beside the app's name, and on the
     * lock screen the same words without the caller.
     */
    @Test
    fun theAssistantAnsweringSuspectedSpamSaysSo() {
        val notifications = AnsweringNotifications(context)
        val callA = "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b"
        val now = 1_796_936_306_000L
        val alert = AnsweringAlert(
            callA, ReceptionistRules.SPAM_ANSWERING_TITLE, ReceptionistRules.SPAM_ANSWERING_BODY,
            private = true, expiresAtMs = now + 299_000, suspectedSpam = true, caller = "06 1234 5678",
        )
        val n = notifications.build(alert, nowMs = now)
        assertEquals("Suspected spam call", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("The assistant is answering it. Open Link to follow it or pick up.", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("06 1234 5678", n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("Suspected spam call", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("The assistant is answering it. Open Link to follow it or pick up.", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertFalse(n.publicVersion.extras.toString().contains("1234"))
        assertEquals(callA, shadowOf(n.contentIntent).savedIntent.getStringExtra(AssistantCallActivity.EXTRA_CALL_ID))
        assertFalse("1234" in alert.toString())
        // Nobody to name (withheld, or the lookup failed): the same words, public, nothing beside them.
        val nobody = notifications.build(alert.copy(private = false, caller = null), nowMs = now)
        assertEquals("Suspected spam call", nobody.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(Notification.VISIBILITY_PUBLIC, nobody.visibility)
        assertNull(nobody.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
    }

    /** The assistant took a message: fixed words, and a tap opens that call's detail. */
    @Test
    fun anAssistantMessageOpensTheCallsDetail() {
        val notifications = AssistantNotifications(context)
        notifications.createChannel()
        val callA = "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"
        val callB = "8d9e0f1a-2b3c-4d4e-9f5a-6b7c8d9e0f1a"
        val n = notifications.build(AssistantAlert(callA, ReceptionistRules.ALERT_TITLE, ReceptionistRules.ALERT_BODY))
        assertEquals("The assistant took a message", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Open Link to read it.", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PUBLIC, n.visibility)
        assertEquals(AssistantNotifications.CHANNEL, n.channelId)
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_CALL_DETAIL, intent.action)
        assertEquals(callA, intent.getStringExtra(MainActivity.EXTRA_CALL_ID))
        // Each call keeps its own call id: a second notice doesn't overwrite the first one's.
        val other = notifications.build(AssistantAlert(callB, ReceptionistRules.ALERT_TITLE, ReceptionistRules.ALERT_BODY))
        assertEquals(callB, shadowOf(other.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_CALL_ID))
        assertEquals(callA, shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_CALL_ID))
        val manager = context.getSystemService(NotificationManager::class.java)
        notifications.show(AssistantAlert(callA, ReceptionistRules.ALERT_TITLE, ReceptionistRules.ALERT_BODY))
        notifications.show(AssistantAlert(callB, ReceptionistRules.ALERT_TITLE, ReceptionistRules.ALERT_BODY))
        assertEquals(2, manager.activeNotifications.count { it.tag == AssistantNotifications.TAG })
        notifications.cancelAll()
        assertTrue(manager.activeNotifications.none { it.tag == AssistantNotifications.TAG })
    }

    @Test
    fun aCallerWithoutANumberHasNoUri() {
        val n = CallNotifications(context).build(ringing.copy(number = null, name = null, contactLabel = null, numberLoaded = false))
        val caller = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)!!
        assertEquals("Link", caller.name)
        assertNull(caller.uri)
    }

    @Test
    fun missedCallNamesTheContactOnlyInThePrivateVersion() {
        val missed = ringing.copy(phase = CallPhase.ENDED, ringing = false, end = CallEnd("Missed call", "the caller hung up", missed = true))
        val n = CallNotifications(context).buildMissed(missed)
        assertEquals("Anna de Vries · 06 1234 5678 · the caller hung up", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertTrue(n.people().any { it.uri == "tel:+31612345678" })
        val public = n.publicVersion!!
        assertEquals("Missed call", public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Link", public.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertFalse(public.extras.toString().contains("Anna"))
    }

    @Test
    fun missedCallWithoutAContactShowsTheNumberOnce() {
        val missed = ringing.copy(name = null, contactLabel = null, phase = CallPhase.ENDED, ringing = false, end = CallEnd("Missed call", null, missed = true))
        val n = CallNotifications(context).buildMissed(missed)
        assertEquals("06 1234 5678", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun missedCallWithoutANumberSaysUnknownOrWithheld() {
        val missed = ringing.copy(number = null, name = null, contactLabel = null, phase = CallPhase.ENDED, ringing = false, end = CallEnd("Missed call", null, missed = true))
        assertEquals("Unknown number", CallNotifications(context).buildMissed(missed).extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Withheld number", CallNotifications(context).buildMissed(missed.copy(withheld = true)).extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    private fun sms(peer: String) = SmsMessage(
        messageId = "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f", direction = "inbound", status = "received", peer = peer, body = "Ben er om 17:00",
        createdAt = "2026-12-10T16:00:00Z", updatedAt = "2026-12-10T16:00:00Z",
    )

    @Test
    fun smsIsAMessagingStyleFromAPersonWithATelUri() {
        val n = MessageNotifications(context).build(sms("+31612345678"), ContactMatch("Anna de Vries", "Mobile"))
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!
        val message = style.messages.single()
        assertEquals("Ben er om 17:00", message.text.toString())
        assertEquals("Anna de Vries", message.person!!.name.toString())
        assertEquals("tel:+31612345678", message.person!!.uri)
        assertEquals(1_796_918_400_000L, message.timestamp)
        assertTrue(n.people().any { it.uri == "tel:+31612345678" })
        assertEquals("New message", n.publicVersion!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertFalse(n.publicVersion!!.extras.toString().contains("Anna"))
    }

    @Test
    fun smsWithoutAContactShowsTheNumberAndASenderNameHasNoUri() {
        val unnamed = MessageNotifications(context).build(sms("+31612345678"), null)
        assertEquals("06 1234 5678", NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(unnamed)!!.messages.single().person!!.name.toString())
        val sender = MessageNotifications(context).build(sms("Odido"), null)
        val person = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sender)!!.messages.single().person!!
        assertEquals("Odido", person.name.toString())
        assertNull(person.uri)
    }

    private fun smsShown(): List<android.service.notification.StatusBarNotification> =
        context.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag == MessageNotifications.TAG }

    @Test
    fun anSmsWhoseConversationOpensDuringTheContactLookupIsNotPosted() {
        val lookup = CompletableDeferred<ContactMatch?>()
        var open = false
        val notifications = MessageNotifications(context, CoroutineScope(Dispatchers.Unconfined)) { lookup.await() }
        notifications.createChannel()
        notifications.show(sms("+31612345678")) { !open }
        open = true
        lookup.complete(ContactMatch("Anna de Vries", "Mobile"))
        assertTrue(smsShown().isEmpty())

        // Still closed when the lookup ends: posted, with the name.
        val second = CompletableDeferred<ContactMatch?>()
        val other = MessageNotifications(context, CoroutineScope(Dispatchers.Unconfined)) { second.await() }
        other.show(sms("+31687654321")) { true }
        second.complete(ContactMatch("Bram Visser", null))
        assertEquals("Bram Visser", smsShown().single().notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun restoredLineAlertsAreSilentAndDownAlertsAlert() {
        val notifications = LineNotifications(context)
        val (downTitle, downBody) = LineAlerts.text(LineAlerts.ASTERISK_UNREACHABLE, LineAlerts.DOWN)!!
        val down = notifications.build(LineAlert(LineAlerts.ASTERISK_UNREACHABLE, LineAlerts.DOWN, downTitle, downBody))
        assertEquals(NotificationCompat.GROUP_ALERT_ALL, NotificationCompat.getGroupAlertBehavior(down))
        assertNull(down.group)
        val (upTitle, upBody) = LineAlerts.text(LineAlerts.ASTERISK_UNREACHABLE, LineAlerts.RESTORED)!!
        val restored = notifications.build(LineAlert(LineAlerts.ASTERISK_UNREACHABLE, LineAlerts.RESTORED, upTitle, upBody))
        // NotificationCompat's setSilent: no sound or vibration, and the system's alert is left to a group summary that never comes.
        assertEquals(NotificationCompat.GROUP_KEY_SILENT, restored.group)
        assertEquals(NotificationCompat.GROUP_ALERT_SUMMARY, NotificationCompat.getGroupAlertBehavior(restored))
    }

    @Test
    fun lineStatusAlertsOpenSettingsAndReplaceEachOther() {
        val notifications = LineNotifications(context)
        notifications.createChannel()
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals("Line status", manager.getNotificationChannel(LineNotifications.CHANNEL).name.toString())

        val (downTitle, downBody) = LineAlerts.text(LineAlerts.TRUNK_UNREGISTERED, LineAlerts.DOWN)!!
        val down = LineAlert(LineAlerts.TRUNK_UNREGISTERED, LineAlerts.DOWN, downTitle, downBody)
        val n = notifications.build(down)
        assertEquals(LineNotifications.CHANNEL, n.channelId)
        assertEquals("Calls can't reach you", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(downBody, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        // This phone, where the connection is (the old Settings action, so older notices still open it).
        assertEquals(MainActivity.ACTION_THIS_PHONE, shadowOf(n.contentIntent).savedIntent.action)
        assertEquals("nl.digitalpals.link.SETTINGS", MainActivity.ACTION_THIS_PHONE)

        notifications.show(down)
        val (upTitle, upBody) = LineAlerts.text(LineAlerts.TRUNK_UNREGISTERED, LineAlerts.RESTORED)!!
        notifications.show(LineAlert(LineAlerts.TRUNK_UNREGISTERED, LineAlerts.RESTORED, upTitle, upBody))
        val shown = manager.activeNotifications.filter { it.tag == LineNotifications.TAG }
        assertEquals(1, shown.size)
        assertEquals("Pixel reconnected for calls", shown.single().notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())

        notifications.cancelAll()
        assertTrue(manager.activeNotifications.none { it.tag == LineNotifications.TAG })
    }

    @Test
    fun gatewayAlertsOpenGatewaySettingsAndEachStays() {
        val notifications = GatewayNotifications(context)
        notifications.createChannel()
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals("Gateway", manager.getNotificationChannel(GatewayNotifications.CHANNEL).name.toString())

        fun alert(change: String, sentAtMs: Long): GatewayAlert {
            val (title, body) = GatewayAlerts.text(change)!!
            return GatewayAlert(change, sentAtMs, title, body)
        }
        val paired = alert(GatewayAlerts.PAIRED, 1_796_936_645_123L)
        val n = notifications.build(paired)
        assertEquals(GatewayNotifications.CHANNEL, n.channelId)
        assertEquals("Gateway paired", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(paired.body, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        // Every change alerts: none is silent.
        assertEquals(NotificationCompat.GROUP_ALERT_ALL, NotificationCompat.getGroupAlertBehavior(n))
        assertNull(n.group)
        // Tapping opens Link › Link Gateway.
        val open = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, open.component!!.className)
        assertEquals(MainActivity.ACTION_GATEWAY, open.action)

        notifications.show(paired)
        notifications.show(alert(GatewayAlerts.CALLS_ON, 1_796_936_646_000L))
        val shown = manager.activeNotifications.filter { it.tag == GatewayNotifications.TAG }
        assertEquals(
            setOf("Gateway paired", "Gateway calls on"),
            shown.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }.toSet(),
        )

        notifications.cancelAll()
        assertTrue(manager.activeNotifications.none { it.tag == GatewayNotifications.TAG })
    }

    @Test
    fun settingsNoticesOpenQuietHoursAndEachStays() {
        val notifications = ServerNotifications(context)
        notifications.createChannel()
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel(ServerNotifications.CHANNEL)
        assertEquals("Shared settings", channel.name.toString())
        // The Gateway notices' style: it alerts, and shows in full on the lock screen.
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(Notification.VISIBILITY_PUBLIC, channel.lockscreenVisibility)

        fun alert(change: String, sentAtMs: Long): ServerAlert {
            val (title, body) = ServerAlerts.text(change)!!
            return ServerAlert(change, sentAtMs, title, body)
        }
        val on = alert(ServerAlerts.QUIET_HOURS_ON, 1_796_936_645_123L)
        val n = notifications.build(on)
        assertEquals(ServerNotifications.CHANNEL, n.channelId)
        assertEquals("Quiet hours on", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(on.body, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PUBLIC, n.visibility)
        assertEquals(NotificationCompat.GROUP_ALERT_ALL, NotificationCompat.getGroupAlertBehavior(n))
        // Tapping opens Link, on Link › Quiet hours.
        val open = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, open.component!!.className)
        assertEquals(MainActivity.ACTION_QUIET_HOURS, open.action)

        notifications.show(on)
        notifications.show(alert(ServerAlerts.QUIET_HOURS_OFF, 1_796_936_646_000L))
        val shown = manager.activeNotifications.filter { it.tag == ServerNotifications.TAG }
        assertEquals(
            setOf("Quiet hours on", "Quiet hours off"),
            shown.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }.toSet(),
        )

        notifications.cancelAll()
        assertTrue(manager.activeNotifications.none { it.tag == ServerNotifications.TAG })
    }

    /**
     * Battery care opens Link › Link Gateway, transcripts and the assistant their pages, a phone notice Link ›
     * Phones, a server restart Link › Link server; a server sign-out keeps the phone notices.
     */
    @Test
    fun phoneAndBatteryNoticesOpenTheirPlaces() {
        val notifications = ServerNotifications(context)
        notifications.createChannel()
        val manager = context.getSystemService(NotificationManager::class.java)
        fun alert(change: String, sentAtMs: Long): ServerAlert {
            val (title, body) = ServerAlerts.text(change)!!
            return ServerAlert(change, sentAtMs, title, body)
        }
        fun action(change: String) = shadowOf(notifications.build(alert(change, 1L)).contentIntent).savedIntent.action
        assertEquals(MainActivity.ACTION_GATEWAY, action(ServerAlerts.BATTERY_CARE_ON))
        assertEquals(MainActivity.ACTION_GATEWAY, action(ServerAlerts.BATTERY_CARE_OFF))
        // Transcripts open their page on the Link tab, where their switch is.
        assertEquals(MainActivity.ACTION_TRANSCRIPTS, action(ServerAlerts.TRANSCRIPTS_ON))
        assertEquals(MainActivity.ACTION_TRANSCRIPTS, action(ServerAlerts.TRANSCRIPTS_OFF))
        // So does the assistant, on its own page.
        assertEquals(MainActivity.ACTION_ASSISTANT, action(ServerAlerts.RECEPTIONIST_ON))
        assertEquals(MainActivity.ACTION_ASSISTANT, action(ServerAlerts.RECEPTIONIST_OFF))
        listOf(
            ServerAlerts.PHONE_ADDED, ServerAlerts.PHONE_DISABLED, ServerAlerts.PHONE_ENABLED, ServerAlerts.PHONE_REMOVED,
            ServerAlerts.ENROLLMENT_CODE_CREATED,
        ).forEach { assertEquals(it, MainActivity.ACTION_PHONES, action(it)) }
        // Another phone restarted the server: Link › Link server, where Maintenance is.
        assertEquals(MainActivity.ACTION_SERVER, action(ServerAlerts.SERVER_RESTART))
        listOf(
            ServerAlerts.OPENAI_UNAVAILABLE, ServerAlerts.TRANSCRIPTION_STALLED, ServerAlerts.SUMMARIES_FAILING,
            ServerAlerts.BUDGET_WARNING, ServerAlerts.AI_SETTINGS,
        ).forEach { assertEquals(it, MainActivity.ACTION_AI, action(it)) }
        // Every change this app knows opens a page.
        ServerAlerts.CHANGES.forEach { assertNotNull(it, action(it)) }

        notifications.show(alert(ServerAlerts.BATTERY_CARE_OFF, 1_796_936_645_123L))
        notifications.show(alert(ServerAlerts.PHONE_REMOVED, 1_796_936_646_000L))
        assertEquals(setOf(ServerNotifications.TAG, ServerNotifications.TAG_PHONES), manager.activeNotifications.map { it.tag }.toSet())
        // Signed out by the server: “Phone removed” stays, it says why.
        notifications.cancelAll(keepPhones = true)
        assertEquals(
            listOf("Phone removed"),
            manager.activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() },
        )
        notifications.cancelAll()
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
