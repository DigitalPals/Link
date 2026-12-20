package nl.digitalpals.link.push

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import nl.digitalpals.link.BuildConfig
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.WhatsAppPush
import nl.digitalpals.link.store.PushTokens

/**
 * Data-only, high-priority FCM (contract section 5). Nothing in the push is
 * logged but its kind, its call or message id, the line issue, the Gateway
 * change or the settings change. The only number a push carries is the encrypted `caller` of
 * call.incoming (5.1): it is decrypted here, with no network, and never logged.
 */
class LinkMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val receivedNs = System.nanoTime()
        val receivedAtMs = System.currentTimeMillis()
        // Apart from the call and SMS kinds, so it can never ring: only an opaque chat id.
        WhatsAppPush.parse(message.data)?.let { wa ->
            Log.i(TAG, "push ${WhatsAppPush.KIND}")
            LinkApp.graph(this).onWhatsAppPush(wa)
            return
        }
        val msg = PushMessage.parse(message.data)
        if (msg == null) {
            Log.w(TAG, "ignored push (unknown version or kind)")
            return
        }
        val graph = LinkApp.graph(this)
        when (msg.kind) {
            PushMessage.Kind.SMS_RECEIVED -> {
                // The push carries the message id plus envelope fields; the text is fetched over pinned HTTPS.
                Log.i(TAG, "push ${msg.kind.wire} priority=${message.priority}/${message.originalPriority}")
                graph.onSmsPush(msg)
            }
            PushMessage.Kind.LINE_STATUS -> {
                Log.i(TAG, "push ${msg.kind.wire} issue=${msg.issue} status=${msg.status}")
                graph.lineAlerts.onPush(msg)
            }
            PushMessage.Kind.GATEWAY_CHANGED -> {
                Log.i(TAG, "push ${msg.kind.wire} change=${msg.change}")
                graph.gatewayAlerts.onPush(msg)
            }
            PushMessage.Kind.SERVER_CHANGED -> {
                Log.i(TAG, "push ${msg.kind.wire} server_change=${msg.serverChange}")
                graph.onServerChangedPush(msg)
            }
            PushMessage.Kind.ASSISTANT_MESSAGE -> {
                // Only the call id: the message is read in the history, never from the push.
                Log.i(TAG, "push ${msg.kind.wire}")
                graph.onAssistantMessagePush(msg)
            }
            PushMessage.Kind.ASSISTANT_ANSWERED -> {
                // Only the call id, and never a ring: the notification names the caller from the API.
                Log.i(TAG, "push ${msg.kind.wire}")
                graph.onAssistantAnsweredPush(msg)
            }
            else -> {
                Log.i(TAG, "push ${msg.kind.wire} caller=${msg.caller != null} screened=${msg.screened} priority=${message.priority}/${message.originalPriority}")
                val caller = if (msg.kind == PushMessage.Kind.INCOMING) graph.pushCaller(msg) else null
                graph.callManager.onPush(msg, caller, receivedNs, message.priority, message.originalPriority, receivedAtMs)
            }
        }
    }

    override fun onNewToken(token: String) {
        LinkApp.graph(this).account.onNewPushToken(token)
    }

    private companion object {
        const val TAG = "LinkPush"
    }
}

/**
 * Firebase, initialised in code from the values Gradle read from
 * the file selected by LINK_ANDROID_FIREBASE_FILE.
 * Without them (CI, a fresh checkout) push is simply off.
 */
class FirebasePush(private val context: Context) : PushTokens {
    override val available: Boolean = BuildConfig.FIREBASE_APP_ID.isNotBlank() &&
        BuildConfig.FIREBASE_API_KEY.isNotBlank() &&
        BuildConfig.FIREBASE_PROJECT_ID.isNotBlank() &&
        BuildConfig.FIREBASE_SENDER_ID.isNotBlank()

    fun init() {
        if (!available || FirebaseApp.getApps(context).isNotEmpty()) return
        val options = FirebaseOptions.Builder()
            .setApplicationId(BuildConfig.FIREBASE_APP_ID)
            .setApiKey(BuildConfig.FIREBASE_API_KEY)
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
            .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
            .build()
        FirebaseApp.initializeApp(context, options)
        FirebaseMessaging.getInstance().isAutoInitEnabled = true
    }

    override suspend fun token(): String? = if (!available) null else FirebaseMessaging.getInstance().token.await()

    override suspend fun delete() {
        if (available) FirebaseMessaging.getInstance().deleteToken().await()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { t ->
        val e = t.exception
        if (e != null) cont.resumeWithException(e) else if (t.isCanceled) cont.cancel() else cont.resume(t.result)
    }
}
