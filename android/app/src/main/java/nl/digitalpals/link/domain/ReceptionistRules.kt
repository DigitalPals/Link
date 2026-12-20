package nl.digitalpals.link.domain

import nl.digitalpals.link.api.AssistantMessage
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.Receptionist
import nl.digitalpals.link.api.ReceptionistPatch

/**
 * The receptionist (contract 4.12 and 4.16, docs/receptionist.md): the merge and checks of the
 * `receptionist` settings group, a port of contract.MergeReceptionist and
 * contract.ReceptionistNotice tested against server/callsvc/contract/testdata/receptionist_rules.json,
 * and every word the app shows about the assistant: Settings, the call screens, Recents, a
 * call's detail and the `assistant.message` notification. Pure: what the assistant learned
 * (names, reasons, numbers) passes through and is never logged.
 */
object ReceptionistRules {
    const val FIELD = "receptionist"
    const val FIELD_ANSWER_AFTER = "receptionist.answer_after_s"
    const val FIELD_VOICE = "receptionist.voice"

    const val MIN_ANSWER_AFTER_S = 10
    const val MAX_ANSWER_AFTER_S = 20
    const val DEFAULT_ANSWER_AFTER_S = 15

    /** The delays Settings offers, shortest first: every second from 10 to 20. */
    val ANSWER_AFTER: List<Int> = (MIN_ANSWER_AFTER_S..MAX_ANSWER_AFTER_S).toList()

    /** contract: a whole number from 10 to 20. */
    fun answerAfterValid(s: Int): Boolean = s in MIN_ANSWER_AFTER_S..MAX_ANSWER_AFTER_S

    /** contract.DefaultReceptionistVoice: the voice the owner chose (docs/ai-features.md). */
    const val DEFAULT_VOICE = Receptionist.DEFAULT_VOICE

    /** contract.ReceptionistVoices' ids, the default first: the voices a phone may choose. */
    val VOICES: List<String> = listOf(DEFAULT_VOICE)

    /**
     * contract.ReceptionistVoiceValid: one of [voices], exactly as written. [voices] is what
     * GET /v1/assistant/voices offers when the app has read it, so a voice a newer Link adds
     * can be chosen; [VOICES] before that.
     */
    fun voiceValid(id: String, voices: Collection<String> = VOICES): Boolean = id in voices

    sealed interface Merge {
        /** The group after the change. */
        data class Ok(val receptionist: Receptionist) : Merge

        /** `422 invalid_field` on [field]. */
        data class Invalid(val field: String) : Merge
    }

    /** [patch] merged into [stored] and checked, in the call service's order: an absent or empty patch, then the delay, then the voice. */
    fun merge(stored: Receptionist, patch: ReceptionistPatch?, voices: Collection<String> = VOICES): Merge {
        if (patch == null || (patch.enabled == null && patch.answerAfterS == null && patch.duringQuietHours == null && patch.voice == null &&
                patch.spamToAssistant == null)
        ) {
            return Merge.Invalid(FIELD)
        }
        if (patch.answerAfterS != null && !answerAfterValid(patch.answerAfterS)) return Merge.Invalid(FIELD_ANSWER_AFTER)
        if (patch.voice != null && !voiceValid(patch.voice, voices)) return Merge.Invalid(FIELD_VOICE)
        return Merge.Ok(
            stored.copy(
                enabled = patch.enabled ?: stored.enabled,
                answerAfterS = patch.answerAfterS ?: stored.answerAfterS,
                duringQuietHours = patch.duringQuietHours ?: stored.duringQuietHours,
                voice = patch.voice ?: stored.voice,
                spamToAssistant = patch.spamToAssistant ?: stored.spamToAssistant,
            ),
        )
    }

    /**
     * contract.ReceptionistNotice: the server_change the other phones get for [stored] →
     * [merged], or null. Turned on, or a new delay, quiet-hours choice or voice while on: on;
     * turned off: off; anything else (spam_to_assistant alone too): none.
     */
    fun notice(stored: Receptionist, merged: Receptionist): String? = when {
        merged.enabled && merged.copy(spamToAssistant = stored.spamToAssistant) != stored -> ServerAlerts.RECEPTIONIST_ON
        !merged.enabled && stored.enabled -> ServerAlerts.RECEPTIONIST_OFF
        else -> null
    }

    /** What the section says when a change can't be made, for Link's `422` on [field]. */
    fun refusal(field: String?): String = when (field) {
        FIELD_ANSWER_AFTER -> "Link can't use that delay."
        FIELD_VOICE -> "Link can't use that voice."
        FIELD -> "Nothing changed."
        else -> QuietHoursRules.NOT_TAKEN
    }

    // ---- Settings ------------------------------------------------------------------------------

    const val SECTION = "Assistant"
    const val SWITCH = "Assistant"

    /** Under the switch. */
    fun switchLine(r: Receptionist): String =
        if (r.enabled) "Answers calls you don't pick up after ${seconds(r.answerAfterS)}" else "Off: calls you don't pick up go to voicemail"

    const val ANSWER_AFTER_TITLE = "Answer after"

    /** Under the delay: why it is at most 20 s. */
    val ANSWER_AFTER_LINE = if (DialingProfile.current == DialingProfile.NL_ODIDO) {
        "Odido's voicemail takes over at 30 s, so the assistant answers before that."
    } else {
        "Choose a delay shorter than your carrier’s voicemail timeout."
    }

    const val QUIET_HOURS = "Also during quiet hours"
    const val QUIET_HOURS_ON = "Answers at once while quiet hours apply"
    const val QUIET_HOURS_OFF = "During quiet hours callers go to voicemail"

    fun quietHoursLine(r: Receptionist): String = if (r.duringQuietHours) QUIET_HOURS_ON else QUIET_HOURS_OFF

    /** Contract 5.6: no `assistant.message` push when quiet hours apply as the call ends. */
    const val QUIET_MESSAGES = "During quiet hours no notification comes when it takes a message: the message waits in Recents."

    /** Under “When it answers”: the delay's reason, then what quiet hours do to its messages. */
    val WHEN_FOOTER = "$ANSWER_AFTER_LINE $QUIET_MESSAGES"

    /** The suspected spam switch (contract 4.19): on its own, whatever the assistant switch says. */
    const val SPAM_TO_ASSISTANT = "Suspected spam goes to the assistant"
    const val SPAM_TO_ASSISTANT_LINE = "Google Phone on the Pixel flags the call"

    /** Contract 4.19: a Favourite, or a caller whose rule is Ring, only gets the label. */
    const val SPAM_FOOTER = "Favourites and callers set to Ring in Link AI still ring: a spam label alone never sends them to the assistant."

    /** The switch shows only when Link sends `spam_to_assistant`: an older Link refuses the field. */
    fun spamSwitchShown(r: Receptionist): Boolean = r.spamToAssistant != null

    /**
     * The plain lines under the switch: who answers, that callers' voices go to OpenAI, what it
     * does and never does, and that Link keeps what it answers (contract 4.16).
     */
    const val HOW =
        "When you don't answer, an assistant answers for you. " +
            "Callers talk to OpenAI, so their voices go to OpenAI. " +
            "It speaks Dutch unless the caller uses another language, says it's your assistant and never pretends to be you. " +
            "It takes a message or puts the caller through. " +
            "Link keeps the message and a transcript of each call it answers, even with Transcripts off."

    /** “15 s”, kept on one line. */
    fun seconds(s: Int): String = "$s\u00A0s"

    // ---- calls ---------------------------------------------------------------------------------

    /** Where calls are shown, while the assistant has a call (state `assistant`). */
    const val ANSWERING = "The assistant is answering"

    /** The incoming screen of a call the assistant put through. */
    const val SCREENED = "Screened by the assistant"

    /** The ringing stopped because the assistant answered (`call.ended` reason `assistant`). */
    const val ANSWERED = "The assistant answered"

    /** A put-through no one took: the call went back to the assistant. */
    const val BACK = "Back to the assistant"

    // ---- sending a ringing call to the assistant (contract 4.16) -------------------------------

    /** The incoming screen's button and the ringing notification's action. */
    const val SEND = "Assistant"

    /** The ring ended because this phone sent the call to the assistant. */
    const val SENT = "Sent to the assistant"
    const val SENT_LINE = "It answers the caller now"

    /**
     * The screened ring's notification text: what the caller told the assistant, from the call
     * view (never from the push); null until it arrives. “Jan de Vries: About the quote”.
     */
    fun screenedLine(name: String?, reason: String?): String? {
        val n = name?.trim()?.takeIf { it.isNotEmpty() }
        val r = reason?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            n != null && r != null -> "$n: $r"
            else -> n ?: r
        }
    }

    // ---- the live view of a call with the assistant (contract 4.16) ----------------------------

    const val LIVE_CONNECTING = "Connecting to the assistant…"
    const val LIVE_SCREENING = "Putting the call through"
    const val LIVE_SCREENING_LINE = "Your phones ring. Answer there to take the call."
    const val LIVE_PICKING_UP = "Picking up…"
    const val LIVE_HERE = "On this phone"
    const val LIVE_ELSEWHERE = "Answered on another phone"
    const val LIVE_ENDED = "Call ended"
    const val LIVE_GONE = "This call has ended"
    const val PICK_UP = "Pick up"
    const val RETURN_TO_CALL = "Return to call"
    const val SPEAKER_ASSISTANT = "Assistant"
    const val NOTHING_SAID = "Nothing said yet."

    /** The live view over the lock screen: what is said shows only once the phone is unlocked. */
    const val LIVE_LOCKED = "Unlock to see what's said"
    const val UNLOCK = "Unlock"
    const val NO_LIVE = "This Link server shows no live transcript."
    const val CANT_REACH = "Can't reach the Link server."

    /**
     * Why the live view's call ended, from its end reason. `assistant_failed` before the assistant
     * [answered] means it couldn't take the call (Link gave the caller busy); after, that it
     * stopped working. Neither says the caller reached voicemail: Link can't know.
     */
    fun liveEnded(reason: nl.digitalpals.link.api.EndReason?, answered: Boolean = true): String? = when (reason) {
        nl.digitalpals.link.api.EndReason.ASSISTANT -> "The assistant ended the call, or the caller hung up"
        nl.digitalpals.link.api.EndReason.ASSISTANT_FAILED -> if (answered) "The assistant stopped working" else COULDNT_ANSWER
        nl.digitalpals.link.api.EndReason.CALLER_CANCELLED -> "The caller hung up"
        nl.digitalpals.link.api.EndReason.COMPLETED -> "A phone took the call"
        nl.digitalpals.link.api.EndReason.DECLINED -> COULDNT_ANSWER
        nl.digitalpals.link.api.EndReason.SERVICE_RESTART -> "The Link server restarted"
        else -> null
    }

    /** The assistant never answered: `assistant_failed` without its part, or an older Link's decline. */
    const val COULDNT_ANSWER = "The assistant couldn't answer the call"

    /** Why Pick up didn't work, for the call service's error [code] ([httpStatus]); null: out of reach. */
    fun pickupRefusal(code: String?, httpStatus: Int?): String = when {
        code == "call_answered_elsewhere" -> "Another phone took the call."
        code == "call_ended" -> "The call has ended."
        code == "invalid_call_state" -> "The call can't be picked up right now."
        httpStatus == 503 -> "Link can't connect calls right now."
        httpStatus == null -> CANT_REACH
        else -> "Couldn't pick up the call."
    }

    // ---- the `assistant.answered` push (contract 5.7) ------------------------------------------

    /** Android's own text, with the caller it looks up itself; the neutral one when it can't. */
    const val ANSWERING_TITLE = ANSWERING

    /** contract.AssistantAnsweringAlertTitle and AssistantAnsweringAlertBody: no name or number. */
    const val ANSWERING_ALERT_TITLE = "The assistant is answering a call"
    const val ANSWERING_ALERT_BODY = "Open Link to follow it or pick up."

    /** contract.SpamAnsweringAlertTitle and SpamAnsweringAlertBody: a call with the suspected spam label (4.19). */
    const val SPAM_ANSWERING_TITLE = "Suspected spam call"
    const val SPAM_ANSWERING_BODY = "The assistant is answering it. Open Link to follow it or pick up."

    // ---- the suspected spam label (contract 4.19) ----------------------------------------------

    /** Next to the caller, never instead of the number: the call screens, the live view and Recents. */
    const val SUSPECTED_SPAM = "Suspected spam"

    /** One call of a folded row, and the person page: lower case after a “·”. */
    const val SUSPECTED_SPAM_LINE = "suspected spam"

    // ---- Recents and the call's detail ---------------------------------------------------------

    /** The outcome of an assistant call as Recents says it: “Message from Jan de Vries”, “Put through”, … */
    fun outcome(outcome: String, message: AssistantMessage?): String = when (outcome) {
        AssistantOutcome.MESSAGE -> message?.callerName?.takeIf { it.isNotBlank() }?.let { "Message from $it" } ?: "Message"
        AssistantOutcome.PUT_THROUGH -> "Put through"
        AssistantOutcome.NO_MESSAGE -> "No message"
        AssistantOutcome.FAILED -> "Assistant failed"
        else -> "Assistant"
    }

    /** The outcome as a sentence, the title of the detail's card. */
    fun outcomeTitle(outcome: String): String = when (outcome) {
        AssistantOutcome.MESSAGE -> "The assistant took a message"
        AssistantOutcome.PUT_THROUGH -> "The assistant put the call through"
        AssistantOutcome.NO_MESSAGE -> "The assistant answered; no message"
        AssistantOutcome.FAILED -> "The assistant stopped working"
        else -> "The assistant answered"
    }

    /** One call of a folded row and the opened row's detail: “the assistant answered · message”. */
    fun callLine(outcome: String): String = when (outcome) {
        AssistantOutcome.MESSAGE -> "the assistant took a message"
        AssistantOutcome.PUT_THROUGH -> "put through by the assistant"
        AssistantOutcome.NO_MESSAGE -> "the assistant answered, no message"
        AssistantOutcome.FAILED -> "the assistant stopped working"
        else -> "the assistant answered"
    }

    /** The history entry's message, when there is one; urgent marks the row. */
    fun urgent(e: HistoryEntry): Boolean = e.assistant?.message?.urgent == true

    /** What the caller told the assistant: its message's reason (null without a message). */
    fun reason(e: HistoryEntry): String? =
        e.assistant?.takeIf { it.outcome == nl.digitalpals.link.api.AssistantOutcome.MESSAGE }?.message?.reason?.trim()?.takeIf { it.isNotEmpty() }

    /** The opened row's link to an assistant call's detail. */
    const val OPEN_MESSAGE = "Read message"
    const val OPEN = "Assistant"

    const val URGENT = "Urgent"
    const val NAME = "Name"
    const val REASON = "About"
    const val CALL_BACK_ON = "Call back on"
    const val CALL_BACK = "Call back"

    /** The call-back number as the detail shows it: “06 1234 5678”. */
    fun callbackDisplay(number: String): String = PhoneFormat.format(PhoneFormat.toNational(number))

    // ---- the `assistant.message` push (contract 5.6) -------------------------------------------

    /** contract.AssistantAlertTitle and AssistantAlertBody: fixed, never the name, number or reason. */
    const val ALERT_TITLE = "The assistant took a message"
    const val ALERT_BODY = "Open Link to read it."
}
