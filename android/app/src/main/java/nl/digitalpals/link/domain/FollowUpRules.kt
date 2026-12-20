package nl.digitalpals.link.domain

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.HistoryEntry

/**
 * The call back a call suggests (contract 4.16, “For a callback suggestion”), the same on both
 * phones (server/callsvc/contract/testdata/ai_follow_up.json): the number the caller left in the
 * assistant's message when Link may call it, else the number the call came from when it was
 * shown and Link may call it, else none. Both go through the outbound number rules
 * ([NumberRules.normalizeOutbound]); a number is never read out of free text such as the
 * summary or the message's reason, and a withheld caller has none.
 */
object CallbackRules {
    enum class Source(val wire: String) {
        /** The assistant's message: the number the caller gave it. */
        MESSAGE("message"),

        /** The number the call came from, as the caller's line showed it. */
        CALLER("caller"),
    }

    /** [number] is canonical (`+31…`, or `1233`), as Link places it. */
    data class Callback(val number: String, val source: Source) {
        /** Never the number. */
        override fun toString(): String = "Callback($source)"
    }

    /** The message's number first, then the shown caller's; null when Link may call neither. */
    fun choose(message: String?, caller: String?): Callback? {
        allowed(message)?.let { return Callback(it, Source.MESSAGE) }
        allowed(caller)?.let { return Callback(it, Source.CALLER) }
        return null
    }

    /** For a call's history entry: a message's call-back number, and the caller only when shown. */
    fun forEntry(e: HistoryEntry): Callback? = choose(
        e.assistant?.takeIf { it.outcome == AssistantOutcome.MESSAGE }?.message?.callbackNumber,
        e.remote.shownNumber,
    )

    /** Why Link won't call the number the message gives; null when it may, or there is none. */
    fun refusal(message: String?): String? {
        val r = message?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return (NumberRules.normalizeOutbound(r) as? NumberCheck.Refused)?.reason?.message
    }

    private fun allowed(raw: String?): String? {
        val r = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return (NumberRules.normalizeOutbound(r) as? NumberCheck.Allowed)?.e164
    }

    // ---- words ----------------------------------------------------------------------------------

    /**
     * The confirmation's title: the contact's name only when that exact number is theirs (from the
     * phone's own contacts, [name]), else the number itself, so a number the caller left is never
     * shown as someone else's.
     */
    fun title(name: String?, display: String): String = "Call ${name ?: display}?"

    /** Where the number came from, said before Call. */
    fun sourceLine(source: Source): String = when (source) {
        Source.MESSAGE -> "the number the caller left with the assistant"
        Source.CALLER -> "the number this call came from"
    }

    /** “06 1234 5678 is the number this call came from. Link calls it from your mobile number.” */
    fun body(display: String, source: Source): String = "$display is ${sourceLine(source)}. Link calls it from your mobile number."

    /**
     * The message gave a number ([message]) but Call back calls the shown caller's: Link won't
     * call the message's. Its button then says so ([fallbackAction], [FALLBACK_NOTE]).
     */
    fun fallsBack(message: String?, callBack: Callback?): Boolean = !message.isNullOrBlank() && callBack?.source == Source.CALLER

    /** The message's Call back when it falls back: “Call 06 1234 5678 instead”. */
    fun fallbackAction(display: String): String = "Call $display instead"

    /** Beside that button. */
    const val FALLBACK_NOTE = "The number this call came from, not the one in the message."
}

/**
 * Appointment dates in a call's summary (Link AI's Calendar; examples shared with the iPhone in
 * server/callsvc/contract/testdata/ai_follow_up.json). Only a date written out in full, Dutch or
 * English (“18 maart 2030”, “March 18, 2030”, “2030-03-18”, or day-month-year when it can be
 * read one way only), with a local time (“om 14:30”, “14.30 uur”, “2:30 pm”, “3 uur 's middags”)
 * is filled in. An hour alone from 1 to 12, or 1 to 7 with minutes, needs am/pm or a part of the
 * day, as on the iPhone (ios/LinkKit/…/FollowUpDates.swift); “03:00” is the 24-hour clock. At
 * night (“11 uur 's nachts”, “at 11:00 at night”) an hour from 1 to 12 is never guessed either,
 * nor is 12 in the evening (“12 uur 's avonds”: noon or midnight). A part of the day just before
 * the time counts when none follows it (“'s avonds om 8 uur” is 20:00).
 * Anything else that looks like a date is never guessed: a tentative, cancelled or put-off,
 * negated, conflicting, impossible, past or incomplete date or time, or one the clocks skip or
 * pass twice, leaves the proposal as it was and says what to check. Pure; the summary passes
 * through and is never logged.
 */
object AppointmentRules {
    /** What to check, said in the confirmation. */
    enum class Doubt(val text: String) {
        TENTATIVE("The summary isn't sure of the day or time. Check them."),
        CANCELLED("The summary says it was cancelled or put off. Check before you add it."),
        NEGATED("The summary says there's no appointment. Check before you add it."),
        CONFLICTING("The summary mentions more than one day or time. Pick the right one."),
        INVALID("The day or time in the summary doesn't exist. Check them."),
        AMBIGUOUS_DATE("The summary's date can be read two ways. Check the day."),
        INCOMPLETE("The summary doesn't give a full date. Check the day."),
        PAST("The day in the summary has passed. Check it."),
        NO_TIME("The summary gives no time. Check it."),
        AMBIGUOUS_TIME("The summary's time could be morning or evening. Check it."),
        SKIPPED_TIME("The summary's time doesn't exist that night: the clocks go forward. Check it."),
        REPEATED_TIME("The summary's time happens twice that night: the clocks go back. Check it."),
        LENGTH("The summary's end time doesn't match a length here. Check it."),
    }

    sealed interface Found {
        /** Nothing that looks like a date or time. */
        data object None : Found

        /** One date and time, explicit and still to come; [minutes] when the summary gives a matching end. */
        data class Sure(val at: LocalDateTime, val minutes: Int? = null) : Found {
            override fun toString(): String = "Sure"
        }

        /**
         * Something that looks like a date, but not one to fill in. [date] and [time] only where
         * the doubt is about another detail (no time, a 12-hour time, an end time).
         */
        data class Unsure(val doubt: Doubt, val date: LocalDate? = null, val time: LocalTime? = null) : Found {
            override fun toString(): String = "Unsure($doubt)"
        }
    }

    fun find(summary: String?, now: ZonedDateTime): Found {
        val text = summary?.replace('\u00A0', ' ')?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return Found.None
        val scan = Scan(text)
        val dated = scan.dates.isNotEmpty() || scan.invalidDate || scan.ambiguousDate || scan.yearless.isNotEmpty() || scan.relative
        val timed = scan.times.isNotEmpty() || scan.invalidTime
        if (!dated && !timed) return Found.None
        if (CANCEL.containsMatchIn(text)) return Found.Unsure(Doubt.CANCELLED)
        if ('?' in text || TENTATIVE.containsMatchIn(text)) return Found.Unsure(Doubt.TENTATIVE)
        if (NEGATED.containsMatchIn(text)) return Found.Unsure(Doubt.NEGATED)
        if (scan.invalidDate || scan.invalidTime) return Found.Unsure(Doubt.INVALID)
        val dates = scan.dates.distinct()
        // A day and month without a year that repeat an explicit date are the same date.
        val otherDays = scan.yearless.filter { (d, m) -> dates.none { it.dayOfMonth == d && it.monthValue == m } }
        val times = scan.times.map { it.start }.distinct()
        // “18 maart 2030 … of morgen”: an explicit date beside a weekday or day of its own is two days.
        val otherDay = otherDays.isNotEmpty() || scan.looseWeekday || scan.relativeDay
        if (dates.size > 1 || times.size > 1 || scan.weekdayMismatch || (dates.isNotEmpty() && otherDay)) {
            return Found.Unsure(Doubt.CONFLICTING)
        }
        if (scan.times.any { it.end != null && !it.end.isAfter(it.start) }) return Found.Unsure(Doubt.CONFLICTING)
        if (scan.ambiguousDate) return Found.Unsure(Doubt.AMBIGUOUS_DATE)
        val date = dates.singleOrNull() ?: return Found.Unsure(Doubt.INCOMPLETE)
        val time = scan.times.firstOrNull()
        if (time == null) return if (date.isBefore(now.toLocalDate())) Found.Unsure(Doubt.PAST) else Found.Unsure(Doubt.NO_TIME, date)
        val at = LocalDateTime.of(date, time.start)
        // atZone moves a skipped time later and picks the first of a repeated one: both are refused below.
        if (!at.atZone(now.zone).isAfter(now)) return Found.Unsure(Doubt.PAST)
        if (time.twelveHour) return Found.Unsure(Doubt.AMBIGUOUS_TIME, date)
        // A time the clocks skip or pass twice that night has no one moment: never moved or picked.
        clockChange(at, now.zone)?.let { return Found.Unsure(it.doubt, date) }
        time.end?.let { end -> clockChange(LocalDateTime.of(date, end), now.zone)?.let { return Found.Unsure(it.doubt, date, time.start) } }
        val minutes = time.end?.let { java.time.Duration.between(time.start, it).toMinutes().toInt() }
        if (minutes != null && minutes !in SummaryActionRules.LENGTHS) return Found.Unsure(Doubt.LENGTH, date, time.start)
        return Found.Sure(at, minutes)
    }

    /** A local time the clocks change over: skipped when they go forward, passed twice when they go back. */
    enum class ClockChange(val doubt: Doubt) {
        SKIPPED(Doubt.SKIPPED_TIME),
        REPEATED(Doubt.REPEATED_TIME),
    }

    /** Whether the clocks change over [at] in [zone]; null when it happens exactly once. */
    fun clockChange(at: LocalDateTime, zone: ZoneId): ClockChange? = when (zone.rules.getValidOffsets(at).size) {
        1 -> null
        0 -> ClockChange.SKIPPED
        else -> ClockChange.REPEATED
    }

    // ---- reading ----------------------------------------------------------------------------------

    private class Time(val start: LocalTime, val end: LocalTime? = null, val twelveHour: Boolean = false)

    /** Every date and time [text] (lower case) mentions, and what is wrong with them. */
    private class Scan(text: String) {
        val dates = mutableListOf<LocalDate>()
        val yearless = mutableListOf<Pair<Int, Int>>()
        var invalidDate = false
        var ambiguousDate = false
        var weekdayMismatch = false
        val relative: Boolean = RELATIVE.containsMatchIn(text)

        /** “morgen”, “today”: a day of its own. */
        val relativeDay: Boolean = OTHER_DAY.containsMatchIn(text)

        /** A weekday that isn't written just before a date (“of dinsdag”). */
        var looseWeekday = false
        val times = mutableListOf<Time>()
        var invalidTime = false

        init {
            val taken = mutableListOf<IntRange>()
            fun free(r: IntRange) = taken.none { it.first <= r.last && r.first <= it.last }
            // Weekdays written just before a date (“maandag 18 maart”) belong to it.
            val named = mutableListOf<IntRange>()
            fun weekdayBefore(at: Int): MatchResult? = WEEKDAY_BEFORE.find(text.substring(0, at))?.also { named += it.range }
            fun date(y: Int, m: Int, d: Int, at: Int) {
                val day = try {
                    LocalDate.of(y, m, d)
                } catch (_: DateTimeException) {
                    invalidDate = true
                    return
                }
                // “dinsdag 18 maart 2030” when the 18th is a Monday: two different days.
                weekdayBefore(at)?.let { w ->
                    if (WEEKDAYS[w.groupValues[1]] != day.dayOfWeek.value) weekdayMismatch = true
                }
                dates += day
            }
            for (m in DAY_MONTH_YEAR.findAll(text)) {
                taken += m.range
                date(m.groupValues[3].toInt(), MONTHS.getValue(m.groupValues[2]), m.groupValues[1].toInt(), m.range.first)
            }
            for (m in MONTH_DAY_YEAR.findAll(text)) {
                if (!free(m.range)) continue
                taken += m.range
                date(m.groupValues[3].toInt(), MONTHS.getValue(m.groupValues[1]), m.groupValues[2].toInt(), m.range.first)
            }
            for (m in ISO.findAll(text)) {
                if (!free(m.range)) continue
                taken += m.range
                date(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.range.first)
            }
            for (m in NUMERIC.findAll(text)) {
                if (!free(m.range)) continue
                taken += m.range
                val a = m.groupValues[1].toInt()
                val b = m.groupValues[2].toInt()
                val y = m.groupValues[3].toInt()
                when {
                    // Day-month (Dutch) or month-day (US): only one reading may exist.
                    a == b || (a > 12 && b <= 12) -> date(y, b, a, m.range.first)
                    b > 12 && a <= 12 -> date(y, a, b, m.range.first)
                    a > 12 -> invalidDate = true
                    else -> ambiguousDate = true
                }
            }
            for (m in DAY_MONTH.findAll(text)) {
                if (!free(m.range)) continue
                weekdayBefore(m.range.first)
                yearless += m.groupValues[1].toInt() to MONTHS.getValue(m.groupValues[2])
            }
            for (m in MONTH_DAY.findAll(text)) {
                if (!free(m.range)) continue
                weekdayBefore(m.range.first)
                yearless += m.groupValues[2].toInt() to MONTHS.getValue(m.groupValues[1])
            }
            looseWeekday = WEEKDAY_WORD.findAll(text).any { w -> named.none { w.range.first >= it.first && w.range.last <= it.last } }

            // Times: 2:30 pm first, then 14:30 (14.30 only after om/at or before uur), then 14 uur.
            // Each: the whole match, where its hour starts, the time (null: no such time), 12-hour.
            class Seen(val range: IntRange, val hour: Int, val time: LocalTime?, val twelveHour: Boolean = false)
            val found = mutableListOf<Seen>()
            // “3 uur 's middags”, “2:30 in the afternoon”: the part of the day after a time.
            // Its word, and the last index it takes.
            fun daypart(after: Int): Pair<String, Int>? =
                DAYPART.find(text.substring(after))?.let { d -> d.groupValues[1] to after + d.range.last }
            // “11 uur 's nachts”, “11:00 at night”: the night after a time, and the last index it takes.
            fun night(after: Int): Int? = NIGHT.find(text.substring(after))?.let { after + it.range.last }
            // “'s avonds om 8 uur”, “in the evening at 8:00”, “'s nachts om 11 uur”: the part of
            // the day or the night just before a time's hour (and its om or at); “nacht” for any night.
            fun before(hourAt: Int): String? = BEFORE.find(text.substring(0, hourAt))?.groupValues?.get(1)
                ?.let { if (it in DAYPARTS) it else "nacht" }
            // A time on the 24-hour clock, or 1 to 12 with its part of the day; null: no such time.
            // Without minutes, even “8 uur” could be morning or evening. At
            // night, so could any hour from 1 to 12 (“11 uur 's nachts”: 11:00 or 23:00; “12 uur
            // 's nachts”: noon, or the midnight before or after that day); a leading zero, 0 and
            // 13 and later stay the 24-hour clock. So could 12 in the evening (noon or midnight).
            // A part of the day before the time counts only when none follows it, and then not
            // for 0 or 13 and later (“'s avonds om 20:00” is the 24-hour clock).
            fun seen(range: IntRange, hourAt: Int, raw: String, min: Int, bareHour: Boolean = false): Seen {
                val h = raw.toInt()
                val after = daypart(range.last + 1)
                val afterNight = if (after == null) night(range.last + 1) else null
                val whole = range.first..(after?.second ?: afterNight ?: range.last)
                taken += whole
                if (min !in 0..59) return Seen(whole, hourAt, null)
                val lead = if (after == null && afterNight == null) before(hourAt) else null
                val part = after?.first ?: lead?.takeIf { it in DAYPARTS && h in 1..12 }
                if (part != null) {
                    val t = if (h in 1..12) LocalTime.of(h % 12 + if (part in AFTERNOON) 12 else 0, min) else null
                    return Seen(whole, hourAt, t, twelveHour = t != null && h == 12 && part in UNCLEAR_TWELVE)
                }
                val night = afterNight != null || lead == "nacht"
                val t = if (h in 0..23) LocalTime.of(h, min) else null
                val twelveHour = (raw.length == 1 && h in 1..7) || ((night || bareHour) && h in 1..12 && !raw.startsWith("0"))
                return Seen(whole, hourAt, t, twelveHour = t != null && twelveHour)
            }
            for (m in AM_PM.findAll(text)) {
                if (!free(m.range)) continue
                taken += m.range
                val h = m.groupValues[1].toInt()
                val min = m.groupValues[2].ifEmpty { "0" }.toInt()
                val pm = m.groupValues[3] == "p"
                val t = if (h in 1..12 && min in 0..59) LocalTime.of(h % 12 + if (pm) 12 else 0, min) else null
                found += Seen(m.range, m.groups[1]!!.range.first, t)
            }
            for (m in CLOCK.findAll(text)) {
                if (!free(m.range)) continue
                if (m.groupValues[3] == "." && m.groupValues[1].isEmpty() && m.groupValues[5].isEmpty()) continue
                // “at 2:30”, “om 2:30 uur”: morning or afternoon, unless a part of the day follows.
                found += seen(m.range, m.groups[2]!!.range.first, m.groupValues[2], m.groupValues[4].toInt())
            }
            for (m in HOUR_UUR.findAll(text)) {
                if (!free(m.range)) continue
                // “om 3 uur”: the same; “om 3 uur 's middags” is 15:00.
                found += seen(m.range, m.range.first, m.groupValues[1], 0, bareHour = true)
            }
            found.sortBy { it.hour }
            if (found.any { it.time == null }) invalidTime = true
            val ok = found.filter { it.time != null }
            var i = 0
            while (i < ok.size) {
                val cur = ok[i]
                val next = ok.getOrNull(i + 1)
                // “van 14:30 tot 15:00”, “14:30–15:00”: a start and its end.
                if (next != null && next.hour > cur.range.last &&
                    RANGE.matches(text.substring(cur.range.last + 1, next.hour))
                ) {
                    // An end that could be morning or evening makes the range so too.
                    times += Time(cur.time!!, next.time, cur.twelveHour || next.twelveHour)
                    i += 2
                } else {
                    times += Time(cur.time!!, null, cur.twelveHour)
                    i += 1
                }
            }
        }
    }

    private val MONTHS: Map<String, Int> = mapOf(
        "januari" to 1, "january" to 1, "jan" to 1,
        "februari" to 2, "february" to 2, "feb" to 2,
        "maart" to 3, "march" to 3, "mrt" to 3, "mar" to 3,
        "april" to 4, "apr" to 4,
        "mei" to 5, "may" to 5,
        "juni" to 6, "june" to 6, "jun" to 6,
        "juli" to 7, "july" to 7, "jul" to 7,
        "augustus" to 8, "august" to 8, "aug" to 8,
        "september" to 9, "sept" to 9, "sep" to 9,
        "oktober" to 10, "october" to 10, "okt" to 10, "oct" to 10,
        "november" to 11, "nov" to 11,
        "december" to 12, "dec" to 12,
    )

    private val WEEKDAYS: Map<String, Int> = mapOf(
        "maandag" to 1, "monday" to 1, "dinsdag" to 2, "tuesday" to 2, "woensdag" to 3, "wednesday" to 3,
        "donderdag" to 4, "thursday" to 4, "vrijdag" to 5, "friday" to 5, "zaterdag" to 6, "saturday" to 6,
        "zondag" to 7, "sunday" to 7,
    )

    private val MONTH = MONTHS.keys.sortedByDescending { it.length }.joinToString("|")
    private val WEEKDAY = WEEKDAYS.keys.joinToString("|")
    private const val ORDINAL = "(?:st|nd|rd|th|e|ste|de)?"

    private val DAY_MONTH_YEAR = Regex("""(?<!\d)(\d{1,2})$ORDINAL\s+(?:of\s+)?($MONTH)\.?,?\s+(\d{4})(?!\d)""")
    private val MONTH_DAY_YEAR = Regex("""\b($MONTH)\.?\s+(\d{1,2})$ORDINAL,?\s+(\d{4})(?!\d)""")
    private val ISO = Regex("""(?<!\d)(\d{4})-(\d{2})-(\d{2})(?!\d)""")
    private val NUMERIC = Regex("""(?<![\d.:])(\d{1,2})[-/.](\d{1,2})[-/.](\d{4})(?!\d)""")
    private val DAY_MONTH = Regex("""(?<!\d)(\d{1,2})$ORDINAL\s+(?:of\s+)?($MONTH)\b""")
    private val MONTH_DAY = Regex("""\b($MONTH)\.?\s+(\d{1,2})$ORDINAL(?![\d:]|\.\d)""")
    private val WEEKDAY_BEFORE = Regex("""\b($WEEKDAY),?\s+(?:de\s+|the\s+)?$""")
    private val WEEKDAY_WORD = Regex("""\b(?:$WEEKDAY)\b""")

    private val AM_PM = Regex("""(?<![\d:.])(\d{1,2})(?:[:.](\d{2}))?\s*([ap])\.?\s?m\.?(?![a-z])""")
    /** Groups: 1 the word before it (om, at, …), 2 the hour, 3 the separator, 4 the minutes, 5 uur after it. */
    private val CLOCK = Regex("""(\b(?:om|at|vanaf|from|van|tot|to|until|till|rond)\s+)?(?<![\d:.])(\d{1,2})([:.])(\d{2})(?![\d:]|\.\d)(?!\s*(?:euro|eur|dollars?|usd)\b)(\s*(?:uur|u|h)\b)?""")
    private val HOUR_UUR = Regex("""(?<![\d:.])(\d{1,2})\s*uur\b""")

    /**
     * The part of the day right after a time, read as the iPhone reads it: any apostrophes, then
     * “s”, “in” or “the”, then the word (“'s middags”, “s avonds”, “in the morning”, “pm”).
     */
    private val DAYPART = Regex("""^\s*(?:['’]\s*)*(?:(?:s|in|the|in\s+de)\s+)*(middags?|avonds|avond|afternoon|evening|ochtends?|morgens|morning|pm|am|p\.m\.?|a\.m\.?)(?![a-z])""")
    private val AFTERNOON = setOf("middags", "middag", "avonds", "avond", "afternoon", "evening", "pm", "p.m", "p.m.")

    /** Only explicit am/pm or a midday phrase settles 12. */
    private val UNCLEAR_TWELVE = setOf("avonds", "avond", "evening", "ochtends", "ochtend", "morgens", "morning")

    /** The parts of the day a time can follow, in words (“'s avonds om 8 uur”); am and pm come after it. */
    private val DAYPARTS = setOf("middags", "middag", "avonds", "avond", "afternoon", "evening", "ochtends", "ochtend", "morgens", "morning")

    /** The night right after a time, as the iPhone reads it: “'s nachts”, “in de nacht”, “at night”, “in the night”. */
    private val NIGHT = Regex("""^\s*(?:['’]\s*)*(?:(?:s\s+)?nachts|in\s+de\s+nacht|at\s+night|in\s+the\s+night)(?![a-z])""")

    /**
     * The part of the day or the night right before a time's hour, with om, at, vanaf, from or
     * van between: “'s avonds om 8 uur”, “in the evening at 8:00”, “'s nachts om 11 uur”.
     */
    private val BEFORE = Regex("""(?<![a-z])(middags?|avonds|avond|afternoon|evening|ochtends?|morgens|morning|nachts|in\s+de\s+nacht|at\s+night|in\s+the\s+night)\s+(?:(?:om|at|vanaf|from|van)\s+)?$""")
    private val RANGE = Regex("""\s*(?:-|–|—|tot|to|until|till|t/m)\s*""")

    private val RELATIVE = Regex("""\b(?:morgen|overmorgen|volgende week|tomorrow|next week|$WEEKDAY)\b""")
    private val OTHER_DAY = Regex("""\b(?:morgen|overmorgen|vandaag|vanavond|vannacht|volgende week|tomorrow|today|tonight|next week)\b""")

    /** “Geen afspraak op …”, “No appointment on …”, “De afspraak is niet …”. */
    private val NEGATED = Regex(
        """\b(?:geen|no|not\s+an?|never\s+an?|zonder|without)\s+(?:\w+\s+){0,2}(?:afspraak|afspraken|appointments?|meetings?)\b|\b(?:afspraak|appointment|meeting)\s+(?:\w+\s+){0,2}(?:niet|not|isn['’]t|wasn['’]t|won['’]t)\b""",
    )
    private val CANCEL = Regex(
        """\b(?:geannuleerd|annuleert|annuleren|annulering|afgezegd|zegt\s+(?:\w+\s+){0,8}af|afzeggen|gaat niet door|afgelast|vervalt|uitgesteld|cancel+ed|cancels?|cancell?ation|called off|call off|postponed)\b""",
    )
    private val TENTATIVE = Regex(
        """\b(?:misschien|(?<!snel )(?<!spoedig )(?<!vlug )mogelijk|waarschijnlijk|eventueel|ongeveer|rond|omstreeks|voorlopig|onder voorbehoud|niet zeker|onzeker|nog bevestig\w*|bevestigt nog|wordt nog bevestigd|of later|of eerder|maybe|perhaps|possibly|probably|tentative\w*|around|approximately|roughly|to be confirmed|tbc|not sure|unsure|unconfirmed|not confirmed)\b""",
    )
}
