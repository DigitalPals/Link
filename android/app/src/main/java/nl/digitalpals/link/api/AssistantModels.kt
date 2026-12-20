package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * The receptionist (contract 4.12 and 4.16, docs/receptionist.md): an AI assistant that answers
 * the calls the owner doesn't pick up, takes a message or puts the caller through. What it learned
 * (the caller's name, the reason, the call-back number) reaches the app only through the API,
 * never through a push; it is never logged, so no type here prints it.
 */

/** What came of a call the assistant answered: [HistoryAssistant.outcome]. */
object AssistantOutcome {
    /** It took a message (even if it stopped working afterwards). */
    const val MESSAGE = "message"

    /** A phone took the call it put through. */
    const val PUT_THROUGH = "put_through"

    /** The call ended without a message. */
    const val NO_MESSAGE = "no_message"

    /** The assistant stopped working before it took one. */
    const val FAILED = "failed"
}

/**
 * A call the assistant put through (state `screening`): what the caller told it, each absent
 * when it didn't learn it.
 */
@Serializable
data class AssistantScreening(
    val callerName: String? = null,
    val reason: String? = null,
) {
    /** Never the name or the reason. */
    override fun toString(): String = "AssistantScreening(name=${callerName != null}, reason=${reason != null})"
}

/** A live call's part of the assistant: when it answered and, while it puts the call through, the screening. */
@Serializable
data class CallAssistant(
    val answeredAt: String,
    val screening: AssistantScreening? = null,
)

/** The message the assistant took: at least one text field; [urgent] always sent. */
@Serializable
data class AssistantMessage(
    val callerName: String? = null,
    val reason: String? = null,
    /** Digits with a leading `+` when the caller gave one; dialled like a typed number. */
    val callbackNumber: String? = null,
    val urgent: Boolean = false,
) {
    /** Never the name, the reason or the number. */
    override fun toString(): String =
        "AssistantMessage(name=${callerName != null}, reason=${reason != null}, number=${callbackNumber != null}, urgent=$urgent)"
}

/** A history entry's part of the assistant (contract 4.16). */
@Serializable
data class HistoryAssistant(
    val answeredAt: String,
    /** One of [AssistantOutcome], as sent. */
    val outcome: String,
    /** Exactly for [AssistantOutcome.MESSAGE]. */
    val message: AssistantMessage? = null,
)

/**
 * The `receptionist` settings group (contract 4.12): while [enabled], the assistant answers the
 * calls no phone picked up within [answerAfterS] seconds (10 to 20) and, while
 * [duringQuietHours], the calls during quiet hours at once, speaking with [voice] (one of
 * GET /v1/assistant/voices). The delay, the quiet-hours choice and the voice are kept while it is
 * off. [available] is read-only: whether Link can run the assistant (it has an OpenAI key), so a
 * ringing call can be sent to it; false from a server older than that. A server older than the
 * voice sends none: the default voice, the only one it speaks with.
 * [spamToAssistant] (contract 4.19): a ringing call the Pixel labels as suspected spam goes to the
 * assistant; null from a server older than that, which must never be sent the field.
 */
@Serializable
data class Receptionist(
    val enabled: Boolean,
    val answerAfterS: Int,
    val duringQuietHours: Boolean,
    val available: Boolean = false,
    val voice: String = DEFAULT_VOICE,
    val spamToAssistant: Boolean? = null,
) {
    companion object {
        /** contract.DefaultReceptionistVoice. */
        const val DEFAULT_VOICE = "cedar"
    }
}

/** One voice the assistant can speak with (contract 4.18): its id for `receptionist.voice`, a name and a word on it. */
@Serializable
data class AssistantVoice(val id: String, val label: String, val description: String = "")

/** GET /v1/assistant/voices: the voices on offer, the default first. */
@Serializable
data class AssistantVoicesResponse(val voices: List<AssistantVoice> = emptyList())

/** The receptionist fields a PATCH changes: only the ones set are sent. */
@Serializable
data class ReceptionistPatch(
    val enabled: Boolean? = null,
    val answerAfterS: Int? = null,
    val duringQuietHours: Boolean? = null,
    val voice: String? = null,
    val spamToAssistant: Boolean? = null,
)

/*
 * Sending a call to the assistant, the live transcript and picking up (contract 4.16).
 */

/**
 * POST /v1/calls/{call_id}/assistant: the caller's given name from this phone's contacts, so the
 * assistant can greet them; null sends `{}`. It goes only into the assistant's prompt. [ring]:
 * the ring the person sent (contract 4.2, Rings); null leaves it out, as before rings.
 */
@Serializable
data class AssistantRequest(val firstName: String? = null, val ring: Int? = null) {
    /** Never the name. */
    override fun toString(): String = "AssistantRequest(name=${firstName != null}, ring=$ring)"
}

/** The 200 answer to POST /v1/calls/{call_id}/assistant: the call as this phone sees it now. */
@Serializable
data class AssistantResponse(val call: CallView)

/** One turn of the live transcript: [index] dense from 0; [text] only grows until [final]. */
@Serializable
data class LiveSegment(
    val index: Int,
    /** [TranscriptSpeaker.REMOTE] or [TranscriptSpeaker.ASSISTANT]. */
    val speaker: String,
    /** Milliseconds from when the assistant answered. */
    val startMs: Long,
    val text: String,
    val final: Boolean,
) {
    /** Never the text: it is private. */
    override fun toString(): String = "LiveSegment($index, $speaker, $startMs, final=$final)"
}

/** GET /v1/calls/{call_id}/live-transcript: every segment so far, in index order. */
@Serializable
data class LiveTranscript(val callId: String, val segments: List<LiveSegment> = emptyList())

/**
 * The `live_transcript` event: only the new or changed segments of [callId]. The app puts each
 * in place by its index, and reads [LiveTranscript] again after hello or a gap.
 */
@Serializable
data class LiveTranscriptEvent(val callId: String, val segments: List<LiveSegment>)
