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
import nl.digitalpals.link.store.WhatsAppNotifier
import nl.digitalpals.link.ui.MainActivity

/**
 * One notification per WhatsApp chat in its own channel (contract 5.8): the chat's name and
 * “New WhatsApp message”, never the text, a number or a sender. The push carried only the
 * opaque chat id; the name comes from the changes Link read over pinned HTTPS and this phone's
 * contacts. On the lock screen the public version says “New WhatsApp message” and nothing else.
 * It opens the chat in the WhatsApp lane, and it never rings.
 */
class WhatsAppNotifications(private val context: Context) : WhatsAppNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_whatsapp), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_whatsapp_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(chatId: String, title: String, count: Int) {
        runCatching { manager.notify("$TAG:$chatId", CHAT_ID, build(chatId, title, count)) }
    }

    fun build(chatId: String, title: String, count: Int): Notification = base(open(chatId, CHAT_ID))
        // The in-app title may fall back to a formatted number, or include one in a name.
        .setContentTitle(title.takeIf { it.isNotBlank() && it.none(Char::isDigit) } ?: "WhatsApp")
        .setContentText(text(count))
        .setNumber(count.coerceAtLeast(1))
        .setPublicVersion(public())
        .build()

    override fun showUnknown() {
        val n = base(open(null, UNKNOWN_ID))
            .setContentTitle("WhatsApp")
            .setContentText("New WhatsApp message")
            .setPublicVersion(public())
            .build()
        runCatching { manager.notify(TAG, UNKNOWN_ID, n) }
    }

    override fun cancel(chatId: String) {
        runCatching {
            manager.cancel("$TAG:$chatId", CHAT_ID)
            manager.cancel(TAG, UNKNOWN_ID)
        }
    }

    override fun cancelAll() {
        runCatching {
            manager.activeNotifications.filter { it.tag == TAG || it.tag?.startsWith("$TAG:") == true }
                .forEach { manager.cancel(it.tag, it.id) }
        }
    }

    private fun base(content: PendingIntent) = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_link_mark)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setContentIntent(content)
        .setAutoCancel(true)
        .setColor(ContextCompat.getColor(context, R.color.link_primary))

    private fun public(): Notification = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_link_mark)
        .setContentTitle("New WhatsApp message")
        .setContentText("Link")
        .build()

    private fun open(chatId: String?, requestCode: Int): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_WHATSAPP)
            .apply {
                if (chatId != null) {
                    // PendingIntent ignores extras when matching. A hash can alias another chat.
                    identifier = chatId
                    putExtra(MainActivity.EXTRA_CHAT_ID, chatId)
                }
            }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CHANNEL = "whatsapp"
        const val TAG = "whatsapp"
        private const val UNKNOWN_ID = 0
        private const val CHAT_ID = 1

        /** The line under the chat's name: how many, never what. */
        fun text(count: Int): String = if (count > 1) "$count new WhatsApp messages" else "New WhatsApp message"
    }
}
