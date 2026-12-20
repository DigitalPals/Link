package nl.digitalpals.link.telecom

import android.content.Context
import android.net.Uri
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.digitalpals.link.call.TelecomCaller
import nl.digitalpals.link.call.TelecomPort
import nl.digitalpals.link.domain.RouteType

/**
 * AndroidX Core-Telecom for Link's calls (design README section 4.3).
 * Telecom drives answer and disconnect from headsets, watches and the system
 * UI. The system's mute is mirrored into the app. Audio routes go both ways:
 * the app's choices (the Speaker button, the output picker, Speaker when
 * unfolded) are requested from Telecom as a [CallEndpointCompat] while Linphone
 * switches its own output, and endpoint changes Telecom makes itself (a headset
 * plugged in) are passed to the call manager, which moves Linphone along.
 */
class TelecomBridge internal constructor(
    private val scope: CoroutineScope,
    /** Core-Telecom's `addCall`; tests stand in for the call system here. */
    private val calls: CallAdder,
) : TelecomPort {
    constructor(context: Context, scope: CoroutineScope) : this(scope, coreTelecom(context))

    /** Core-Telecom's [CallsManager.addCall]: suspends while the call lasts. */
    fun interface CallAdder {
        suspend fun addCall(
            attributes: CallAttributesCompat,
            onAnswer: suspend (Int) -> Unit,
            onDisconnect: suspend (DisconnectCause) -> Unit,
            onSetActive: suspend () -> Unit,
            onSetInactive: suspend () -> Unit,
            block: CallControlScope.() -> Unit,
        )
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    /**
     * Telecom calls being closed. Android rings one self-managed call at a time, so a new call
     * (the put-through, right after its first ring's call is closed) is added once they are gone,
     * waiting at most [END_WAIT_MS].
     */
    private val closing = ConcurrentHashMap.newKeySet<Job>()

    private class Session(val job: Job, val callbacks: TelecomPort.Callbacks) {
        @Volatile var control: CallControlScope? = null
        @Volatile var endpoints: List<CallEndpointCompat> = emptyList()
        val pending = mutableListOf<suspend CallControlScope.() -> Unit>()
    }

    /**
     * With the number from the push (contract 5.1) the call carries a `tel:`
     * address and the contact's name from the start; without it, “Link” and a
     * placeholder address, as before.
     */
    override fun addIncoming(callId: String, caller: TelecomCaller, callbacks: TelecomPort.Callbacks) =
        add(callId, CallAttributesCompat(caller.displayName, address(caller), CallAttributesCompat.DIRECTION_INCOMING), callbacks)

    override fun addOutgoing(callId: String, caller: TelecomCaller, callbacks: TelecomPort.Callbacks) =
        add(callId, CallAttributesCompat(caller.displayName, address(caller), CallAttributesCompat.DIRECTION_OUTGOING), callbacks)

    private fun address(caller: TelecomCaller): Uri =
        caller.number?.let { Uri.fromParts("tel", it, null) } ?: Uri.fromParts("sip", "link", null)

    private fun add(callId: String, attributes: CallAttributesCompat, callbacks: TelecomPort.Callbacks) {
        // A call for the same id still here is over: the new one replaces it.
        sessions.remove(callId)?.let { end(it, TelecomPort.REMOTE) }
        val before = closing.toList()
        lateinit var session: Session
        val job = scope.launch(start = CoroutineStart.LAZY) {
            awaitClosed(before)
            try {
                calls.addCall(
                    attributes,
                    onAnswer = { _ -> callbacks.onAnswer() },
                    onDisconnect = { _ -> callbacks.onDisconnect() },
                    onSetActive = { callbacks.onSetActive() },
                    onSetInactive = { callbacks.onSetInactive() },
                ) {
                    callbacks.onAdded(true)
                    val queued = synchronized(session.pending) {
                        session.control = this
                        session.pending.toList().also { session.pending.clear() }
                    }
                    launch { queued.forEach { p -> runCatching { p() } } }
                    launch { isMuted.collect { callbacks.onMuteChanged(it) } }
                    launch {
                        availableEndpoints.collect { list ->
                            session.endpoints = list
                            Log.i(TAG, "telecom endpoints available=${list.map { typeName(it.type) }}")
                        }
                    }
                    launch {
                        // The first value is where Telecom starts the call; only later changes are news.
                        var first = true
                        currentCallEndpoint.collect { ep ->
                            Log.i(TAG, "telecom endpoint now=${typeName(ep.type)}${if (first) " (start)" else ""}")
                            val type = routeType(ep.type)
                            if (!first && type != null) callbacks.onEndpointChanged(type, ep.name.toString())
                            first = false
                        }
                    }
                    launch { awaitCancellation() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session.control == null) callbacks.onAdded(false)
                // The call still works without Telecom; only system integration is lost.
                Log.w(TAG, "addCall failed: ${e.javaClass.simpleName}")
            }
        }
        session = Session(job, callbacks)
        sessions[callId] = session
        job.start()
    }

    private suspend fun awaitClosed(before: List<Job>) {
        if (before.isEmpty()) return
        if (withTimeoutOrNull(END_WAIT_MS) { before.joinAll() } == null) {
            Log.w(TAG, "telecom: an earlier call is still closing after ${END_WAIT_MS}ms; adding the new one anyway")
        }
    }

    override fun answered(callId: String) = whenReady(callId) { answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }

    override fun active(callId: String) = whenReady(callId) { setActive() }

    override fun disconnect(callId: String, cause: Int) {
        end(sessions.remove(callId) ?: return, cause)
    }

    override fun close(callbacks: TelecomPort.Callbacks, cause: Int) {
        val (callId, session) = sessions.entries.firstOrNull { it.value.callbacks === callbacks }?.toPair() ?: return
        if (sessions.remove(callId, session)) end(session, cause)
    }

    /**
     * Disconnects [session]'s Telecom call with [cause] as Telecom takes it ([allowedCause]), then
     * ends its session. A refused or failed disconnect is logged; the session ends either way.
     */
    private fun end(session: Session, cause: Int) {
        val sent = allowedCause(cause)
        val ending = scope.launch {
            session.control?.let { control ->
                try {
                    val result = control.disconnect(DisconnectCause(sent))
                    if (result is CallControlResult.Error) Log.w(TAG, "telecom disconnect cause=$sent refused: code=${result.errorCode}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "telecom disconnect cause=$sent failed: ${e.javaClass.simpleName}")
                }
            }
            session.job.cancelAndJoin()
        }
        closing += ending
        ending.invokeOnCompletion { closing -= ending }
    }

    override fun requestRoute(callId: String, type: RouteType, name: String?) {
        val session = sessions[callId] ?: return
        whenReady(callId) {
            val list = session.endpoints.ifEmpty { availableEndpoints.first() }
            val ofType = list.filter { routeType(it.type) == type }
            val target = ofType.firstOrNull { name != null && it.name.toString().equals(name, ignoreCase = true) } ?: ofType.firstOrNull()
            if (target == null) {
                Log.w(TAG, "telecom endpoint request ${typeName(type)}: none available (have ${list.map { typeName(it.type) }})")
                return@whenReady
            }
            when (val result = requestEndpointChange(target)) {
                is CallControlResult.Success -> Log.i(TAG, "telecom endpoint request ${typeName(type)}: ok")
                is CallControlResult.Error -> Log.w(TAG, "telecom endpoint request ${typeName(type)}: refused, code=${result.errorCode}")
            }
        }
    }

    /** Runs [block] on the call's control scope, or once Telecom has added the call. */
    private fun whenReady(callId: String, block: suspend CallControlScope.() -> Unit) {
        val session = sessions[callId] ?: return
        val control = synchronized(session.pending) {
            session.control ?: run { session.pending.add(block); null }
        } ?: return
        scope.launch {
            runCatching { control.block() }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "telecom request failed: ${it.javaClass.simpleName}")
            }
        }
    }

    internal companion object {
        const val TAG = "LinkTelecom"

        /** How long a new Telecom call waits for one still closing: Android rings one self-managed call at a time. */
        const val END_WAIT_MS = 2_000L

        /**
         * [cause] as Telecom takes it for a self-managed call: `CallControl.disconnect` accepts only
         * LOCAL, REMOTE, MISSED and REJECTED and throws for any other. Another phone or the
         * assistant answering (and a busy line) is REMOTE, never MISSED: it isn't a missed call. An
         * error is LOCAL: this app ended the call. (Core-Telecom 1.1 doesn't ask Telecom to log these
         * calls in the system call log, so none of them shows there.)
         */
        fun allowedCause(cause: Int): Int = when (cause) {
            DisconnectCause.LOCAL, DisconnectCause.REMOTE, DisconnectCause.MISSED, DisconnectCause.REJECTED -> cause
            DisconnectCause.ANSWERED_ELSEWHERE, DisconnectCause.BUSY -> DisconnectCause.REMOTE
            else -> DisconnectCause.LOCAL
        }

        /** This app's calls in Core-Telecom, registered once. */
        fun coreTelecom(context: Context): CallAdder {
            val manager = CallsManager(context.applicationContext)
            runCatching { manager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
                .onFailure { Log.w(TAG, "registerAppWithTelecom failed: ${it.javaClass.simpleName}") }
            return CallAdder { attributes, onAnswer, onDisconnect, onSetActive, onSetInactive, block ->
                manager.addCall(attributes, onAnswer, onDisconnect, onSetActive, onSetInactive, block)
            }
        }

        fun routeType(type: Int): RouteType? = when (type) {
            CallEndpointCompat.TYPE_EARPIECE -> RouteType.EARPIECE
            CallEndpointCompat.TYPE_SPEAKER -> RouteType.SPEAKER
            CallEndpointCompat.TYPE_BLUETOOTH -> RouteType.BLUETOOTH
            CallEndpointCompat.TYPE_WIRED_HEADSET -> RouteType.WIRED
            else -> null
        }

        fun typeName(type: Int): String = routeType(type)?.name ?: if (type == CallEndpointCompat.TYPE_STREAMING) "STREAMING" else "UNKNOWN"

        fun typeName(type: RouteType): String = type.name
    }
}
