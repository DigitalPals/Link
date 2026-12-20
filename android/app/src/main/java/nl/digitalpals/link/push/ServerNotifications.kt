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
import nl.digitalpals.link.domain.ServerAlert
import nl.digitalpals.link.domain.ServerAlerts
import nl.digitalpals.link.domain.ServerNotifier
import nl.digitalpals.link.ui.MainActivity

/**
 * The “Shared settings” channel: one notification per `server.changed` push
 * (docs/server-settings.md, sections A and B), in the Gateway channel's style: each with a
 * sound, a later change never replacing an earlier one, shown in full on the lock screen
 * (the texts are fixed and carry no number or name). Tapping a quiet hours notice opens
 * Link › Quiet hours, a battery care notice Link › Link Gateway, a transcripts or assistant
 * notice its page (its switch), a phone notice Link › Phones (behind its check), and a server
 * restart Link › Link server. Phone notices have their own tag, so they can stay when the
 * server signs this phone out.
 */
class ServerNotifications(private val context: Context) : ServerNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_server), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_server_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(alert: ServerAlert) {
        runCatching { manager.notify(tagFor(alert.change), alert.notificationId, build(alert)) }
    }

    fun build(alert: ServerAlert): Notification {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.action = when {
            ServerAlerts.aboutQuietHours(alert.change) -> MainActivity.ACTION_QUIET_HOURS
            ServerAlerts.aboutBatteryCare(alert.change) -> MainActivity.ACTION_GATEWAY
            ServerAlerts.aboutTranscripts(alert.change) -> MainActivity.ACTION_TRANSCRIPTS
            ServerAlerts.aboutReceptionist(alert.change) -> MainActivity.ACTION_ASSISTANT
            ServerAlerts.aboutAi(alert.change) -> MainActivity.ACTION_AI
            ServerAlerts.aboutPhones(alert.change) -> MainActivity.ACTION_PHONES
            ServerAlerts.aboutServer(alert.change) -> MainActivity.ACTION_SERVER
            else -> null
        }
        val open = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_link_mark)
            .setContentTitle(alert.title)
            .setContentText(alert.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.body))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setColor(ContextCompat.getColor(context, R.color.link_primary))
            .build()
    }

    override fun cancelAll(keepPhones: Boolean) {
        val tags = if (keepPhones) setOf(TAG) else setOf(TAG, TAG_PHONES)
        runCatching { manager.activeNotifications.filter { it.tag in tags }.forEach { manager.cancel(it.tag, it.id) } }
    }

    companion object {
        const val CHANNEL = "server"
        const val TAG = "server"
        const val TAG_PHONES = "server.phones"

        fun tagFor(change: String): String = if (ServerAlerts.aboutPhones(change)) TAG_PHONES else TAG
        private const val REQUEST_CODE = 8_100
    }
}
