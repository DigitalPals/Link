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
import nl.digitalpals.link.domain.LineAlert
import nl.digitalpals.link.domain.LineNotifier
import nl.digitalpals.link.ui.MainActivity

/**
 * The “Line status” channel: one notification per issue (contract section 5.3),
 * so “Pixel reconnected for calls” replaces “Calls can't reach you”, quietly: only “down”
 * makes a sound. The texts carry no number or name, so the lock screen shows
 * them in full. Tapping opens Settings.
 */
class LineNotifications(private val context: Context) : LineNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_line), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_line_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(alert: LineAlert) {
        runCatching { manager.notify(TAG, alert.notificationId, build(alert)) }
    }

    fun build(alert: LineAlert): Notification {
        val open = PendingIntent.getActivity(
            context,
            REQUEST_BASE + alert.notificationId,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_THIS_PHONE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_link_mark)
            .setContentTitle(alert.title)
            .setContentText(alert.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.body))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(alert.silent)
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
        const val CHANNEL = "line"
        const val TAG = "line"
        private const val REQUEST_BASE = 7_000
    }
}
