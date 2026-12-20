package nl.digitalpals.link.domain

import java.util.Locale
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.TranscriptResponse
import nl.digitalpals.link.api.TranscriptSpeaker
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.api.Transcripts
import nl.digitalpals.link.api.TranscriptsPatch

/** The mark a Recents row shows for its calls' transcripts: quiet, and none for failed. */
enum class TranscriptMark { READY, PENDING }

/** One turn of a call's conversation as the detail shows it. */
data class TranscriptTurn(
    val who: TranscriptRules.Who,
    /** “You”, the contact's name or the number, or “Assistant”. */
    val name: String,
    /** “0:02”, “1:04:09”: from the start of the recording. */
    val time: String,
    val text: String,
) {
    /** Never the text: it is private. */
    override fun toString(): String = "TranscriptTurn($who, $time)"
}

/**
 * Call transcripts (contract 4.12 and 4.14, docs/transcripts.md): the merge and notice of the
 * `transcripts` settings group, a port of contract.MergeTranscripts and
 * contract.TranscriptsNotice tested against server/callsvc/contract/testdata/transcripts_rules.json,
 * the marks in Recents, and every word Settings and the call's detail show about them.
 * Pure: the transcript's text passes through and is never logged.
 */
object TranscriptRules {
    const val FIELD = "transcripts"

    sealed interface Merge {
        data class Ok(val transcripts: Transcripts) : Merge

        /** `422 invalid_field` on [field]: no transcripts, or an empty one. */
        data class Invalid(val field: String) : Merge
    }

    /** [patch] merged into [stored] and checked: an absent or empty patch is invalid. */
    fun merge(stored: Transcripts, patch: TranscriptsPatch?): Merge {
        val enabled = patch?.enabled ?: return Merge.Invalid(FIELD)
        return Merge.Ok(stored.copy(enabled = enabled))
    }

    /** contract.TranscriptsNotice: the server_change the other phones get for [stored] → [merged], or null. */
    fun notice(stored: Transcripts, merged: Transcripts): String? = when {
        merged.enabled && !stored.enabled -> ServerAlerts.TRANSCRIPTS_ON
        !merged.enabled && stored.enabled -> ServerAlerts.TRANSCRIPTS_OFF
        else -> null
    }

    // ---- Settings ------------------------------------------------------------------------------

    /** What the switch says when a change can't be made, for Link's `422` on [field]. */
    fun refusal(field: String?): String = if (field == FIELD) "Nothing changed." else QuietHoursRules.NOT_TAKEN

    const val SWITCH = "Transcripts"
    const val SWITCH_ON = "Calls are recorded, transcribed and summarised at home"
    const val SWITCH_OFF = "Off: calls aren't recorded"

    /** Under the switch, on or off. */
    fun switchLine(t: Transcripts): String = if (t.enabled) SWITCH_ON else SWITCH_OFF

    // ---- one call (contract 4.14, “Transcribing one call”) -------------------------------------

    /** The per-call switch on the incoming and in-call screens and the keypad. */
    const val CALL_SWITCH = "Transcribe"

    /** Under the switch once a recorded call is connected: it can't be turned off any more. */
    const val CALL_LOCKED = "On until the call ends"

    /**
     * Under the switch when Link didn't take a change (refused, or out of reach): what Link does
     * with this call, as the switch shows it ([on] is Link's value).
     */
    fun callNotChanged(on: Boolean): String =
        if (on) "Couldn't turn it off: Link records this call" else "Couldn't turn it on: Link doesn't record this call"

    /** The plain lines under the switch: what happens, and what doesn't. */
    const val HOW =
        "Link records each call on both sides and has it transcribed and summarised on its own computer at home. " +
            "The audio is deleted afterwards. Nobody on the call hears an announcement."

    // ---- Recents -------------------------------------------------------------------------------

    /** A history entry's own mark: ready and pending show; failed and none don't. */
    fun mark(e: HistoryEntry): TranscriptMark? = when (e.transcript) {
        TranscriptState.READY -> TranscriptMark.READY
        TranscriptState.PENDING -> TranscriptMark.PENDING
        else -> null
    }

    /** A folded row's mark: ready when any call has one, else pending when any is on its way. */
    fun mark(entries: List<HistoryEntry>): TranscriptMark? {
        val marks = entries.mapNotNull(::mark)
        return when {
            TranscriptMark.READY in marks -> TranscriptMark.READY
            TranscriptMark.PENDING in marks -> TranscriptMark.PENDING
            else -> null
        }
    }

    /** A call with a transcript in any state: its detail can open (failed says why there is none). */
    fun has(e: HistoryEntry): Boolean = e.transcript != null

    /** The row's mark for screen readers and the pending row's words. */
    const val MARK_READY = "Transcript"
    const val MARK_PENDING = "Transcribing…"

    // ---- the call's detail ---------------------------------------------------------------------

    const val TITLE = "Call transcript"
    const val SUMMARY = "Summary"
    const val CONVERSATION = "Conversation"
    const val OPEN = "Transcript"
    const val OWNER = "You"
    const val ASSISTANT = "Assistant"

    /** The other party of a withheld number. */
    const val OTHER_PERSON = "Other person"

    const val PENDING = "Transcribing at home…"
    const val PENDING_LINE = "The summary and transcript show here when they're ready."
    const val FAILED = "No transcript"
    const val FAILED_LINE = "Link couldn't make a transcript of this call."
    const val NOT_FOUND = "No transcript"
    const val NOT_FOUND_LINE = "This call has no transcript, or it was deleted."
    const val NO_SPEECH = "No one spoke in this call."
    const val CANT_REACH = "Can't reach the Link server."
    const val PAUSED = "This phone is paused on the server."
    const val TRY_AGAIN = "Try again"
    const val COPY = "Copy"
    const val SHARE = "Share"
    const val COPIED = "Summary copied"

    /** Each segment belongs to the owner, the other party or the assistant. */
    enum class Who { OWNER, REMOTE, ASSISTANT }

    fun who(speaker: String): Who = when (speaker) {
        TranscriptSpeaker.OWNER -> Who.OWNER
        TranscriptSpeaker.ASSISTANT -> Who.ASSISTANT
        // Treat unknown speakers as the other party so they never appear as “You”.
        else -> Who.REMOTE
    }

    /** “0:02”, “12:40”, “1:04:09”. */
    fun time(ms: Long): String {
        val s = (ms.coerceAtLeast(0)) / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.ENGLISH, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ENGLISH, "%d:%02d", m, sec)
    }

    /**
     * The conversation, in the order Link sends it: each turn named “You”, the other party
     * ([remoteName]: the contact's name or the number as the app shows it elsewhere) or
     * Assistant.
     */
    fun turns(t: TranscriptResponse, remoteName: String): List<TranscriptTurn> = t.segments.map { s ->
        val who = who(s.speaker)
        TranscriptTurn(
            who = who,
            name = when (who) {
                Who.OWNER -> OWNER
                Who.REMOTE -> remoteName
                Who.ASSISTANT -> ASSISTANT
            },
            time = time(s.startMs),
            text = s.text,
        )
    }

    // ---- corrections (docs/transcripts.md, “Corrections”) --------------------------------------

    /** The Conversation header's action: shows a pencil on every turn. */
    const val EDIT = "Edit"
    const val EDIT_DONE = "Done"
    const val EDIT_HINT = "Tap a line to correct what Link heard."
    const val EDIT_TITLE = "Correct this line"

    /** The pencil on a turn, for screen readers: whose line, and when. */
    fun editLabel(turn: TranscriptTurn): String {
        val speaker = if (turn.who == Who.OWNER) "you" else turn.name
        return "Correct what $speaker said at ${turn.time}"
    }

    const val EDIT_ACTION = "Correct"
    const val EDIT_FIELD = "What was said"
    const val REMEMBER = "Remember a spelling"
    const val REMEMBER_LINE = "Save a name or a few words as a spelling hint for later calls."
    const val REMEMBER_FIELD = "Spelling"
    const val SAVE = "Save"
    const val CANCEL = "Cancel"
    const val EDIT_EMPTY = "Type what was said."
    const val EDITED = "Correction saved"
    const val CHANGED_ELSEWHERE = "This transcript changed on another phone. Here it is as it is now."
    const val REGENERATE_FAILED = "Couldn't update the summary. Try again."

    /** The summary card's action: Link makes the summary again from the corrected transcript. */
    const val UPDATE_SUMMARY = "Update summary"
    const val UPDATING_SUMMARY = "Updating the summary…"

    /** Why Link didn't take a correction, for its error code. */
    fun editRefusal(code: String?): String = when (code) {
        "home_lan_only" -> "Corrections with a spelling to remember can be saved only at home."
        "device_disabled" -> PAUSED
        "rate_limited" -> "Too many changes at once. Wait a moment and try again."
        "invalid_field" -> "Link didn't take that correction."
        "transcript_changed" -> CHANGED_ELSEWHERE
        else -> "Couldn't save the correction. Try again."
    }

    /** What a share of the summary carries: who and when, then the summary. */
    fun shareText(title: String, whenText: String, summary: String): String = "$title · $whenText\n\n$summary"
}
