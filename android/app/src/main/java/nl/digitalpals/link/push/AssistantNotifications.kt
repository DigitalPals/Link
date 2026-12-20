package nl.digitalpals.link.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import nl.digitalpals.link.R
import nl.digitalpals.link.domain.AnsweringAlert
import nl.digitalpals.link.domain.AnsweringNotifier
import nl.digitalpals.link.domain.AssistantAlert
import nl.digitalpals.link.domain.AssistantNotifier
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.ui.AssistantCallActivity
import nl.digitalpals.link.ui.MainActivity

/**
 * The “Assistant messages” channel: one notification per call on which the assistant took a
 * message (`assistant.message`, contract 5.6). The words are fixed and carry no name, number or
 * reason, so the lock screen shows them in full. Tapping opens the call's detail, where the
 * message is read.
 */
class AssistantNotifications(private val context: Context) : AssistantNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_assistant), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_assistant_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(alert: AssistantAlert) {
        runCatching { manager.notify(TAG, alert.notificationId, build(alert)) }
    }

    fun build(alert: AssistantAlert): Notification {
        // A request code per call: each notification keeps its own call id.
        val open = PendingIntent.getActivity(
            context,
            alert.notificationId,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_CALL_DETAIL)
                .putExtra(MainActivity.EXTRA_CALL_ID, alert.callId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_link_mark)
            .setContentTitle(alert.title)
            .setContentText(alert.body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setColor(ContextCompat.getColor(context, R.color.link_primary))
            .build()
    }

    override fun cancelAll() {
        runCatching { manager.activeNotifications.filter { it.tag == TAG }.forEach { manager.cancel(TAG, it.id) } }
    }

    companion object {
        const val CHANNEL = "assistant"
        const val TAG = "assistant"
    }
}

/**
 * The “Assistant calls” channel: one notification per call the assistant answers
 * (`assistant.answered`, contract 5.7), naming the caller as this phone does; a suspected spam
 * call (4.19) says so, with the caller beside the app's name. It is private on
 * the lock screen, where the contract's neutral words show instead. Tapping it opens the live
 * view (the live transcript and Pick up). It goes when the push's lifetime ends, when the live
 * view shows the call, and when the call ends or a phone takes it.
 */
class AnsweringNotifications(private val context: Context) : AnsweringNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_assistant_calls), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_assistant_calls_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(alert: AnsweringAlert) {
        runCatching { manager.notify(TAG, alert.notificationId, build(alert)) }
    }

    fun build(alert: AnsweringAlert, nowMs: Long = System.currentTimeMillis()): Notification {
        val open = PendingIntent.getActivity(
            context,
            alert.notificationId,
            AssistantCallActivity.intent(context, alert.callId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // The lock screen: the contract's words, never the name or number. A suspected spam
        // call's own words name nobody either.
        val neutral = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_assistant)
            .setContentTitle(if (alert.suspectedSpam) ReceptionistRules.SPAM_ANSWERING_TITLE else ReceptionistRules.ANSWERING_ALERT_TITLE)
            .setContentText(if (alert.suspectedSpam) ReceptionistRules.SPAM_ANSWERING_BODY else ReceptionistRules.ANSWERING_ALERT_BODY)
            .setColor(ContextCompat.getColor(context, R.color.link_primary))
            .build()
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_assistant)
            .setContentTitle(alert.title)
            .setContentText(alert.body)
            .apply {
                // A suspected spam call: the words in full, and the caller beside the app's name.
                if (alert.suspectedSpam) {
                    setStyle(NotificationCompat.BigTextStyle().bigText(alert.body))
                    alert.caller?.let(::setSubText)
                }
            }
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(if (alert.private) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .apply { if (alert.private) setPublicVersion(neutral) }
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter((alert.expiresAtMs - nowMs).coerceAtLeast(1_000L))
            .setColor(ContextCompat.getColor(context, R.color.link_primary))
            .build()
    }

    override fun cancel(callId: String) {
        runCatching { manager.cancel(TAG, callId.hashCode()) }
    }

    override fun cancelAll() {
        runCatching { manager.activeNotifications.filter { it.tag == TAG }.forEach { manager.cancel(TAG, it.id) } }
    }

    companion object {
        const val CHANNEL = "assistant_calls"
        const val TAG = "assistant_answering"
    }
}
