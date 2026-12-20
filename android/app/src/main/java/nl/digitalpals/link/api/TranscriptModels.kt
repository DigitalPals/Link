package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * Call transcripts (contract 4.14, docs/transcripts.md): the summary and the conversation of a
 * call Link recorded while transcripts were on. Read only when a call's detail opens, kept in
 * memory while it shows, and never logged or written to disk. States and speakers stay strings,
 * so a newer server's value never breaks decoding.
 */

/** A transcript's state, in the history entry, the transcript and the `transcript` event. */
object TranscriptState {
    /** Recorded, and waiting for the worker or being transcribed. */
    const val PENDING = "pending"

    /** Stored; the audio is deleted. */
    const val READY = "ready"

    /** No transcript could be made; the audio is deleted. */
    const val FAILED = "failed"
}

/** Who speaks in a [TranscriptSegment]. */
object TranscriptSpeaker {
    /** the owner. */
    const val OWNER = "owner"

    /** The other party. */
    const val REMOTE = "remote"

    /** The AI receptionist that answered for the owner (contract 4.16). */
    const val ASSISTANT = "assistant"
}

/** One turn of the conversation: times are milliseconds from the start of the recording. */
@Serializable
data class TranscriptSegment(
    val speaker: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
) {
    /** Never the text: it is private. */
    override fun toString(): String = "TranscriptSegment($speaker, $startMs..$endMs)"
}

/** GET /v1/calls/{call_id}/transcript. */
@Serializable
data class TranscriptResponse(
    val callId: String,
    val state: String,
    /** Only while ready: the call's language, such as `nl` or `en`. */
    val language: String? = null,
    /** Only while ready, and absent for a call without speech. */
    val summary: String? = null,
    /** The conversation in start order; empty unless ready, and for a call without speech. */
    val segments: List<TranscriptSegment> = emptyList(),
    /** Its segments can be corrected and its summary made again (PATCH); absent or false: read only. */
    val editable: Boolean? = null,
    /** A new summary is being made after a correction: the transcript itself stays ready. */
    val summaryPending: Boolean? = null,
) {
    /** The detail offers Edit and Update summary only when Link says so. */
    val canEdit: Boolean get() = editable == true && state == TranscriptState.READY

    /** “Updating the summary…”: a `transcript` event says when it is done. */
    val updatingSummary: Boolean get() = summaryPending == true

    /** Never the summary or the text: they are private. */
    override fun toString(): String = "TranscriptResponse($callId, $state, ${segments.size} segments)"
}

/** The `transcript` event: a call's transcript changed state. The call id and the state only, never text. */
@Serializable
data class TranscriptEvent(val callId: String, val state: String)

/** PUT /v1/calls/{call_id}/transcribe (contract 4.14): record this call for a transcript, or not. */
@Serializable
data class TranscribeRequest(val enabled: Boolean)

/** The 200 answer to PUT /v1/calls/{call_id}/transcribe: the call as this phone sees it now. */
@Serializable
data class TranscribeResponse(val call: CallView)

/**
 * PATCH /v1/calls/{call_id}/transcript (docs/transcripts.md, “Corrections”): one segment's
 * corrected text, made against the text this phone showed ([expected], exactly), with an
 * optional spelling for Link to remember; or, alone, [regenerate] to make the summary again.
 * Unset fields are left out of the JSON.
 */
@Serializable
data class TranscriptPatchRequest(
    /** The segment's place in the conversation, from 0. */
    val index: Int? = null,
    val expected: String? = null,
    val text: String? = null,
    /** A name or word as it should be spelled from now on (a term, never a sentence). */
    val remember: String? = null,
    val regenerate: Boolean? = null,
) {
    /** Never the texts: they are private. */
    override fun toString(): String =
        if (regenerate == true) "TranscriptPatchRequest(regenerate)" else "TranscriptPatchRequest($index, remember=${remember != null})"

    companion object {
        fun correct(index: Int, expected: String, text: String, remember: String? = null) =
            TranscriptPatchRequest(index = index, expected = expected, text = text, remember = remember)

        fun regenerate() = TranscriptPatchRequest(regenerate = true)
    }
}

/**
 * GET and PUT /v1/vocabulary (docs/transcripts.md): optional spelling hints. A PUT sends the whole list with the [version] it was
 * read at; `409 vocabulary_changed` when another phone changed it first. Kept by Link apart
 * from any call.
 */
@Serializable
data class Vocabulary(val version: Long, val terms: List<String> = emptyList()) {
    /** Never the terms: names are private. */
    override fun toString(): String = "Vocabulary(v$version, ${terms.size} terms)"
}
