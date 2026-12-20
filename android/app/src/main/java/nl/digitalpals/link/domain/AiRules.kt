package nl.digitalpals.link.domain

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.api.AiIssue
import nl.digitalpals.link.api.AiRule
import nl.digitalpals.link.api.AiSettings
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.api.AiStatus

/**
 * Link AI (docs/android-app.md, “Link AI”): the checks and merge of the shared settings' `ai`
 * group, its words, the cost estimate and the warnings of GET /v1/ai/status. Pure: numbers and
 * search words pass through and are never logged.
 */
object AiRules {
    const val FIELD = "ai"
    const val FIELD_KNOWN = "ai.known_numbers"
    const val FIELD_RETENTION = "ai.retention_days"
    const val FIELD_BUDGET = "ai.budget_cents"
    const val FIELD_RATE = "ai.rate_cents_per_minute"
    const val FIELD_FAVOURITES_RULE = "ai.favourites_rule"
    const val FIELD_KNOWN_RULE = "ai.known_rule"
    const val FIELD_UNKNOWN_RULE = "ai.unknown_rule"

    const val MAX_KNOWN = 128
    val RETENTION_DAYS = listOf(7, 30, 90)
    const val MAX_BUDGET_CENTS = 1_000_000L
    const val MAX_RATE_CENTS = 10_000L

    /** The share of the budget at which the app warns. */
    const val ALERT_PERCENT = 80

    /** A retry must not replace another phone's list or shorten retention without confirmation. */
    fun conflicts(original: AiSettings, latest: AiSettings, patch: AiSettingsPatch): Boolean =
        (patch.knownNumbers != null && patch.knownNumbers != latest.knownNumbers && original.knownNumbers != latest.knownNumbers) ||
            (patch.retentionDays != null && patch.retentionDays != latest.retentionDays && original.retentionDays != latest.retentionDays)

    sealed interface Merge {
        data class Ok(val ai: AiSettings) : Merge

        /** `422 invalid_field` on [field]. */
        data class Invalid(val field: String) : Merge
    }

    /** [patch] merged into [stored] and checked: an empty patch, then each field in the group's order. */
    fun merge(stored: AiSettings, patch: AiSettingsPatch?): Merge {
        if (patch == null || patch == AiSettingsPatch()) return Merge.Invalid(FIELD)
        patch.knownNumbers?.let { list ->
            if (list.size > MAX_KNOWN || list.toSet().size != list.size || list.any { !validKnown(it, stored.knownNumbers) }) {
                return Merge.Invalid(FIELD_KNOWN)
            }
        }
        if (patch.favouritesRule != null && patch.favouritesRule !in AiRule.ALL) return Merge.Invalid(FIELD_FAVOURITES_RULE)
        if (patch.knownRule != null && patch.knownRule !in AiRule.ALL) return Merge.Invalid(FIELD_KNOWN_RULE)
        if (patch.unknownRule != null && patch.unknownRule !in AiRule.ALL) return Merge.Invalid(FIELD_UNKNOWN_RULE)
        if (patch.retentionDays != null && patch.retentionDays !in RETENTION_DAYS) return Merge.Invalid(FIELD_RETENTION)
        if (patch.budgetCents != null && patch.budgetCents !in 0..MAX_BUDGET_CENTS) return Merge.Invalid(FIELD_BUDGET)
        if (patch.rateCentsPerMinute != null && patch.rateCentsPerMinute !in 0..MAX_RATE_CENTS) return Merge.Invalid(FIELD_RATE)
        return Merge.Ok(
            AiSettings(
                favouritesBreakQuiet = patch.favouritesBreakQuiet ?: stored.favouritesBreakQuiet,
                knownNumbers = patch.knownNumbers ?: stored.knownNumbers,
                favouritesRule = patch.favouritesRule ?: stored.favouritesRule,
                knownRule = patch.knownRule ?: stored.knownRule,
                unknownRule = patch.unknownRule ?: stored.unknownRule,
                retentionDays = patch.retentionDays ?: stored.retentionDays,
                budgetCents = patch.budgetCents ?: stored.budgetCents,
                rateCentsPerMinute = patch.rateCentsPerMinute ?: stored.rateCentsPerMinute,
            ),
        )
    }

    /** What the page says when Link refuses a change, for its `422` on [field]. */
    fun refusal(field: String?): String = when (field) {
        FIELD_KNOWN -> "Link can't use that list of numbers."
        FIELD_RETENTION -> "Link can keep them 7, 30 or 90 days."
        FIELD_BUDGET -> "The budget must be between \$0 and \$10,000."
        FIELD_RATE -> "The rate must be between \$0 and \$100 a minute."
        FIELD_FAVOURITES_RULE, FIELD_KNOWN_RULE, FIELD_UNKNOWN_RULE -> "Link can't use that choice."
        FIELD -> "Nothing changed."
        else -> QuietHoursRules.NOT_TAKEN
    }

    // ---- known numbers ---------------------------------------------------------------------------

    /** Existing canonical caller IDs can stay after a profile change. Adding or dialing still uses the active profile. */
    private fun validKnown(number: String, previous: List<String>): Boolean =
        canonical(number) == number || (number in previous && DialingProfile.entries.any {
            NumberRules.normalizeOutbound(number, it) == NumberCheck.Allowed(number)
        })

    /** The canonical form Link keeps ([FavouritesRules.normalize]), or null for a number Link can't use. */
    fun canonical(number: String): String? = FavouritesRules.normalize(number)

    sealed interface Add {
        data class Ok(val numbers: List<String>) : Add

        data class Refused(val why: String) : Add
    }

    /** [typed] added to [numbers] as the owner typed or picked it: canonical, once, and at most [MAX_KNOWN]. */
    fun add(numbers: List<String>, typed: String): Add {
        val n = canonical(typed.trim()) ?: return Add.Refused(NOT_A_NUMBER)
        if (n in numbers) return Add.Refused(ALREADY_KNOWN)
        if (numbers.size >= MAX_KNOWN) return Add.Refused(KNOWN_FULL)
        return Add.Ok(numbers + n)
    }

    fun remove(numbers: List<String>, number: String): List<String> = numbers.filterNot { it == number }

    const val NOT_A_NUMBER = "That isn't a number Link can use."
    const val ALREADY_KNOWN = "That number is on the list already."
    const val KNOWN_FULL = "The list is full: remove a number first."

    // ---- words -----------------------------------------------------------------------------------

    const val PAGE = "Link AI"
    const val PAGE_LINE = "Who gets the assistant, how long notes are kept, cost"
    const val NOT_OFFERED = "Link AI needs a newer Link server"

    const val WHO = "Who gets the assistant"
    const val FAVOURITES = "Favourites"
    const val KNOWN = "Known numbers"
    const val UNKNOWN = "Everyone else"
    const val WHO_FOOTER = "Quiet hours apply unless you let favourites ring through. The Favourites rule takes priority over Known numbers. " +
        "A suspected spam label never sends Favourites or callers set to Ring to the assistant."

    fun ruleLabel(rule: String): String = when (rule) {
        AiRule.NORMAL -> "Usual"
        AiRule.RING -> "Ring"
        AiRule.ASSISTANT -> "Assistant"
        else -> rule
    }

    fun ruleLine(rule: String): String = when (rule) {
        AiRule.NORMAL -> "The assistant answers after its delay when it's on"
        AiRule.RING -> "Your phones ring without an automatic answer, also for suspected spam"
        AiRule.ASSISTANT -> "The assistant answers at once when it's on"
        else -> "A choice this app doesn't know yet"
    }

    const val BREAK_QUIET = "Favourites ring during quiet hours"
    const val BREAK_QUIET_ON = "Your favourites get through, also at night"
    const val BREAK_QUIET_OFF = "Quiet hours apply to everyone"

    fun breakQuietLine(on: Boolean): String = if (on) BREAK_QUIET_ON else BREAK_QUIET_OFF

    const val KNOWN_FOOTER = "Only numbers you add here. Link never uploads your contacts."
    const val ADD_NUMBER = "Add a number"
    const val ADD_FIELD = "Phone number"
    const val NO_KNOWN = "No numbers yet"

    fun knownLine(count: Int): String = when (count) {
        0 -> "None yet"
        1 -> "1 number"
        else -> "$count numbers"
    }

    const val RETENTION = "Keep transcripts and notes"
    const val RETENTION_FOOTER = "After this, Link deletes call transcripts, summaries and the assistant's messages."

    fun retentionLabel(days: Int): String = "$days days"

    /** Shortening deletes what is older at once: the app asks first. */
    fun shortens(from: Int, to: Int): Boolean = to < from

    fun shortenTitle(days: Int): String = "Keep them $days days?"

    fun shortenBody(days: Int): String =
        "Link deletes transcripts, summaries and the assistant's messages older than $days days on both phones. This can't be undone."

    const val SHORTEN_CONFIRM = "Delete older"
    const val CANCEL = "Cancel"

    const val COST = "OpenAI cost"
    const val BUDGET = "Monthly budget"
    const val BUDGET_OFF = "Off"
    const val RATE = "Estimated rate"
    const val RATE_UNKNOWN = "Unknown"
    const val COST_FOOTER = "An estimate in US dollars from the minutes OpenAI handled and the rate you set; your OpenAI bill is what counts. The app warns at 80% of the budget."
    const val BUDGET_FIELD = "US dollars a month (0: off)"
    const val RATE_FIELD = "US dollars a minute (0: unknown)"
    const val SAVE = "Save"
    const val NOT_AMOUNT = "Type dollars with at most 2 decimals, such as 12.50 or 12,50."

    /** Why [text] isn't an amount for a field that goes up to [max] cents; null when it is one. */
    fun amountProblem(text: String, max: Long): String? = when {
        parseUsd(text, max) != null -> null
        parseUsd(text, Long.MAX_VALUE / 100) != null -> if (max == MAX_RATE_CENTS) "At most ${usd(max)} a minute." else "At most ${usd(max)} a month."
        else -> NOT_AMOUNT
    }

    /** A budget with no rate: Link can't price the minutes, so the budget never warns. */
    fun budgetWithoutRate(budgetCents: Long, rateCents: Long): Boolean = budgetCents > 0 && rateCents == 0L

    const val NO_RATE = "The budget can't be tracked without a rate: set the estimated rate a minute."

    /** The Link server page's row while the budget has no rate (the iPhone's title for it). */
    const val NO_RATE_ROW = "The budget needs a rate"

    /** This month's use without a rate: Link reports zero cents then, which is no price. */
    const val COST_UNKNOWN = "Cost unknown"

    /**
     * No rate in the settings this phone has: the minutes have no price, so no cost, share of
     * the budget or budget warning shows, whatever an older answer from Link still says.
     * Without the settings (an older Link) the app goes by Link's answer.
     */
    fun unpriced(ai: AiSettings?): Boolean = ai != null && ai.rateCentsPerMinute == 0L

    /** A budget warning, Link's or this phone's, needs a budget and a rate in the settings shown. */
    private fun budgetTracked(ai: AiSettings?): Boolean = ai == null || (ai.budgetCents > 0 && ai.rateCentsPerMinute > 0)

    // ---- money -----------------------------------------------------------------------------------

    /** “$0.10”, “$1,234.56”. */
    fun usd(cents: Long): String {
        val dollars = cents / 100
        val rest = (cents % 100).toString().padStart(2, '0')
        return "$" + String.format(Locale.ENGLISH, "%,d", dollars) + "." + rest
    }

    /** A typed amount in dollars (“12”, “12.5”, “$0.05”) as cents, within 0..[max]; null when it isn't one. */
    fun parseUsd(text: String, max: Long): Long? {
        val input = text.trim().removePrefix("$").trim()
        // Dutch keyboards use a decimal comma. Strip only valid US grouping.
        val t = if (GROUPED_USD.matches(input)) input.replace(",", "") else input.replace(',', '.')
        if (t.isEmpty() || !AMOUNT.matches(t)) return null
        val parts = t.split('.')
        val whole = parts[0].ifEmpty { "0" }.toLongOrNull() ?: return null
        if (whole > max) return null
        val frac = parts.getOrNull(1).orEmpty().padEnd(2, '0').toLong()
        val cents = whole * 100 + frac
        return cents.takeIf { it in 0..max }
    }

    /** cents → the field's text: “12.50”, “0” for none. */
    fun amountText(cents: Long): String = if (cents == 0L) "0" else "${cents / 100}.${(cents % 100).toString().padStart(2, '0')}"

    private val GROUPED_USD = Regex("""[1-9]\d{0,2}(,\d{3})+(\.\d{1,2})?""")
    private val AMOUNT = Regex("^\\d{0,7}(\\.\\d{1,2})?$")

    fun budgetLine(cents: Long): String = if (cents == 0L) BUDGET_OFF else "${usd(cents)} a month"

    fun rateLine(cents: Long): String = if (cents == 0L) RATE_UNKNOWN else "${usd(cents)} a minute"

    // ---- status ----------------------------------------------------------------------------------

    const val STATUS = "This month"
    const val STATUS_NOT_OFFERED = "This Link server doesn't report AI use yet."

    /** “December 2026”, from `2026-12`; the raw text when it isn't a month. */
    fun monthLabel(month: String): String = runCatching {
        val (y, m) = month.split('-').map { it.toInt() }
        LocalDate.of(y, m, 1).format(MONTH)
    }.getOrDefault(month)

    private val MONTH = DateTimeFormatter.ofPattern("LLLL yyyy", Locale.ENGLISH)

    /** “2 min”, “1 h 5 min”, “45 s”. */
    fun duration(seconds: Long): String = when {
        seconds < 60 -> "$seconds s"
        seconds < 3600 -> "${seconds / 60} min"
        else -> "${seconds / 3600} h ${(seconds % 3600) / 60} min"
    }

    /** The budget's share used, in whole percent; null without a budget or a rate. */
    fun budgetPercent(status: AiStatus, ai: AiSettings?): Int? {
        if (unpriced(ai)) return null
        val budget = ai?.budgetCents?.takeIf { it > 0 } ?: return null
        return ((status.estimatedCents * 100) / budget).toInt()
    }

    /**
     * Link says so, or this phone works it out: 80% of a set budget or more. Never once the
     * settings shown have no budget or no rate: Link's warning is then from before that.
     */
    fun budgetAlert(status: AiStatus, ai: AiSettings?): Boolean =
        budgetTracked(ai) && (AiIssue.BUDGET_WARNING in status.issues || (budgetPercent(status, ai) ?: 0) >= ALERT_PERCENT)

    /** “$0.10 of $25.00 · 2 min”, without a budget “$0.10 · 2 min”, without a rate “Cost unknown · 2 min”. */
    fun usageLine(status: AiStatus, ai: AiSettings?): String {
        if (unpriced(ai)) return "$COST_UNKNOWN · ${duration(status.seconds)}"
        val budget = ai?.budgetCents?.takeIf { it > 0 }
        val cost = if (budget != null) "${usd(status.estimatedCents)} of ${usd(budget)}" else usd(status.estimatedCents)
        return "$cost · ${duration(status.seconds)}"
    }

    /** This month's estimate beside “OpenAI cost”; null without a rate. */
    fun costText(status: AiStatus, ai: AiSettings?): String? = if (unpriced(ai)) null else usd(status.estimatedCents)

    /**
     * One warning a line, Link's first, then the budget's when Link didn't name it. Link's budget
     * warning is dropped once the settings shown have no budget or no rate ([budgetAlert]).
     */
    fun warnings(status: AiStatus, ai: AiSettings?): List<String> {
        val issues = status.issues.filter { it != AiIssue.BUDGET_WARNING || budgetTracked(ai) }
        val out = issues.map { issueText(it, status, ai) }.distinct().toMutableList()
        if (AiIssue.BUDGET_WARNING !in issues && budgetAlert(status, ai)) out += issueText(AiIssue.BUDGET_WARNING, status, ai)
        return out
    }

    fun issueText(issue: String, status: AiStatus, ai: AiSettings?): String = when (issue) {
        // OpenAI runs only the assistant: transcripts and summaries are made on Link and go on.
        AiIssue.OPENAI_UNAVAILABLE -> "OpenAI can't be reached: the assistant may not answer calls for now. Transcripts and summaries carry on at home."
        // Link also says so for a worker gone with nothing queued: never claim calls are waiting.
        AiIssue.TRANSCRIPTION_STALLED -> "Transcription needs a look: the AI worker at home may be offline or falling behind."
        AiIssue.SUMMARIES_FAILING -> "Summaries are failing: transcripts come without one."
        AiIssue.BUDGET_WARNING -> budgetPercent(status, ai)?.let { "This month's estimate is at $it% of the budget." }
            ?: "This month's estimate is close to the budget."
        else -> "Link AI needs a look on the server."
    }

    /** The Link server page's row warns of these: the page's warnings, and a budget without a rate. */
    fun rowWarnings(status: AiStatus?, ai: AiSettings?): List<String> {
        val page = status?.let { warnings(it, ai) }.orEmpty()
        return if (ai != null && budgetWithoutRate(ai.budgetCents, ai.rateCentsPerMinute)) page + NO_RATE_ROW else page
    }

    /** The row's line on the Link server page: the warning count, else the estimate or the minutes. */
    fun rowLine(status: AiStatus?, ai: AiSettings?): String {
        val w = rowWarnings(status, ai)
        return when {
            w.size > 1 -> "${w.size} warnings"
            w.size == 1 -> w.single()
            status == null -> PAGE_LINE
            unpriced(ai) -> "$COST_UNKNOWN · ${duration(status.seconds)} this month"
            else -> "${usd(status.estimatedCents)} this month"
        }
    }
}

/** Searching calls by what was said (POST /v1/history/search). */
object ConversationSearchRules {
    const val MAX = 120

    /** Waits this long after the last keystroke before asking Link. */
    const val DEBOUNCE_MS = 350L

    /** The words to send: trimmed, 1 to [MAX] characters; null sends nothing. */
    fun query(typed: String): String? {
        val q = typed.trim()
        if (q.isEmpty()) return null
        if (q.codePointCount(0, q.length) > MAX) return null
        return q
    }

    fun tooLong(typed: String): Boolean = typed.trim().let { it.codePointCount(0, it.length) > MAX }

    const val SECTION = "In conversations"
    const val SEARCHING = "Searching conversations…"
    const val TOO_LONG = "Search conversations with at most 120 characters."
    const val CANT_REACH = "Can't search conversations: Link can't be reached."
    const val MORE = "More"
    const val NONE = "No conversation mentions it."
}

/**
 * The summary's actions (call back through Link, a reminder, a calendar event): what each
 * proposes, for the owner to change before anything leaves the app. Nothing is shared or dialled
 * without his tap on the confirmation.
 */
object SummaryActionRules {
    enum class Kind { REMINDER, EVENT }

    data class Draft(
        val kind: Kind,
        val title: String,
        val date: LocalDate,
        val time: LocalTime,
        /** Minutes; only an event lasts. */
        val minutes: Int,
        /** The summary goes into the notes only when the owner turns this on, for this draft alone. */
        val includeSummary: Boolean = false,
        /** What the summary said about an appointment: filled in, or what to check. */
        val found: AppointmentRules.Found = AppointmentRules.Found.None,
    ) {
        /** Never the title or a day that may come from the conversation. */
        override fun toString(): String = "Draft($kind, $minutes min, summary=$includeSummary, $found)"
    }

    const val CALL_BACK = "Call back"
    const val REMINDER = "Reminder"
    const val EVENT = "Calendar"

    // The confirmation before a call through Link: CallbackRules.title and CallbackRules.body.
    const val CALL = "Call"
    const val CANCEL = "Cancel"

    const val REMINDER_TITLE = "New reminder"
    const val EVENT_TITLE = "New calendar event"
    const val TITLE_FIELD = "Title"
    const val DATE_FIELD = "Date"
    const val TIME_FIELD = "Time"
    const val LENGTH_FIELD = "Length"
    const val INCLUDE_SUMMARY = "Add the summary to the notes"
    const val INCLUDE_SUMMARY_LINE = "Off: only the title, day and time leave Link"
    const val INCLUDE_SUMMARY_ON = "The summary goes into the notes too"

    /** Under the switch: where it goes after Choose app. */
    const val SYNC_NOTE = "The app you choose saves it and may sync it to its online account, such as Google."

    /** The line over the fields when the summary gave the day and time. */
    fun fromSummary(d: Draft): String = "From the summary: ${dateLabel(d.date)} at ${timeLabel(d.time)}. Check it."
    const val NEXT = "Choose app"
    const val TITLE_EMPTY = "Give it a title."
    const val IN_PAST = "Pick a time that hasn't passed."
    const val SKIPPED_TIME = "That time doesn't exist on this day: the clocks go forward. Pick another time."
    const val REPEATED_TIME = "That time happens twice on this day: the clocks go back. Pick another time."

    /** Lengths an event can have, in minutes. */
    val LENGTHS = listOf(15, 30, 60)

    fun lengthLabel(minutes: Int): String = if (minutes < 60) "$minutes min" else if (minutes % 60 == 0) "${minutes / 60} h" else "${minutes / 60} h ${minutes % 60} min"

    /**
     * A reminder tomorrow at 9:00, an event tomorrow at 10:00 for 30 minutes, about [who]. An event
     * takes the appointment [summary] gives in full ([AppointmentRules]); a doubt leaves the
     * proposal and says what to check. The title never takes words from the summary.
     */
    fun draft(kind: Kind, who: String, now: ZonedDateTime, summary: String? = null): Draft {
        val tomorrow = now.toLocalDate().plusDays(1)
        return when (kind) {
            Kind.REMINDER -> Draft(kind, "Follow up: $who", tomorrow, LocalTime.of(9, 0), 0)
            Kind.EVENT -> {
                val plain = Draft(kind, who, tomorrow, LocalTime.of(10, 0), 30)
                when (val found = AppointmentRules.find(summary, now)) {
                    AppointmentRules.Found.None -> plain
                    is AppointmentRules.Found.Sure ->
                        plain.copy(date = found.at.toLocalDate(), time = found.at.toLocalTime(), minutes = found.minutes ?: plain.minutes, found = found)
                    is AppointmentRules.Found.Unsure ->
                        plain.copy(date = found.date ?: plain.date, time = found.time ?: plain.time, found = found)
                }
            }
        }
    }

    sealed interface Check {
        data object Ok : Check

        data class Bad(val why: String) : Check
    }

    /**
     * A typed time the clocks skip or pass twice is refused, never moved (to 03:30) or picked (the
     * first 02:30), so [times] hands on exactly the time the owner sees.
     */
    fun check(d: Draft, now: ZonedDateTime): Check {
        if (d.title.isBlank()) return Check.Bad(TITLE_EMPTY)
        val at = LocalDateTime.of(d.date, d.time)
        return when (AppointmentRules.clockChange(at, now.zone)) {
            AppointmentRules.ClockChange.SKIPPED -> Check.Bad(SKIPPED_TIME)
            AppointmentRules.ClockChange.REPEATED -> Check.Bad(REPEATED_TIME)
            null -> if (at.atZone(now.zone).isAfter(now)) Check.Ok else Check.Bad(IN_PAST)
        }
    }

    /** The start and end in epoch milliseconds, after [check]; a reminder starts and ends at once. */
    fun times(d: Draft, zone: ZoneId): Pair<Long, Long> {
        val start = LocalDateTime.of(d.date, d.time).atZone(zone)
        return start.toInstant().toEpochMilli() to start.plusMinutes(d.minutes.toLong()).toInstant().toEpochMilli()
    }

    /** The notes: the summary only when [Draft.includeSummary]. */
    fun notes(d: Draft, summary: String?): String? = summary?.takeIf { d.includeSummary && it.isNotBlank() }

    private val DATE = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH)
    private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

    fun dateLabel(d: LocalDate): String = d.format(DATE)

    fun timeLabel(t: LocalTime): String = t.format(TIME)
}
