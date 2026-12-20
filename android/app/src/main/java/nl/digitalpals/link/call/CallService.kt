package nl.digitalpals.link.call

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.R
import nl.digitalpals.link.domain.CallUi

/**
 * Keeps the process alive and in the foreground for the length of a call:
 * type `phoneCall` while ringing, plus `microphone` once the call has the mic.
 */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = LinkApp.graph(this)
        val ui = graph.callManager.call.value
        if (ui == null) {
            // Satisfy startForegroundService()'s contract before stopping when the call ended before onStartCommand ran.
            val fallback = NotificationCompat.Builder(this, CallNotifications.CHANNEL_ONGOING)
                .setSmallIcon(R.drawable.ic_link_mark)
                .setContentTitle("Link")
                .setSilent(true)
                .build()
            runCatching {
                ServiceCompat.startForeground(this, CallNotifications.CALL_ID, fallback, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val mic = intent?.getBooleanExtra(EXTRA_MIC, false) == true || micGranted
        val notification = graph.notifications.build(ui)
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try {
            ServiceCompat.startForeground(this, CallNotifications.CALL_ID, notification, type)
            if (mic) micGranted = true
        } catch (e: RuntimeException) {
            // Microphone type refused from the background: keep the phone-call type.
            Log.w(TAG, "startForeground(type=$type) refused: ${e.javaClass.simpleName}")
            runCatching {
                ServiceCompat.startForeground(this, CallNotifications.CALL_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        micGranted = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LinkCallService"
        const val EXTRA_MIC = "mic"

        @Volatile
        private var micGranted = false
    }
}

/** [CallHost] on Android: the foreground service plus the notifications. */
class AndroidCallHost(private val context: Context, private val notifications: CallNotifications) : CallHost {
    @Volatile
    private var started = false

    override fun showCall(ui: CallUi): Boolean {
        if (!started) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, CallService::class.java))
                started = true
            } catch (e: IllegalStateException) {
                // Not allowed to start a foreground service now (for example a
                // push that arrived deprioritised): the notification alone still rings.
                Log.w("LinkCallHost", "foreground service refused: ${e.javaClass.simpleName}")
            }
        }
        return notifications.post(ui)
    }

    override suspend fun ringSoundState(): String? = withContext(Dispatchers.IO) {
        // Read settings after posting. A policy exception may still allow this particular caller.
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = manager.getNotificationChannel(CallNotifications.CHANNEL_INCOMING)
            val audio = context.getSystemService(AudioManager::class.java)
            when {
                channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE -> "channel_off"
                channel.sound == null || channel.importance < NotificationManager.IMPORTANCE_DEFAULT -> "channel_silent"
                manager.currentInterruptionFilter in setOf(NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                    NotificationManager.INTERRUPTION_FILTER_ALARMS, NotificationManager.INTERRUPTION_FILTER_NONE) -> "dnd"
                audio.ringerMode == AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                audio.ringerMode == AudioManager.RINGER_MODE_SILENT -> "silent"
                audio.getStreamVolume(AudioManager.STREAM_RING) == 0 -> "volume_zero"
                else -> "normal"
            }
        }.getOrNull()
    }

    override fun useMicrophone() {
        runCatching { context.startService(Intent(context, CallService::class.java).putExtra(CallService.EXTRA_MIC, true)) }
    }

    override fun missed(ui: CallUi) = notifications.postMissed(ui)

    override fun clearCall() {
        started = false
        context.stopService(Intent(context, CallService::class.java))
        notifications.cancelCall()
    }
}

/**
 * Decline, Assistant and hang-up buttons of the call notification. Decline and Assistant are for
 * the ring the notification was posted for ([CallKeyExtras]): pressed once a later ring shows,
 * they do nothing.
 */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = act(LinkApp.graph(context).callManager, intent)

    companion object {
        /** What the notification's [intent] asks of [calls]. */
        fun act(calls: CallManager, intent: Intent) {
            if (intent.action == ACTION_HANGUP) {
                calls.hangup()
                return
            }
            val key = CallKeyExtras.read(intent)
            if (key == null) {
                Log.w("LinkCall", "call action ${intent.action} without its ring: ignored")
                return
            }
            when (intent.action) {
                ACTION_DECLINE -> calls.decline(key)
                // The ring stops; the assistant.answered notification then offers the live view.
                ACTION_ASSISTANT -> calls.sendToAssistant(key)
            }
        }

        const val ACTION_DECLINE = "nl.digitalpals.link.DECLINE"
        const val ACTION_HANGUP = "nl.digitalpals.link.HANGUP"
        const val ACTION_ASSISTANT = "nl.digitalpals.link.SEND_TO_ASSISTANT"
    }
}
