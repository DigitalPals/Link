package nl.digitalpals.link.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import nl.digitalpals.link.R
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.CallerText
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.ui.CallActivity
import nl.digitalpals.link.ui.MainActivity

/**
 * The CallStyle call notification and the missed-call notifications (design README section 5.1).
 * [photo] is the caller's contact photo when it is already in memory (never loaded here).
 */
class CallNotifications(private val context: Context, private val photo: (String) -> Bitmap? = { null }) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        val ringtone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val incoming = NotificationChannel(CHANNEL_INCOMING, context.getString(R.string.channel_incoming), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.channel_incoming_desc)
            setSound(
                ringtone,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 800, 600, 800, 600)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val ongoing = NotificationChannel(CHANNEL_ONGOING, context.getString(R.string.channel_ongoing), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = context.getString(R.string.channel_ongoing_desc)
            setSound(null, null)
            enableVibration(false)
        }
        val missed = NotificationChannel(CHANNEL_MISSED, context.getString(R.string.channel_missed), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = context.getString(R.string.channel_missed_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannels(listOf(incoming, ongoing, missed))
    }

    fun build(ui: CallUi): Notification {
        val title = callerTitle(ui)
        val icon = ui.number?.takeIf { ui.name != null }?.let { runCatching { photo(it) }.getOrNull() }
        val person = person(ui, icon)
        val open = PendingIntent.getActivity(
            context, 1, Intent(context, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (ui.phase == CallPhase.RINGING) {
            // Answer, Decline and Assistant carry the ring they were posted for (contract 4.2,
            // Rings): pressed after the put-through started, they do nothing to it.
            val answer = PendingIntent.getActivity(
                context, 2,
                CallKeyExtras.put(Intent(context, CallActivity::class.java).setAction(CallActivity.ACTION_ANSWER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), ui.key),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            NotificationCompat.Builder(context, CHANNEL_INCOMING)
                .setStyle(NotificationCompat.CallStyle.forIncomingCall(person, action(CallActionReceiver.ACTION_DECLINE, 3, ui), answer))
                .setFullScreenIntent(open, true)
                .setContentText(withSpamLabel(ui, if (ui.serverReachable) incomingDetail(ui) else "Link server out of reach"))
                .apply {
                    // CallStyle shows Decline, at most one action of the app's own, then Answer.
                    if (ui.canSendToAssistant) {
                        addAction(
                            NotificationCompat.Action.Builder(
                                IconCompat.createWithResource(context, R.drawable.ic_assistant),
                                ReceptionistRules.SEND,
                                action(CallActionReceiver.ACTION_ASSISTANT, 5, ui),
                            ).build(),
                        )
                    }
                    // A put-through: who the caller said they are and why goes in the text; the header says it was screened.
                    if (ui.screened && ui.serverReachable && screenedLine(ui) != null) setSubText(ReceptionistRules.SCREENED)
                }
        } else {
            NotificationCompat.Builder(context, CHANNEL_ONGOING)
                .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, action(CallActionReceiver.ACTION_HANGUP, 4, ui)))
                .setContentText(
                    // While Link waits for the Pixel's audio, as before the leg connected.
                    when (ui.shownPhase) {
                        CallPhase.CONNECTED -> ui.codec ?: "Link call"
                        CallPhase.ANSWERING -> "Connecting…"
                        else -> "Calling…"
                    },
                )
                .apply {
                    ui.connectedAtMs?.takeIf { !ui.awaitingAudio }?.let { setWhen(it).setShowWhen(true).setUsesChronometer(true) }
                }
        }
        return builder
            .setSmallIcon(R.drawable.ic_link_mark)
            .setContentTitle(title)
            .setContentIntent(open)
            // The person with a tel: URI is what Do Not Disturb's “calls from contacts/starred” matches.
            .addPerson(person)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(ContextCompat.getColor(context, R.color.link_primary))
            .build()
            .apply { if (ui.phase == CallPhase.RINGING && ui.ringing) flags = flags or Notification.FLAG_INSISTENT }
    }

    fun post(ui: CallUi): Boolean = runCatching { manager.notify(CALL_ID, build(ui)) }.isSuccess

    fun cancelCall() = manager.cancel(CALL_ID)

    /** Private on the lock screen; the public version carries no number or name (board 3). */
    fun postMissed(ui: CallUi) {
        runCatching { manager.notify(MISSED_TAG, ui.callId.hashCode(), buildMissed(ui)) }
    }

    fun buildMissed(ui: CallUi): Notification {
        val title = callerTitle(ui)
        val detail = ui.end?.detail
        val open = PendingIntent.getActivity(
            context, ui.callId.hashCode(),
            Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_RECENTS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val public = NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(R.drawable.ic_link_mark)
            .setContentTitle("Missed call")
            .setContentText("Link")
            .build()
        val builder = NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(R.drawable.ic_link_mark)
            .setContentTitle("Missed call")
            .setContentText(listOfNotNull(title, ui.number?.takeIf { ui.name != null }?.let(PhoneFormat::display), detail).joinToString(" · "))
            .addPerson(person(ui))
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setColor(ContextCompat.getColor(context, R.color.link_primary))
        ui.number?.let { number ->
            val callBack = PendingIntent.getActivity(
                context, ui.callId.hashCode() + 1,
                Intent(context, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_DIAL)
                    .putExtra(MainActivity.EXTRA_NUMBER, number)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "Call back", callBack)
        }
        return builder.build()
    }

    fun cancelMissed() = manager.activeNotifications.filter { it.tag == MISSED_TAG }.forEach { manager.cancel(MISSED_TAG, it.id) }

    private fun action(action: String, requestCode: Int, ui: CallUi): PendingIntent = PendingIntent.getBroadcast(
        context, requestCode,
        CallKeyExtras.put(Intent(context, CallActionReceiver::class.java).setAction(action), ui.key),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * “06 1234 5678 · Mobile · Incoming call”. A put-through says what the caller told the
     * assistant once the call view brought it (“Jan de Vries: About the quote”), else
     * “Screened by the assistant” (contract 4.16: never from the push). A call the Pixel
     * labelled starts with “Suspected spam” (4.19), also when the label comes while it rings.
     */
    private fun incomingDetail(ui: CallUi): String = screenedLine(ui) ?: run {
        val what = if (ui.screened) ReceptionistRules.SCREENED else "Incoming call"
        when {
            !ui.numberLoaded -> what
            ui.number != null -> listOfNotNull(CallerText.numberLine(ui) ?: PhoneFormat.kindLabel(ui.number), what).joinToString(" · ")
            else -> what
        }
    }

    /** The label goes first, beside the caller in the title; it never replaces the number, also while Link is out of reach. */
    private fun withSpamLabel(ui: CallUi, text: String): String =
        if (ui.suspectedSpam) "${ReceptionistRules.SUSPECTED_SPAM} · $text" else text

    private fun screenedLine(ui: CallUi): String? =
        if (ui.screened) ReceptionistRules.screenedLine(ui.screenedName, ui.screenedReason) else null

    companion object {
        const val CHANNEL_INCOMING = "incoming"
        const val CHANNEL_ONGOING = "ongoing"
        const val CHANNEL_MISSED = "missed"
        const val CALL_ID = 1
        const val MISSED_TAG = "missed"

        /** The caller as the call screens name them: “Link” until the number is known (README 2.1). */
        fun callerTitle(ui: CallUi): String = CallerText.title(ui)

        /** The CallStyle person: the name or number, a `tel:` URI once the number is known, and the contact's photo (the large icon). */
        fun person(ui: CallUi, icon: Bitmap? = null): Person = Person.Builder()
            .setName(callerTitle(ui))
            .apply { ui.number?.let { setUri("tel:$it") } }
            .apply { icon?.let { setIcon(IconCompat.createWithBitmap(it)) } }
            .setImportant(true)
            .build()

        fun endLine(ui: CallUi): String? = ui.end?.let { e -> listOfNotNull(e.title, e.detail).joinToString(" · ") }
    }
}
