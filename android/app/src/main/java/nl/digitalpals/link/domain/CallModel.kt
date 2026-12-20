package nl.digitalpals.link.domain

import java.util.Locale
import nl.digitalpals.link.api.CallState
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.DeviceCallState
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.EndReason

enum class CallPhase { RINGING, ANSWERING, CALLING, CONNECTED, ENDED }

/** Maximum extra playback gain requested for this call. Loud peaks can reduce it. */
enum class VoiceBoost(val db: Int) { OFF(0), LOW(3), HIGH(6) }

enum class RouteType { EARPIECE, SPEAKER, BLUETOOTH, WIRED }

data class AudioRoute(val id: String, val type: RouteType, val name: String)

/** How a call ended, as the call screens and notifications say it. */
data class CallEnd(val title: String, val detail: String? = null, val missed: Boolean = false)

/** Everything the incoming and in-call screens draw (boards 4 and 5). */
data class CallUi(
    val callId: String,
    val direction: Direction,
    val phase: CallPhase,
    /** E.164 number (or `1233`, voicemail) once known; null while loading or when withheld. */
    val number: String? = null,
    /** The contact's name for [number] from this phone's address book, if any. */
    val name: String? = null,
    /** The number's label in that contact (“Mobile”, “Work”). */
    val contactLabel: String? = null,
    val withheld: Boolean = false,
    val numberLoaded: Boolean = false,
    val connectedAtMs: Long? = null,
    val muted: Boolean = false,
    /** Receive gain for this call only. */
    val boost: VoiceBoost = VoiceBoost.OFF,
    val route: AudioRoute? = null,
    val routes: List<AudioRoute> = emptyList(),
    val codec: String? = null,
    val dtmf: String = "",
    val serverReachable: Boolean = true,
    val ringing: Boolean = false,
    val end: CallEnd? = null,
    /**
     * The ring of a call the assistant put through (contract 4.16): the incoming screen says
     * “Screened by the assistant”. [screenedName] and [screenedReason] are what the caller told
     * the assistant, from the call view only (never from the push); null until it arrives.
     */
    val screened: Boolean = false,
    val screenedName: String? = null,
    val screenedReason: String? = null,
    /**
     * The first ring may go to the assistant (contract 4.16): Link has one
     * (`receptionist.available`), and this isn't the screened ring. The incoming screen shows
     * its button, the ringing notification its action.
     */
    val assistantOffered: Boolean = false,
    /** Sent to the assistant, waiting for Link's answer: Answer, Decline and Assistant are off. */
    val sendingToAssistant: Boolean = false,
    /**
     * Whether Link records this call for a transcript (contract 4.14, `CallView.transcribe`);
     * null hides the per-call switch (an older Link, or one without transcripts).
     */
    val transcribe: Boolean? = null,
    /** The call is connected and recorded: the switch shows on and can't be turned off. */
    val transcribeLocked: Boolean = false,
    /**
     * Link didn't take the switch's last change (refused, or out of reach): the switch shows what
     * Link has ([transcribe]) and says it couldn't be changed.
     */
    val transcribeFailed: Boolean = false,
    /**
     * The speaker is on because of how the phone is held (Speaker when unfolded or half-folded),
     * not by the person's choice; the half-folded call screen says so while [route] is the speaker.
     */
    val speakerByFold: Boolean = false,
    /**
     * Google Phone on the Pixel labelled the call as suspected spam (contract 4.19), from the
     * call view only. The screens and the ringing notification say so next to the caller; once
     * set it stays set for the call.
     */
    val suspectedSpam: Boolean = false,
    /**
     * Which ring of the call this is (contract 4.2, Rings), from the push or the view it started
     * with; it never takes a newer ring's number. Answer, Decline and Assistant send it. Null for
     * a call placed here and from a server before rings: those requests then send none.
     */
    val ring: Int? = null,
    /**
     * The turn CallManager gave this ring or call: each ring (the put-through too), call placed
     * and pickup has its own. With [callId] and [ring] it makes [key].
     */
    val turn: Long = 0L,
    /**
     * Link still waits for the Pixel's audio (`CallView.audio_pending`): the call screens and the
     * call notification keep saying connecting until a view without it, also once the SIP leg is
     * connected ([shownPhase]). Nothing else waits for it: Telecom, the controls and the end don't.
     */
    val audioPending: Boolean = false,
) {
    val isIncoming: Boolean get() = direction == Direction.INBOUND

    /** Connected, and Link still waits for the Pixel's audio. */
    val awaitingAudio: Boolean get() = phase == CallPhase.CONNECTED && audioPending

    /**
     * The phase the call screens and the notification say: while [awaitingAudio], the one before
     * the leg connected (answering, or calling), so “Connecting…” or “Calling…” stays.
     */
    val shownPhase: CallPhase
        get() = when {
            !awaitingAudio -> phase
            isIncoming -> CallPhase.ANSWERING
            else -> CallPhase.CALLING
        }

    /** Which ring or call this is: what an action raised for it carries ([CallKey]). */
    val key: CallKey get() = CallKey(callId, ring, turn)

    /** The Assistant button and action show: the first ring, while Link has an assistant. */
    val canSendToAssistant: Boolean
        get() = assistantOffered && !screened && phase == CallPhase.RINGING && serverReachable && !sendingToAssistant

    /** Never prints the number, the name or what the caller told the assistant. */
    override fun toString(): String =
        "CallUi(call=$callId, ${direction.name}, ${phase.name}, number=${Redact.number(number)}, named=${name != null}, screened=$screened, ring=$ring, spam=$suspectedSpam)"
}

/**
 * Which ring an action is for (contract 4.2, Rings): the call, the ring's number (null from a
 * server before rings, or not known yet) and the turn CallManager gave that ring. The call
 * screen's buttons, the ringing notification's actions, the microphone question and each
 * Core-Telecom call carry the key of the ring they were raised for. An action for a ring that no
 * longer shows (the put-through rings by then, or another call) does nothing.
 */
data class CallKey(val callId: String, val ring: Int?, val turn: Long)

/**
 * A call the assistant has (contract 4.16, state `assistant` or `screening`), shown where calls
 * are shown: “The assistant is answering · Anna de Vries”. This phone isn't on it and can't
 * take it over; it learns of it from the event stream.
 */
data class AssistantCallUi(
    val callId: String,
    val number: String? = null,
    val name: String? = null,
    val withheld: Boolean = false,
    /** The call carries the suspected spam label (contract 4.19): the live card says so. */
    val suspectedSpam: Boolean = false,
) {
    /** “Anna de Vries”, “06 1234 5678”, “Withheld number”. */
    val who: String
        get() = when {
            name != null && number != null -> name
            number != null -> PhoneFormat.display(number)
            withheld -> "Withheld number"
            else -> "Unknown number"
        }

    /** The bar's text; a suspected spam call says so after the caller, never in place of them. */
    val text: String
        get() = listOfNotNull(ReceptionistRules.ANSWERING, who, ReceptionistRules.SUSPECTED_SPAM.takeIf { suspectedSpam }).joinToString(" · ")

    /** Never prints the number or the name. */
    override fun toString(): String = "AssistantCallUi(call=$callId, number=${Redact.number(number)}, named=${name != null}, spam=$suspectedSpam)"
}

/** How screens, notifications and the system call UI name the other side of a call. */
object CallerText {
    /** The contact's name, the number (“Voicemail” for 1233), or the withheld/unknown wording; “Link” until known (README 2.1). */
    fun title(ui: CallUi): String = when {
        ui.name != null && ui.number != null -> ui.name
        ui.number != null -> PhoneFormat.display(ui.number)
        ui.withheld -> "Withheld number"
        ui.numberLoaded -> "Unknown number"
        else -> "Link"
    }

    /** The number under a contact's name (“06 1234 5678 · Mobile”); null when the title already is the number. */
    fun numberLine(ui: CallUi): String? =
        if (ui.name != null && ui.number != null) PhoneFormat.numberLine(ui.number, ui.contactLabel) else null
}

/**
 * Pure rules for following a call through server views, pushes and local
 * timers. Server views only move forward: the highest `version` wins, so
 * repeats from the push, the event stream and polling are harmless
 * (contract section 4.1).
 */
object CallRules {
    fun newer(current: CallView?, incoming: CallView): Boolean =
        current == null || incoming.version > current.version

    /** For a call this phone is ringing for: has the server told it to stop? */
    fun stopsRinging(view: CallView): Boolean =
        view.deviceValue != DeviceCallState.RINGING || view.stateValue == CallState.ENDED

    fun phaseOf(view: CallView): CallPhase = when {
        view.stateValue == CallState.ENDED -> CallPhase.ENDED
        view.directionValue == Direction.INBOUND -> when (view.deviceValue) {
            DeviceCallState.RINGING -> CallPhase.RINGING
            DeviceCallState.ANSWERED -> if (view.stateValue == CallState.CONNECTED) CallPhase.CONNECTED else CallPhase.ANSWERING
            else -> CallPhase.ENDED
        }
        else -> if (view.stateValue == CallState.CONNECTED) CallPhase.CONNECTED else CallPhase.CALLING
    }

    /** The end summary for a view that stopped this phone ringing or ended its call. */
    fun endOf(view: CallView): CallEnd = when (view.deviceValue) {
        DeviceCallState.ANSWERED_ELSEWHERE -> ANSWERED_ELSEWHERE
        DeviceCallState.ASSISTANT -> ASSISTANT_ANSWERED
        DeviceCallState.DECLINED -> CallEnd("Declined")
        DeviceCallState.CLEARED -> missed(view.endReasonValue)
        else -> endedCall(view.directionValue, view.endReasonValue)
    }

    /** call.ended push reasons (contract section 5). */
    fun endOfPush(reason: EndReason?): CallEnd = when (reason) {
        EndReason.ANSWERED_ELSEWHERE -> ANSWERED_ELSEWHERE
        EndReason.ASSISTANT -> ASSISTANT_ANSWERED
        EndReason.DECLINED -> CallEnd("Declined")
        else -> missed(reason)
    }

    /** The ring deadline from the push passed without an answer. */
    val RING_TIMEOUT = CallEnd("Missed call", "Nobody answered", missed = true)

    /** Another phone won; the contract never says which one (design README section 2.1). */
    val ANSWERED_ELSEWHERE = CallEnd("Answered on another phone")

    /**
     * The assistant answered (contract 4.16): the ringing ends quietly, not as a missed call;
     * the call shows in Recents with what came of it.
     */
    val ASSISTANT_ANSWERED = CallEnd(ReceptionistRules.ANSWERED, "It takes a message or puts the caller through")

    /** A screened ring nobody took: the call went back to the assistant, quietly. */
    val ASSISTANT_BACK = CallEnd(ReceptionistRules.BACK, "It takes a message")

    /** This phone sent its ring to the assistant (contract 4.16): it stops ringing and offers the live view. */
    val SENT_TO_ASSISTANT = CallEnd(ReceptionistRules.SENT, ReceptionistRules.SENT_LINE)

    /** The assistant couldn't take the ring this phone sent it (no assistant, Link out of reach): declined instead. */
    val ASSISTANT_DECLINED = CallEnd("Declined", "The assistant couldn't take the call")

    /** Answering or picking up didn't connect, and the assistant has the call again (contract 4.16). */
    val BACK_TO_ASSISTANT = CallEnd("Couldn't connect the call", "The assistant has the call again")

    /** Ended quietly for the assistant: no missed-call notice beyond Recents. */
    fun forAssistant(end: CallEnd): Boolean =
        end == ASSISTANT_ANSWERED || end == ASSISTANT_BACK || end == SENT_TO_ASSISTANT || end == BACK_TO_ASSISTANT

    fun missed(reason: EndReason?): CallEnd = CallEnd("Missed call", reasonText(reason), missed = true)

    fun endedCall(direction: Direction, reason: EndReason?): CallEnd = when (reason) {
        EndReason.REMOTE_BUSY -> CallEnd("Busy")
        EndReason.REMOTE_UNAVAILABLE -> CallEnd("Couldn't reach the number")
        EndReason.TIMEOUT -> if (direction == Direction.OUTBOUND) CallEnd("No answer") else missed(reason)
        EndReason.SETUP_FAILED, EndReason.ANSWER_FAILED -> CallEnd("Couldn't connect the call")
        EndReason.SERVICE_RESTART -> CallEnd("Call ended", "The Link server restarted")
        EndReason.LINE_BUSY -> CallEnd("Another call is using the line")
        else -> CallEnd("Call ended")
    }

    /** Lower-case reason, as used after "Missed call" and in recents details. */
    fun reasonText(reason: EndReason?): String? = when (reason) {
        EndReason.CALLER_CANCELLED -> "the caller hung up"
        EndReason.TIMEOUT -> "nobody answered"
        EndReason.NO_DEVICES -> "no phone reachable"
        EndReason.LINE_BUSY -> "line busy"
        EndReason.ANSWER_FAILED, EndReason.CANCELLED -> "answering didn't connect"
        EndReason.SERVICE_RESTART -> "the Link server restarted"
        EndReason.DECLINED -> "declined"
        EndReason.QUIET_HOURS -> "quiet hours"
        EndReason.ASSISTANT -> "the assistant answered"
        // Only a call the assistant never answered ends assistant_failed without its part (a
        // missed call: Link gave the caller busy). After it answered, the outcome says so instead.
        EndReason.ASSISTANT_FAILED -> "the assistant couldn't answer"
        else -> null
    }

    /** "HD voice · G.722" for wideband codecs, the plain name otherwise (board 5). */
    fun codecLabel(mime: String?): String? {
        val m = mime?.lowercase() ?: return null
        return when {
            m == "g722" -> "HD voice · G.722"
            m == "opus" -> "HD voice · Opus"
            m == "pcma" -> "G.711"
            m == "pcmu" -> "G.711 µ-law"
            else -> mime
        }
    }

    fun isHd(mime: String?): Boolean = mime?.lowercase() in setOf("g722", "opus")

    /** "03:12" or "1:02:03". */
    fun timer(elapsedMs: Long): String {
        val s = (elapsedMs / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(Locale.ENGLISH, h, m, sec) else "%02d:%02d".format(Locale.ENGLISH, m, sec)
    }
}
