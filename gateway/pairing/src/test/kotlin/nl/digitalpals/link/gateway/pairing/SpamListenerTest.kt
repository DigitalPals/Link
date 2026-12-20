package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.SpannableString
import java.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.gateway.PixelGateway
import nl.digitalpals.link.gateway.RingingCall
import nl.digitalpals.link.gateway.SpamOutcome
import nl.digitalpals.link.gateway.SpamReports
import nl.digitalpals.link.gateway.VoiceCheck
import nl.digitalpals.link.gateway.VoiceSession
import nl.digitalpals.link.gateway.contract.SpamLabel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The spam label reader (gateway contract README, "Suspected spam"): Google Phone's ringing call
 * only, every text field, once per call, and nothing it reads in any log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = SpamListenerTest.Owner::class)
class SpamListenerTest {
    /** The app as Link Gateway runs it: it knows which call this Gateway took over rings now. */
    class Owner : Application(), VoiceOwner {
        var call: RingingCall? = null
        override fun ringingCall() = call
        override fun checkVoice(subscription: Int): VoiceCheck? = null
        override fun update(session: VoiceSession?, gateway: PixelGateway) = Unit
        override fun inCall() = false
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val owner get() = context as Owner
    private var now = 0L
    private val lines = mutableListOf<String>()
    private val reports = SpamReports({ now }, { _, _ -> }) { lines += it }
    private var listener: SpamListener? = null

    @After fun stop() {
        listener?.onDestroy()
        SpamLabels.reports.clear()
        SpamLabels.reports.wake = null
    }

    /** When the call this Gateway took over started ringing, on the wall clock. */
    private val ringStart = 1_765_800_000_000L
    private var keys = 0L
    private val screen get() = PendingIntent.getActivity(context, 9, Intent(), PendingIntent.FLAG_IMMUTABLE)

    /**
     * A notification as Google Phone posts one for an incoming call, [at] the ring start: it opens the
     * full-screen call screen ([incoming]). [more] adds to it.
     */
    private fun note(title: CharSequence? = null, text: CharSequence? = null, sub: CharSequence? = null,
        category: String? = Notification.CATEGORY_CALL, at: Long = ringStart, incoming: Boolean = true,
        more: Notification.Builder.() -> Unit = {}): Notification =
        Notification.Builder(context, "calls").setSmallIcon(android.R.drawable.sym_call_incoming).setWhen(at).apply {
            if (title != null) setContentTitle(title)
            if (text != null) setContentText(text)
            if (sub != null) setSubText(sub)
            if (category != null) setCategory(category)
            if (incoming) setFullScreenIntent(screen, true)
            more()
        }.build()

    /**
     * As Android posts it: Robolectric's status bar notification takes its time from [Notification.when],
     * and each notification built here has a key of its own.
     */
    private fun SpamWatch.posted(pkg: String?, notification: Notification?) =
        posted(pkg, notification, notification?.`when` ?: ringStart, "0|$pkg|${System.identityHashCode(notification)}|null|0")

    private fun ringing(id: String? = CALL_ID, since: Long = ringStart) = RingingCall(++keys, since) { id }

    /** As it reaches the listener through Android: its extras still parcelled, read on first use. */
    private fun parcelled(notification: Notification): Notification {
        val parcel = Parcel.obtain()
        return try {
            notification.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Notification.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }

    private fun logs() = ShadowLog.getLogsForTag(SpamLabels.TAG).map { it.msg }

    private fun idleFor(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    /** Android binds the listener; [shown] is what the status bar already shows then. */
    private fun connect(vararg shown: Pair<String, Notification>): SpamListener =
        Robolectric.setupService(SpamListener::class.java).also { service ->
            listener = service
            shown.forEachIndexed { i, (pkg, notification) -> shadowOf(service).addActiveNotification(pkg, i + 1, notification) }
            service.onListenerConnected()
        }

    @Test fun readsOnlyGooglePhonesCallWhileACallRings() {
        var call: RingingCall? = null
        val watch = SpamWatch({ call }, reports)
        val spam = note("Likely spam", "+31 6 12345678")
        // Nothing rings yet.
        watch.posted(DIALER, spam)
        call = ringing()
        // Another app's, one that isn't a call's, and none at all.
        watch.posted("com.example.other", spam)
        watch.posted(null, spam)
        watch.posted(DIALER, note("Likely spam", category = Notification.CATEGORY_MISSED_CALL))
        watch.posted(DIALER, note("Likely spam", category = null))
        watch.posted(DIALER, null)
        assertTrue(lines.isEmpty())
        assertFalse(reports.knows(call.key))
        // A plain incoming call first: nothing.
        watch.posted(DIALER, note("Incoming call", "+31 6 12345678"))
        assertTrue(lines.isEmpty())
        // Google Phone updates its notification with the label: one label, named by the INVITE's Call-ID.
        watch.posted(DIALER, spam)
        assertEquals(listOf(SpamReports.SEEN), lines)
        assertEquals(CALL_ID, checkNotNull(reports.take()).spam.sipCallId)
        // Later updates of the same call's notification send nothing again.
        watch.posted(DIALER, spam)
        watch.posted(DIALER, note("Suspected spam caller"))
        assertEquals(listOf(SpamReports.SEEN), lines)
        // The next call has its own: the one still on show is the last call's.
        call = ringing(OTHER_ID, since = ringStart + 45_000)
        watch.posted(DIALER, spam)
        assertEquals(listOf(SpamReports.SEEN), lines)
        watch.posted(DIALER, note("Likely spam", at = ringStart + 45_000))
        assertEquals(listOf(SpamReports.SEEN, SpamReports.SEEN), lines)
        // When the ringing call can't be read, there is no call.
        SpamWatch({ throw IllegalStateException("closed") }, reports).posted(DIALER, spam)
        assertEquals(2, lines.size)
    }

    @Test fun readsEveryTextOfTheNotification() {
        val labelled = Person.Builder().setName("Likely spam").build()
        val plain = Person.Builder().setName("Jan de Vries").build()
        val tap = PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        val fields = mapOf(
            "ticker" to note { setTicker("Likely spam") },
            "title" to note("Likely spam"),
            "text" to note(text = "Likely spam"),
            "sub text" to note(sub = "Likely spam"),
            "styled text" to note(SpannableString("Likely spam")),
            "lines" to note { setStyle(Notification.InboxStyle().addLine("Incoming call").addLine("Likely spam")) },
            "caller" to note { setStyle(Notification.CallStyle.forIncomingCall(labelled, tap, tap)) },
            "verification" to note {
                setStyle(Notification.CallStyle.forIncomingCall(plain, tap, tap).setVerificationText("Likely spam"))
            },
            "people" to note { addPerson(labelled) },
            "another extra" to note { addExtras(Bundle().apply { putCharSequence("com.example.label", "Likely spam") }) },
            "an array extra" to note {
                addExtras(Bundle().apply { putCharSequenceArray("com.example.labels", arrayOf("Incoming call", "Likely spam")) })
            },
        )
        for ((about, notification) in fields) {
            val call = ringing()
            SpamWatch({ call }, reports).posted(DIALER, notification)
            assertTrue(about, reports.knows(call.key))
        }
        // A call without the label, with values of other types beside its texts.
        val call = ringing()
        SpamWatch({ call }, reports).posted(DIALER, note("Incoming call", "+31 6 12345678") {
            setStyle(Notification.CallStyle.forIncomingCall(plain, tap, tap).setVerificationText("Verified"))
            addExtras(Bundle().apply {
                putInt("com.example.count", 3)
                putBundle("com.example.more", Bundle())
                putStringArrayList("com.example.list", arrayListOf("Incoming call"))
            })
        })
        assertFalse(reports.knows(call.key))
    }

    /**
     * Only the incoming-call notification of this ring: never one posted more than 2 s before it
     * started, an ongoing or a screened call's, or one that doesn't say it is an incoming call's.
     */
    @Test fun readsOnlyThisRingsIncomingCallNotification() {
        val person = Person.Builder().setName("Likely spam").build()
        val tap = PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        fun styled(style: Notification.Style) = note(incoming = false) { setStyle(style) }
        fun typed(type: Bundle.() -> Unit) = note("Likely spam") { addExtras(Bundle().apply(type)) }
        val cases = listOf(
            Triple("posted 2.001 s before the ring", note("Likely spam", at = ringStart - 2_001), false),
            Triple("posted 2 s before the ring", note("Likely spam", at = ringStart - 2_000), true),
            Triple("updated while it rings", note("Likely spam", at = ringStart + 30_000), true),
            Triple("incoming call style", styled(Notification.CallStyle.forIncomingCall(person, tap, tap)), true),
            Triple("ongoing call style", styled(Notification.CallStyle.forOngoingCall(person, tap)), false),
            Triple("screening call style", styled(Notification.CallStyle.forScreeningCall(person, tap, tap)), false),
            Triple("ongoing, full screen", note { setStyle(Notification.CallStyle.forOngoingCall(person, tap)) }, false),
            Triple("unknown call type", typed { putInt(Notification.EXTRA_CALL_TYPE, 0) }, false),
            Triple("call type of another kind", typed { putString(Notification.EXTRA_CALL_TYPE, "1") }, false),
            Triple("no style, full screen", note("Likely spam"), true),
            Triple("no style, not full screen", note("Likely spam", incoming = false), false),
            Triple("no style, a call timer", note("Likely spam") { setUsesChronometer(true) }, false),
        )
        for ((about, notification, read) in cases) {
            for (shown in listOf(notification, parcelled(notification))) {
                val call = ringing()
                SpamWatch({ call }, reports).posted(DIALER, shown)
                assertEquals(about, read, reports.knows(call.key))
            }
        }
    }

    /**
     * Extras of an unexpected type, also still parcelled as Android delivers them: the listener reads
     * on, never fails, and nothing, not even a key, reaches any log.
     */
    @Test fun readsExtrasOfAnyTypeWithoutFailingOrLogging() {
        val odd = note("Likely spam", "+31 6 12345678").apply {
            extras.putParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, arrayListOf<Parcelable>(Intent("com.example.not.a.person")))
            extras.putInt(Notification.EXTRA_CALL_PERSON, 7)
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Intent("com.example.not.a.person"))
            extras.putParcelableArray("com.example.people", arrayOf<Parcelable>(Intent("com.example.not.a.person")))
        }
        for (shown in listOf(odd, parcelled(odd))) {
            val call = ringing()
            SpamWatch({ call }, reports).posted(DIALER, shown)
            assertTrue(reports.knows(call.key))
        }
        val unlabelled = parcelled(note("Incoming call").apply {
            extras.putParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, arrayListOf<Parcelable>(Intent("com.example.not.a.person")))
            extras.putString(Notification.EXTRA_CALL_PERSON, "Jan de Vries")
        })
        val call = ringing()
        SpamWatch({ call }, reports).posted(DIALER, unlabelled)
        assertFalse(reports.knows(call.key))
        val everything = ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable}" }
        for (secret in listOf(Notification.EXTRA_PEOPLE_LIST, Notification.EXTRA_CALL_PERSON, Notification.EXTRA_MESSAGING_PERSON,
            "com.example", "12345678", "Likely", "Jan de Vries")) {
            assertFalse(secret, everything.contains(secret))
        }
        // Through the service too: a notification it can't read at all is dropped.
        val service = connect()
        owner.call = ringing()
        service.onNotificationPosted(null)
        assertTrue(logs().isEmpty())
    }

    /** gateway/contract/fixtures/spam-labels.json, each case's fields in a real notification's places. */
    @Test fun followsTheSharedVectorsThroughTheListener() {
        val json = checkNotNull(javaClass.getResource("/spam-labels.json")).readText()
        val cases = Json.parseToJsonElement(json).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 50)
        for (case in cases) {
            val about = case.getValue("about").jsonPrimitive.content
            val texts = case.getValue("texts").jsonArray.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            val notification = note(texts.getOrNull(0), texts.getOrNull(1), texts.getOrNull(2)) {
                addExtras(Bundle().apply {
                    texts.drop(3).forEachIndexed { i, text -> if (text != null) putCharSequence("com.example.field$i", text) }
                })
            }
            val call = ringing()
            SpamWatch({ call }, reports).posted(DIALER, notification)
            assertEquals(about, case.getValue("spam").jsonPrimitive.boolean, reports.knows(call.key))
        }
    }

    /** Google Phone may show the label before the call reaches this Gateway: it looks again when the call rings. */
    @Test fun looksAtWhatGooglePhoneShowsWhenACallStartsRinging() {
        val service = connect()
        val shown = shadowOf(service)
        shown.addActiveNotification("com.example.other", 1, note("Likely spam"))
        shown.addActiveNotification(DIALER, 2, note("Likely spam", "+31 6 12345678"))
        // Nothing rings: nothing is read.
        SpamListener.ringing()
        assertTrue(logs().isEmpty())
        val call = ringing()
        owner.call = call
        SpamListener.ringing()
        assertEquals(listOf(SpamReports.SEEN), logs())
        assertTrue(SpamLabels.reports.knows(call.key))
        // Updates of the same call's notification send nothing again.
        service.activeNotifications.forEach(service::onNotificationPosted)
        SpamListener.ringing()
        assertEquals(listOf(SpamReports.SEEN), logs())
        // The next call, 45 s later: the last call's notification, still on show, is not its label.
        val next = ringing(OTHER_ID, since = ringStart + 45_000)
        owner.call = next
        SpamListener.ringing()
        service.activeNotifications.forEach(service::onNotificationPosted)
        assertEquals(listOf(SpamReports.SEEN), logs())
        assertFalse(SpamLabels.reports.knows(next.key))
        // Its own, posted while it rings.
        shown.addActiveNotification(DIALER, 3, note("Likely spam", "+31 6 12345678", at = ringStart + 45_400))
        service.onNotificationPosted(service.activeNotifications.single { it.id == 3 })
        assertEquals(listOf(SpamReports.SEEN, SpamReports.SEEN), logs())
        // Once Android disconnects the listener, a ringing call reads nothing.
        service.onListenerDisconnected()
        owner.call = ringing()
        SpamListener.ringing()
        assertEquals(2, logs().size)
        // Connected again, it looks at once, in case a call already rings.
        connect(DIALER to note("Likely spam"))
        assertEquals(listOf(SpamReports.SEEN, SpamReports.SEEN, SpamReports.SEEN), logs())
    }

    /**
     * A notification read for one call never labels another: not when the next call rings 1.8 s
     * later with it still on show, nor when the listener looks again. Posted again, it may.
     */
    @Test fun aNotificationReadForOneCallNeverLabelsAnother() {
        val service = connect()
        shadowOf(service).addActiveNotification(DIALER, 2, note("Likely spam", "+31 6 12345678"))
        owner.call = ringing()
        SpamListener.ringing()
        assertEquals(listOf(SpamReports.SEEN), logs())
        // The next ring, 1.8 s later, the first call's notification still on show: within the 2 s slack.
        val second = ringing(OTHER_ID, since = ringStart + 1_800)
        owner.call = second
        SpamListener.ringing()
        service.activeNotifications.forEach(service::onNotificationPosted)
        assertEquals(listOf(SpamReports.SEEN), logs())
        assertFalse(SpamLabels.reports.knows(second.key))
        // Google Phone posts it again (same key, a newer time): now it speaks for the second call.
        val shown = service.activeNotifications.single()
        SpamWatch({ owner.call }, SpamLabels.reports).posted(DIALER, shown.notification, ringStart + 1_900, shown.key)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.SEEN), logs())
        assertTrue(SpamLabels.reports.knows(second.key))
        // Unpairing forgets which call each was read for.
        SpamLabels.reports.clear()
        val third = ringing(since = ringStart + 1_800)
        owner.call = third
        SpamListener.ringing()
        assertTrue(SpamLabels.reports.knows(third.key))
    }

    /**
     * A look at the updated notification, then the queued callback for its older version: the next
     * call, 1.8 s later, still doesn't get the updated one.
     */
    @Test fun anOlderCallbackAfterANewerLookLabelsNoOtherCall() {
        var current = ringing()
        val watch = SpamWatch({ current }, reports)
        val updated = note("Likely spam")
        watch.posted(DIALER, updated, ringStart + 500, "0|$DIALER|2|null|0")
        assertTrue(reports.knows(current.key))
        watch.posted(DIALER, note("Incoming call"), ringStart + 100, "0|$DIALER|2|null|0")
        current = ringing(OTHER_ID, since = ringStart + 1_800)
        watch.posted(DIALER, updated, ringStart + 500, "0|$DIALER|2|null|0")
        assertFalse(reports.knows(current.key))
        // Posted again for it, later than anything seen: then it speaks for this call.
        watch.posted(DIALER, updated, ringStart + 1_900, "0|$DIALER|2|null|0")
        assertTrue(reports.knows(current.key))
    }

    /** The real wiring: SpamLabels on the main thread, waiting up to 5 s for the INVITE's Call-ID. */
    @Test fun waitsUpToFiveSecondsForTheInvitesCallId() {
        val wakes = mutableListOf<Long>()
        SpamLabels.reports.wake = { wakes += it }
        val service = connect()
        var id: String? = null
        owner.call = RingingCall(++keys, ringStart) { id }
        shadowOf(service).addActiveNotification(DIALER, 2, note("Likely spam", "+31 6 12345678"))
        service.onNotificationPosted(service.activeNotifications.single())
        assertEquals(listOf(SpamReports.SEEN), logs())
        idleFor(4_900)
        assertTrue(wakes.isEmpty())
        id = CALL_ID
        idleFor(100)
        // The poll loop is asked for an extra poll at once.
        assertEquals(listOf(0L), wakes)
        checkNotNull(SpamLabels.reports.take()).let {
            assertEquals(CALL_ID, it.spam.sipCallId)
            it.settle(SpamOutcome.reported)
        }
        assertEquals(listOf(SpamReports.SEEN, SpamReports.REPORTED), logs())
        // No INVITE within 5 s: dropped. Each call with a notification of its own.
        owner.call = ringing(null, since = ringStart + 60_000)
        shadowOf(service).addActiveNotification(DIALER, 3, note("Likely spam", at = ringStart + 60_000))
        SpamListener.ringing()
        idleFor(4_900)
        assertEquals(SpamReports.SEEN, logs().last())
        idleFor(100)
        assertEquals(SpamReports.NO_CALL_ID, logs().last())
        // A Call-ID of another form: dropped at once, never sent.
        owner.call = ringing("a84b4c76e66710@pc33.example.com", since = ringStart + 120_000)
        shadowOf(service).addActiveNotification(DIALER, 4, note("Likely spam", at = ringStart + 120_000))
        SpamListener.ringing()
        assertEquals(SpamReports.NO_CALL_ID, logs().last())
        assertEquals(listOf(0L), wakes)
        assertEquals(null, SpamLabels.reports.take())
    }

    @Test fun logsOnlyFixedWords() {
        val service = connect()
        owner.call = ringing()
        // With CallStyle the title is the caller's name; the label is in another field.
        shadowOf(service).addActiveNotification(DIALER, 2, note(text = "Likely spam", sub = "+31 6 12345678") {
            setStyle(Notification.CallStyle.forIncomingCall(Person.Builder().setName("Jan de Vries").build(),
                PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE),
                PendingIntent.getActivity(context, 1, Intent(), PendingIntent.FLAG_IMMUTABLE)))
        })
        SpamListener.ringing()
        idleFor(SpamReports.WINDOW_MILLIS)
        val fixed = setOf(SpamReports.SEEN, SpamReports.REPORTED, SpamReports.NO_CALL_ID, SpamReports.NOT_ACCEPTED,
            SpamReports.REFUSED, SpamReports.TIMED_OUT)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.TIMED_OUT), logs())
        assertTrue(logs().all { it in fixed })
        val everything = ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable}" }
        for (secret in listOf("12345678", "Likely", "Jan de Vries", DIALER, CALL_ID, "android.title")) {
            assertFalse(secret, everything.contains(secret))
        }
    }

    @Test fun asksForNotificationAccessOnItsOwnPage() {
        val component = SpamListener.component(context)
        assertFalse(SpamListener.allowed(context))
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(component, true)
        assertTrue(SpamListener.allowed(context))
        val (detail, all) = SpamListener.settings(context)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, detail.action)
        assertEquals(component.flattenToString(), detail.getStringExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME))
        assertEquals(SpamListener::class.java.name, component.className)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, all.action)
    }

    /** Only Android may bind it, and only after the first unlock: it reads nothing before then. */
    @Test fun theManifestDeclaresTheListener() {
        val info: ServiceInfo = context.packageManager.getServiceInfo(SpamListener.component(context), 0)
        assertEquals(Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE, info.permission)
        assertTrue(info.exported)
        assertFalse(info.directBootAware)
        val found = context.packageManager.queryIntentServices(
            Intent(NotificationListenerService.SERVICE_INTERFACE).setPackage(context.packageName), 0)
        assertNotNull(found.singleOrNull { it.serviceInfo.name == SpamListener::class.java.name })
    }

    private companion object {
        const val DIALER = SpamLabel.DIALER_PACKAGE
        const val CALL_ID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
        const val OTHER_ID = "0f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
    }
}
