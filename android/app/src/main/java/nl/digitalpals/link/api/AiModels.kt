package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * Link AI (docs/android-app.md, “Link AI”): the `ai` group of the shared settings, GET
 * /v1/ai/status and POST /v1/history/search. Rules and issues stay strings, so a newer
 * server's value never breaks decoding. Numbers and search words are private: never logged.
 */

/**
 * The `ai` settings group: who gets the assistant, how long transcripts and the assistant's
 * notes are kept, and the monthly OpenAI budget. Quiet hours win over the rules, except that
 * favourites ring through them when [favouritesBreakQuiet] is on.
 */
@Serializable
data class AiSettings(
    /** Favourites still ring during quiet hours. */
    val favouritesBreakQuiet: Boolean = false,
    /** Numbers the owner chose himself (canonical, at most 128); never the phone's contacts. */
    val knownNumbers: List<String> = emptyList(),
    val favouritesRule: String = AiRule.NORMAL,
    val knownRule: String = AiRule.NORMAL,
    val unknownRule: String = AiRule.NORMAL,
    /** Days transcripts and the assistant's notes are kept: 7, 30 or 90. */
    val retentionDays: Int = 90,
    /** The monthly budget in US cents, 0 to 1 000 000; 0: no budget. */
    val budgetCents: Long = 0,
    /** The blended estimated rate in US cents a minute, 0 to 10 000; 0: unknown. */
    val rateCentsPerMinute: Long = 0,
) {
    /** Never the numbers: they are private. */
    override fun toString(): String =
        "AiSettings(fav=$favouritesRule, known=$knownRule ${knownNumbers.size}, unknown=$unknownRule, quiet=$favouritesBreakQuiet, keep=$retentionDays)"
}

/** What a rule does with a call (`favourites_rule`, `known_rule`, `unknown_rule`). */
object AiRule {
    /** The usual: the assistant answers after its delay when it is on. */
    const val NORMAL = "normal"

    /** Ring the phones; the assistant doesn't answer by itself. */
    const val RING = "ring"

    /** The assistant answers at once. */
    const val ASSISTANT = "assistant"

    /** In the order the screen offers them. */
    val ALL = listOf(NORMAL, RING, ASSISTANT)
}

/** The `ai` fields a PATCH changes: only the ones set are sent. */
@Serializable
data class AiSettingsPatch(
    val favouritesBreakQuiet: Boolean? = null,
    val knownNumbers: List<String>? = null,
    val favouritesRule: String? = null,
    val knownRule: String? = null,
    val unknownRule: String? = null,
    val retentionDays: Int? = null,
    val budgetCents: Long? = null,
    val rateCentsPerMinute: Long? = null,
) {
    override fun toString(): String = "AiSettingsPatch(known=${knownNumbers?.size}, keep=$retentionDays)"
}

/** GET /v1/ai/status: this month's use of OpenAI, as Link estimates it, and what needs a look. */
@Serializable
data class AiStatus(
    /** `2026-12`. */
    val month: String,
    /** Seconds of calls OpenAI handled this month. */
    val seconds: Long,
    /** The estimated cost so far in US cents. */
    val estimatedCents: Long,
    /** [AiIssue] words; empty when all is well. */
    val issues: List<String>,
)

/** The issues GET /v1/ai/status names; an unknown one shows as a general warning. */
object AiIssue {
    const val OPENAI_UNAVAILABLE = "openai_unavailable"
    const val TRANSCRIPTION_STALLED = "transcription_stalled"
    const val SUMMARIES_FAILING = "summaries_failing"
    const val BUDGET_WARNING = "budget_warning"
}

/**
 * POST /v1/history/search: the calls whose transcript or summary has [query] (1 to 120
 * characters, trimmed), answered like GET /v1/history; [before] is the last page's opaque
 * `next_before`.
 */
@Serializable
data class HistorySearchRequest(val query: String, val before: String? = null) {
    /** Never the words: they are private. */
    override fun toString(): String = "HistorySearchRequest(${query.length} chars, more=${before != null})"
}
