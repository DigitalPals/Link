package nl.digitalpals.link.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import nl.digitalpals.link.R
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.domain.ContactMatch
import nl.digitalpals.link.domain.ContactNumber
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.store.SmsNotifier
import nl.digitalpals.link.ui.MainActivity

/**
 * One notification per conversation in the Messages channel (docs/sms.md 5.4). The text was
 * fetched over pinned HTTPS after a push that carried only the message id; on the lock screen
 * the public version says “New message” and nothing else. The sender is a [Person] with the
 * contact's name (from this phone's address book, [contactFor]) and a `tel:` URI.
 */
class MessageNotifications(
    private val context: Context,
    private val scope: CoroutineScope? = null,
    private val contactFor: suspend (String) -> ContactMatch? = { null },
) : SmsNotifier {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_messages_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    override fun show(message: SmsMessage, stillWanted: () -> Boolean) {
        val s = scope
        if (s == null) {
            if (stillWanted()) post(message, null)
            return
        }
        // A cold start may not have read the address book yet: one lookup, off the main thread.
        s.launch {
            val contact = runCatching { contactFor(message.peer) }.getOrNull()
            // The conversation may have been opened during the lookup: then no notification.
            if (stillWanted()) post(message, contact)
        }
    }

    private fun post(message: SmsMessage, contact: ContactMatch?) {
        runCatching { manager.notify(TAG, message.peer.hashCode(), build(message, contact)) }
    }

    fun build(message: SmsMessage, contact: ContactMatch?): Notification {
        val title = contact?.name ?: SmsRules.title(message.peer)
        val sender = sender(message.peer, title)
        val at = SmsRules.parse(message.createdAt) ?: Instant.now()
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
            .addMessage(message.body, at.toEpochMilli(), sender)
        return base(open(message.peer, message.peer.hashCode()))
            .setContentTitle(title)
            .setContentText(message.body)
            .setStyle(style)
            .addPerson(sender)
            .setPublicVersion(public())
            .build()
    }

    /** The sender: a `tel:` URI only for a number (not for “Odido”), so the system can match a contact. */
    private fun sender(peer: String, name: String): Person = Person.Builder()
        .setName(name)
        .setKey(peer)
        .apply { if (ContactNumber.key(peer) != null && peer.all { it.isDigit() || it == '+' }) setUri("tel:$peer") }
        .build()

    override fun showUnknown() {
        val builder = base(open(null, UNKNOWN_ID))
            .setContentTitle("New message")
            .setContentText("Open Link to read it.")
            .setPublicVersion(public())
        runCatching { manager.notify(TAG, UNKNOWN_ID, builder.build()) }
    }

    override fun cancel(peer: String) {
        runCatching {
            manager.cancel(TAG, peer.hashCode())
            manager.cancel(TAG, UNKNOWN_ID)
        }
    }

    override fun cancelAll() {
        runCatching { manager.activeNotifications.filter { it.tag == TAG }.forEach { manager.cancel(TAG, it.id) } }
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
        .setContentTitle("New message")
        .setContentText("Link")
        .build()

    private fun open(peer: String?, requestCode: Int): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_MESSAGES)
            .apply { if (peer != null) putExtra(MainActivity.EXTRA_PEER, peer) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CHANNEL = "messages"
        const val TAG = "sms"
        private const val UNKNOWN_ID = 0
    }
}
