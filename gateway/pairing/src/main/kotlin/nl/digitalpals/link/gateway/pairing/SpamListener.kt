package nl.digitalpals.link.gateway.pairing

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.UUID
import nl.digitalpals.link.gateway.RingingCall
import nl.digitalpals.link.gateway.SpamReports
import nl.digitalpals.link.gateway.contract.SpamLabel

/** This process's suspected spam labels: the listener adds them, the poll loop reports them. */
internal object SpamLabels {
    /** Logcat tag. Its lines are fixed words only (SpamReports). */
    const val TAG = "LinkSpam"
    private val main by lazy { Handler(Looper.getMainLooper()) }
    val reports = SpamReports(SystemClock::elapsedRealtime, { delay, task -> main.postDelayed(task, delay) }) {
        Log.i(TAG, it)
    }
}

/**
 * Reads Google Phone's incoming-call notification for its spam label (gateway contract README,
 * "Suspected spam"). Drops every other notification at once, unread: another app's, one that isn't
 * an incoming call's (an ongoing or screened call's too), one posted before this call started
 * ringing, one already read for another call, and any while no call this Gateway took over rings.
 * Nothing it reads is logged, kept or sent: only one yes or no per ringing call reaches [reports],
 * and an opaque id of the notification's key, kept with the calls. Main thread.
 */
internal class SpamWatch(private val ringing: () -> RingingCall?, private val reports: SpamReports) {
    fun posted(sbn: StatusBarNotification) = posted(sbn.packageName, sbn.notification, sbn.postTime, sbn.key)

    /**
     * [postedAt]: when the notification was posted or last updated, in wall-clock milliseconds.
     * [key]: Android's key for it, the same at every update.
     */
    fun posted(pkg: String?, notification: Notification?, postedAt: Long, key: String) {
        if (pkg != SpamLabel.DIALER_PACKAGE || notification == null || notification.category != Notification.CATEGORY_CALL) return
        if (!incoming(notification)) return
        val call = try { ringing() } catch (_: RuntimeException) { null } ?: return
        // Only this ring's: an older notification, still on show, belongs to another call.
        if (postedAt < call.since - POSTED_SLACK_MILLIS) return
        // Read for another call, and not posted again since: still that call's.
        if (!reports.claim(opaque(key), postedAt, call.key)) return
        // Once per call: an update of the notification after the label sends nothing again.
        if (reports.knows(call.key)) return
        if (SpamLabel.suspectedSpam(texts(notification))) reports.seen(call)
    }

    companion object {
        /** Google Phone may post a moment before Telecom's ring start reaches this Gateway. */
        const val POSTED_SLACK_MILLIS = 2_000L

        /** 64 bits of the key's MD5: never the key, whose tag Google Phone chooses. */
        fun opaque(key: String): Long = UUID.nameUUIDFromBytes(key.toByteArray()).mostSignificantBits

        /**
         * An incoming call's notification. With Android's call style it says so (never an ongoing or
         * screened call's). Without it: one that opens the full-screen call screen and shows no call timer.
         */
        @Suppress("DEPRECATION") // Bundle.get: never a typed getter, which logs the key on a mismatch.
        fun incoming(notification: Notification): Boolean = try {
            val extras = notification.extras
            when (val type = extras?.get(Notification.EXTRA_CALL_TYPE)) {
                null -> notification.fullScreenIntent != null && extras?.get(Notification.EXTRA_SHOW_CHRONOMETER) != true
                else -> type == Notification.CallStyle.CALL_TYPE_INCOMING
            }
        } catch (_: Exception) { false }

        /**
         * The text fields the rule reads: the ticker text, every value in the extras that is a
         * CharSequence or an array of them, and the names of the call's people. Never fails: a value
         * Android can't read, or of another type, is skipped.
         */
        @Suppress("DEPRECATION") // Bundle.get: never a typed getter, which logs the key on a mismatch.
        fun texts(notification: Notification): List<CharSequence?> {
            val texts = ArrayList<CharSequence?>()
            try {
                texts += notification.tickerText
                val extras = notification.extras ?: return texts
                for (key in extras.keySet().toList()) {
                    when (val value = try { extras.get(key) } catch (_: Exception) { null }) {
                        is CharSequence -> texts += value
                        is Array<*> -> value.forEach { if (it is CharSequence) texts += it }
                        is Person -> texts += value.name
                        is Collection<*> -> value.forEach { if (it is Person) texts += it.name }
                    }
                }
            } catch (_: Exception) {}
            return texts
        }
    }
}

/**
 * Notification access for spam labels, which the owner grants once on the Pixel. Optional: calls
 * work the same without it. Android binds it only after the first unlock since a restart.
 */
class SpamListener : NotificationListenerService() {
    private val watch by lazy {
        SpamWatch({ (application as? VoiceOwner)?.ringingCall() }, SpamLabels.reports)
    }

    override fun onListenerConnected() {
        connected = this
        recheck()
    }

    override fun onListenerDisconnected() {
        if (connected === this) connected = null
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn?.let(::read)
    }

    /** The label may be on show before the call reached this Gateway. */
    private fun recheck() {
        val shown = try { activeNotifications } catch (_: RuntimeException) { null } ?: return
        shown.forEach(::read)
    }

    /** Whatever a notification holds, the listener never fails and never logs it. */
    private fun read(sbn: StatusBarNotification) {
        try { watch.posted(sbn) } catch (_: Exception) {}
    }

    companion object {
        @Volatile private var connected: SpamListener? = null

        /** A call this Gateway took over started ringing: look at what Google Phone already shows. Main thread. */
        fun ringing() {
            connected?.recheck()
        }

        fun component(context: Context) = ComponentName(context, SpamListener::class.java)

        /** Android connected this listener: it reads labels now (only after the first unlock). */
        fun running(): Boolean = connected != null

        /** The owner granted notification access to this listener. */
        fun allowed(context: Context): Boolean = try {
            context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component(context)) == true
        } catch (_: RuntimeException) { false }

        /** Android's page for this listener's access, else the list of all listeners. */
        fun settings(context: Context): List<Intent> = listOf(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(context).flattenToString()),
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
        )
    }
}
