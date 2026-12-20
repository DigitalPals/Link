package nl.digitalpals.link.call

import android.telecom.DisconnectCause
import nl.digitalpals.link.api.AnswerResponse
import nl.digitalpals.link.api.AssistantResponse
import nl.digitalpals.link.api.CallQualityReport
import nl.digitalpals.link.api.RingReport
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.DeclineResponse
import nl.digitalpals.link.api.EventStream
import nl.digitalpals.link.api.HangupResponse
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.LinkEvent
import nl.digitalpals.link.api.LiveTranscript
import nl.digitalpals.link.api.PlaceCallResponse
import nl.digitalpals.link.api.TranscribeResponse
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.Posture
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.sip.SipConfig
import okhttp3.OkHttpClient

/** The call-service calls [CallManager] makes; [ApiCallBackend] in the app, a fake in tests. */
interface CallBackend {
    val deviceId: String
    val sip: SipConfig
    suspend fun call(callId: String): CallView
    /** [ring]: the ring the person answered (contract 4.2, Rings); null when Link gave the call none. */
    suspend fun answer(callId: String, ring: Int?): AnswerResponse

    /** [ring]: the ring the person declined (contract 4.2, Rings); null when Link gave the call none. */
    suspend fun decline(callId: String, ring: Int?): DeclineResponse
    suspend fun hangup(callId: String): HangupResponse
    suspend fun place(to: String, idempotencyKey: String): PlaceCallResponse

    /** Sends this phone's first ring ([ring], 4.2) to the assistant (contract 4.16); [firstName] only for its greeting. */
    suspend fun sendToAssistant(callId: String, firstName: String?, ring: Int?): AssistantResponse

    /** Takes a call over from the assistant (contract 4.16): join as after answer. */
    suspend fun pickup(callId: String): AnswerResponse

    /** What is said while the assistant has the call (contract 4.16). */
    suspend fun liveTranscript(callId: String): LiveTranscript

    /** Records this call for a transcript, or not (contract 4.14). */
    suspend fun setTranscribe(callId: String, enabled: Boolean): TranscribeResponse

    suspend fun reportRing(callId: String, report: RingReport)

    /** A connected leg's audio at its end ([CallQualityReport]); `204`, never retried. */
    suspend fun reportQuality(callId: String, report: CallQualityReport)

    /** Runs the event stream until it closes or fails (always by throwing). */
    suspend fun events(onConnected: () -> Unit, onEvent: suspend (LinkEvent) -> Unit)
}

class ApiCallBackend(
    private val api: LinkApi,
    private val streamClient: OkHttpClient,
    override val deviceId: String,
    override val sip: SipConfig,
) : CallBackend {
    override suspend fun call(callId: String) = api.call(callId)
    override suspend fun answer(callId: String, ring: Int?) = api.answer(callId, ring)
    override suspend fun decline(callId: String, ring: Int?) = api.decline(callId, ring)
    override suspend fun hangup(callId: String) = api.hangup(callId)
    override suspend fun place(to: String, idempotencyKey: String) = api.placeCall(to, idempotencyKey)
    override suspend fun sendToAssistant(callId: String, firstName: String?, ring: Int?) = api.sendToAssistant(callId, firstName, ring)
    override suspend fun pickup(callId: String) = api.pickup(callId)
    override suspend fun liveTranscript(callId: String) = api.liveTranscript(callId)
    override suspend fun setTranscribe(callId: String, enabled: Boolean) = api.setTranscribe(callId, enabled)
    override suspend fun reportRing(callId: String, report: RingReport) = api.reportRing(callId, report)
    override suspend fun reportQuality(callId: String, report: CallQualityReport) = api.reportQuality(callId, report)
    override suspend fun events(onConnected: () -> Unit, onEvent: suspend (LinkEvent) -> Unit) =
        EventStream(api, streamClient).run(onConnected, onEvent)
}

/**
 * Who the system call UI shows: [displayName] (the contact's name or the
 * formatted number) and, when known, the number for a `tel:` address, so the
 * system and Do Not Disturb can match it with a contact. Never logged.
 */
data class TelecomCaller(val displayName: String, val number: String?) {
    override fun toString(): String = "TelecomCaller(number=${number != null})"
}

/** System side of a call: Core-Telecom. */
interface TelecomPort {
    interface Callbacks {
        fun onAdded(accepted: Boolean) {}
        suspend fun onAnswer()
        suspend fun onDisconnect()
        fun onMuteChanged(muted: Boolean)
        suspend fun onSetActive() {}
        suspend fun onSetInactive() {}

        /**
         * Telecom moved the call's audio by itself (a headset plugged in or taken out,
         * the system's own output picker); [name] is the device's name. Not called for
         * the endpoint Telecom starts the call on.
         */
        fun onEndpointChanged(type: RouteType, name: String) {}
    }

    fun addIncoming(callId: String, caller: TelecomCaller, callbacks: Callbacks)
    fun addOutgoing(callId: String, caller: TelecomCaller, callbacks: Callbacks)
    fun answered(callId: String)
    fun active(callId: String)

    /** [cause] is an [android.telecom.DisconnectCause] code. */
    fun disconnect(callId: String, cause: Int)

    /**
     * Closes the Telecom call that was added with [callbacks], if Telecom still has it, and never
     * another: a later ring of the same call has its own Telecom call. For what Telecom asks of
     * a ring that no longer shows (a late Answer or Reject from a headset or watch).
     */
    fun close(callbacks: Callbacks, cause: Int)

    /**
     * Asks Telecom to move the call's audio to [type] (for Bluetooth, preferably the
     * device called [name]): the call system's own route, kept in step with Linphone's.
     * Does nothing for a call Telecom doesn't know; the outcome is only logged.
     */
    fun requestRoute(callId: String, type: RouteType, name: String?) {}

    companion object {
        const val LOCAL = DisconnectCause.LOCAL
        const val REMOTE = DisconnectCause.REMOTE
        const val REJECTED = DisconnectCause.REJECTED
        const val MISSED = DisconnectCause.MISSED
        const val ANSWERED_ELSEWHERE = DisconnectCause.ANSWERED_ELSEWHERE
        const val ERROR = DisconnectCause.ERROR
        const val BUSY = DisconnectCause.BUSY
    }
}

/**
 * Folded or unfolded, for “Speaker when unfolded”: [watch] reports changes while a
 * call runs (also when the call screen isn't in front) and returns the state now.
 * It can't tell half-open from flat: a call screen's [PostureReports] can.
 */
interface FoldPort {
    fun watch(onChange: (unfolded: Boolean) -> Unit): Boolean

    fun stop()

    companion object {
        /** Never unfolded (tests, and phones that don't fold). */
        val NONE = object : FoldPort {
            override fun watch(onChange: (unfolded: Boolean) -> Unit) = false
            override fun stop() = Unit
        }
    }
}

/**
 * Where the call screens report the Fold's posture they see (androidx.window's folding feature,
 * which only a visible activity gets): [screen] names the reporter, a null [posture] means it sees
 * none any more (stopped, or no fold in its window). While no screen reports one, the display's
 * size decides ([FoldPort]).
 */
fun interface PostureReports {
    fun reportPosture(screen: String, posture: Posture?)
}

/** Notifications and the foreground service a call needs. */
interface CallHost {
    /** Starts (or updates) the phone-call foreground service with the call notification. */
    fun showCall(ui: CallUi): Boolean

    /** Coarse settings at notification time. Cannot tell whether sound actually played. */
    suspend fun ringSoundState(): String?

    /** The call has the microphone now: adds the microphone service type. */
    fun useMicrophone()

    fun missed(ui: CallUi)

    /** Stops the service and removes the call notification. */
    fun clearCall()
}
