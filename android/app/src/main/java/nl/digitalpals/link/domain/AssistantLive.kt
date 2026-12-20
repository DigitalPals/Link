package nl.digitalpals.link.domain

import nl.digitalpals.link.api.CallState
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.DeviceCallState
import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.LiveSegment
import nl.digitalpals.link.api.TranscriptSpeaker

/** Where a call the assistant answered is, as the live view shows it (contract 4.16). */
enum class LiveStage {
    /** A phone sent it the ringing call and it is connecting (state `ringing`, device `assistant`). */
    CONNECTING,

    /** The assistant talks with the caller (state `assistant`): Pick up works. */
    ASSISTANT,

    /** The assistant puts the call through: the phones ring (state `screening`). */
    SCREENING,

    /** This phone took the call (picked up, or answered the screened ring). */
    HERE,

    /** Another phone took the call. */
    ELSEWHERE,

    /** The call ended, or Link no longer knows it. */
    ENDED,
}

/**
 * The live view of a call the assistant has (contract 4.16): who calls, where the call is, what
 * is said ([segments], by index) and Pick up. In memory only while the view shows; never
 * logged ([toString] prints no name, number or text).
 */
data class LiveCallUi(
    val callId: String,
    val number: String? = null,
    val name: String? = null,
    val contactLabel: String? = null,
    val withheld: Boolean = false,
    val stage: LiveStage = LiveStage.CONNECTING,
    /** Set when [stage] is [LiveStage.ENDED] and Link said why. */
    val endReason: EndReason? = null,
    /** The assistant answered at some point: an `assistant_failed` end then means it stopped working, not that it never answered. */
    val assistantAnswered: Boolean = false,
    /** What the caller told the assistant, during the put-through. */
    val screenedName: String? = null,
    val screenedReason: String? = null,
    val segments: List<LiveSegment> = emptyList(),
    /** The live transcript was read at least once. */
    val transcriptLoaded: Boolean = false,
    /** Link answered 404 for the live transcript of a call it has: an older Link without one. */
    val noLiveTranscript: Boolean = false,
    /** Pick up sent, waiting for Link's answer. */
    val pickingUp: Boolean = false,
    /** Why the last Pick up didn't work, until the next one. */
    val notice: String? = null,
    /** The last request reached Link. */
    val reachable: Boolean = true,
    /** Link can hand the call over (contract 4.16): false for an older Link, which has no Pick up. */
    val pickUpOffered: Boolean = true,
    /** The call carries the suspected spam label (contract 4.19): shown next to the caller. */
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

    /** The number under a contact's name (“06 1234 5678 · Mobile”). */
    val numberLine: String?
        get() = if (name != null && number != null) PhoneFormat.numberLine(number, contactLabel) else null

    /** Pick up works while the assistant talks with the caller, on a Link that has it. */
    val canPickUp: Boolean get() = stage == LiveStage.ASSISTANT && !pickingUp && pickUpOffered

    /** Never prints the number, the name or what is said. */
    override fun toString(): String =
        "LiveCallUi(call=$callId, $stage, number=${Redact.number(number)}, named=${name != null}, segments=${segments.size}, pickingUp=$pickingUp, spam=$suspectedSpam)"
}

/** One line of the live transcript as the view draws it. */
data class LiveTurn(
    val index: Int,
    /** [TranscriptRules.Who.REMOTE] (the caller) or [TranscriptRules.Who.ASSISTANT]. */
    val who: TranscriptRules.Who,
    /** The caller's name or number, or “Assistant”. */
    val name: String,
    val text: String,
    /** Still being said: the view shows it as unfinished. */
    val final: Boolean,
    /** “0:05”, from when the assistant answered. */
    val time: String,
) {
    /** Never the text. */
    override fun toString(): String = "LiveTurn($index, $who, final=$final)"
}

/**
 * Pure rules of the live view and of sending a call to the assistant (contract 4.16): the stage
 * of a call view, the live transcript's upsert by index and its gaps, the turns it draws, and the
 * first name a phone may send.
 */
object AssistantLiveRules {
    /** contract.MaxAssistantFirstNameRunes. */
    const val MAX_FIRST_NAME = 40

    /** The live card's Pick up waits at most this long for the live view to learn the call. */
    const val PICK_UP_ARMED_MS = 10_000L

    /** What a Pick up from the Calls tab's live card does with what the live view knows now. */
    enum class ArmedPickUp { WAIT, PICK_UP, DROP }

    /**
     * The live card's Pick up opens the live view armed for [callId]: it picks up once the view
     * knows the assistant has the call, waits while the view doesn't know the call yet or the
     * assistant is still connecting, and is dropped otherwise (the phones ring, a phone took it,
     * it ended, a pickup is on its way, an older Link), so it never picks up later on its own.
     */
    fun armedPickUp(callId: String, live: LiveCallUi?): ArmedPickUp = when {
        live == null || live.callId != callId -> ArmedPickUp.WAIT
        live.canPickUp -> ArmedPickUp.PICK_UP
        live.stage == LiveStage.CONNECTING && live.pickUpOffered && !live.pickingUp -> ArmedPickUp.WAIT
        else -> ArmedPickUp.DROP
    }

    /** Where [v] is for this phone. */
    fun stage(v: CallView): LiveStage = when {
        v.stateValue == CallState.ENDED -> LiveStage.ENDED
        v.deviceValue == DeviceCallState.ANSWERED -> LiveStage.HERE
        v.deviceValue == DeviceCallState.ANSWERED_ELSEWHERE -> LiveStage.ELSEWHERE
        v.stateValue == CallState.ASSISTANT -> LiveStage.ASSISTANT
        v.stateValue == CallState.SCREENING -> LiveStage.SCREENING
        v.stateValue == CallState.ANSWERING || v.stateValue == CallState.CONNECTED -> LiveStage.ELSEWHERE
        else -> LiveStage.CONNECTING
    }

    /** The live view may show [v]: an inbound call the assistant has or had. */
    fun followable(v: CallView): Boolean =
        v.directionValue == nl.digitalpals.link.api.Direction.INBOUND &&
            (v.assistant != null || v.deviceValue == DeviceCallState.ASSISTANT || v.stateValue == CallState.ASSISTANT || v.stateValue == CallState.SCREENING)

    /**
     * [incoming] put in place by index over [current], in index order. A final segment never
     * changes again; a segment still being said only grows, so an older event's shorter text
     * never replaces a longer one.
     */
    fun upsert(current: List<LiveSegment>, incoming: List<LiveSegment>): List<LiveSegment> {
        if (incoming.isEmpty()) return current
        val byIndex = HashMap<Int, LiveSegment>(current.size + incoming.size)
        current.forEach { byIndex[it.index] = it }
        for (s in incoming) {
            if (s.index < 0) continue
            val old = byIndex[s.index]
            byIndex[s.index] = when {
                old == null -> s
                old.final -> old
                s.final -> s
                s.text.length >= old.text.length -> s
                else -> old
            }
        }
        return byIndex.values.sortedBy { it.index }
    }

    /** Indexes are dense from 0: anything else means an event was missed, and the whole transcript is read again. */
    fun hasGap(segments: List<LiveSegment>): Boolean = segments.withIndex().any { (i, s) -> s.index != i }

    /** The turns to draw: the caller under [callerName], the assistant as “Assistant”. */
    fun turns(segments: List<LiveSegment>, callerName: String): List<LiveTurn> = segments.map { s ->
        val assistant = s.speaker == TranscriptSpeaker.ASSISTANT
        LiveTurn(
            index = s.index,
            who = if (assistant) TranscriptRules.Who.ASSISTANT else TranscriptRules.Who.REMOTE,
            name = if (assistant) ReceptionistRules.SPEAKER_ASSISTANT else callerName,
            text = s.text,
            final = s.final,
            time = TranscriptRules.time(s.startMs),
        )
    }

    /**
     * The first name sent with a call to the assistant (contract.AssistantRequest): the contact's
     * given name, trimmed, white space between words made single spaces; 1 to 40 characters
     * without control characters (or U+FFFD). A longer one sends its first word if that fits; else none.
     */
    fun firstName(given: String?): String? {
        val name = given?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }?.joinToString(" ") ?: return null
        if (name.isEmpty()) return null
        // As contract.validText: no control characters, no U+FFFD; and no line or paragraph separators.
        if (name.any { Character.isISOControl(it) || it == '\uFFFD' || it == '\u2028' || it == '\u2029' }) return null
        if (name.codePointCount(0, name.length) <= MAX_FIRST_NAME) return name
        val first = name.substringBefore(' ')
        return first.takeIf { it.codePointCount(0, it.length) <= MAX_FIRST_NAME }
    }
}
