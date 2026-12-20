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
import nl.digitalpals.link.domain.GatewayAlert
import nl.digitalpals.link.domain.GatewayNotifier
import nl.digitalpals.link.ui.MainActivity

/**
 * The “Gateway” channel: one notification per `gateway.changed` push (contract
 * section 5), each with a sound, so a pairing or switch change no one expected
 * is noticed. A later change never replaces an earlier one. The texts carry no
 * number or name, so the lock screen shows them in full. Tapping opens
 * Settings › Gateway.
 */
class GatewayNotifications(private val context: Context) : GatewayNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_gateway), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_gateway_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(alert: GatewayAlert) {
        runCatching { manager.notify(TAG, alert.notificationId, build(alert)) }
    }

    fun build(alert: GatewayAlert): Notification {
        val open = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_GATEWAY)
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
        const val CHANNEL = "gateway"
        const val TAG = "gateway"
        private const val REQUEST_CODE = 8_000
    }
}
