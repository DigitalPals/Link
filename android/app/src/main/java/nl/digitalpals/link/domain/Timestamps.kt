package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId

/**
 * The call service's timestamps, read fast. Every `created_at`, `started_at` and
 * `ended_at` is RFC 3339 in UTC (`2026-12-10T20:45:00Z`, sometimes with a fraction):
 * those are read by hand, without [Instant.parse]'s formatter machinery. Anything
 * else (an offset, a leap second, a malformed value) goes to [Instant.parse], so the
 * result is always exactly what [Instant.parse] would give, or null where it throws.
 */
object Timestamps {
    /** [Instant.parse] of [s], or null when it isn't a timestamp. */
    fun parse(s: String?): Instant? {
        if (s == null) return null
        val fast = fastEpochSecond(s)
        if (fast != NOT_FAST) return Instant.ofEpochSecond(fast, fastNanos(s).toLong())
        return try {
            Instant.parse(s)
        } catch (e: RuntimeException) {
            null
        }
    }

    /**
     * “21:04”: [at]'s hour and minute in [zone], as `DateTimeFormatter.ofPattern("HH:mm")`
     * writes them, without building a ZonedDateTime.
     */
    fun hhmm(at: Instant, zone: ZoneId): String {
        val local = at.epochSecond + zone.rules.getOffset(at).totalSeconds
        val secOfDay = Math.floorMod(local, SECONDS_PER_DAY).toInt()
        val h = secOfDay / 3600
        val m = (secOfDay / 60) % 60
        return String(charArrayOf('0' + h / 10, '0' + h % 10, ':', '0' + m / 10, '0' + m % 10))
    }

    /** The local calendar day of [at] in [zone], as an epoch day (LocalDate.toEpochDay). */
    fun epochDay(at: Instant, zone: ZoneId): Long =
        Math.floorDiv(at.epochSecond + zone.rules.getOffset(at).totalSeconds, SECONDS_PER_DAY)

    private const val SECONDS_PER_DAY = 86_400L

    /** Returned by [fastEpochSecond] when [s] isn't in the one form read by hand. */
    private const val NOT_FAST = Long.MIN_VALUE

    /**
     * Epoch seconds of `YYYY-MM-DDTHH:MM:SS[.f{1,9}]Z` with every field in range (no
     * leap second, a real calendar day), else [NOT_FAST].
     */
    private fun fastEpochSecond(s: String): Long {
        val n = s.length
        if (n < 20 || n > 30 || s[n - 1] != 'Z') return NOT_FAST
        if (s[4] != '-' || s[7] != '-' || s[10] != 'T' || s[13] != ':' || s[16] != ':') return NOT_FAST
        val year = digits(s, 0, 4)
        val month = digits(s, 5, 2)
        val day = digits(s, 8, 2)
        val hour = digits(s, 11, 2)
        val minute = digits(s, 14, 2)
        val second = digits(s, 17, 2)
        if (year < 0 || month < 1 || month > 12 || day < 1 || hour < 0 || hour > 23 ||
            minute < 0 || minute > 59 || second < 0 || second > 59
        ) {
            return NOT_FAST
        }
        if (day > monthLength(year, month)) return NOT_FAST
        if (n == 20) {
            // No fraction.
        } else {
            // ".", 1 to 9 digits, "Z".
            if (s[19] != '.' || n - 21 < 1 || n - 21 > 9) return NOT_FAST
            for (i in 20 until n - 1) if (s[i] !in '0'..'9') return NOT_FAST
        }
        return epochDayOf(year, month, day) * SECONDS_PER_DAY + hour * 3600L + minute * 60L + second
    }

    /** The fraction of a string [fastEpochSecond] accepted, in nanoseconds. */
    private fun fastNanos(s: String): Int {
        val n = s.length
        if (n == 20) return 0
        var nanos = 0
        var count = 0
        for (i in 20 until n - 1) {
            nanos = nanos * 10 + (s[i] - '0')
            count++
        }
        while (count < 9) {
            nanos *= 10
            count++
        }
        return nanos
    }

    /** The [len] ASCII digits of [s] from [at] as a number, or -1. */
    private fun digits(s: String, at: Int, len: Int): Int {
        var v = 0
        for (i in at until at + len) {
            val c = s[i]
            if (c !in '0'..'9') return -1
            v = v * 10 + (c - '0')
        }
        return v
    }

    private fun leap(year: Int): Boolean = (year % 4 == 0) && (year % 100 != 0 || year % 400 == 0)

    private fun monthLength(year: Int, month: Int): Int = when (month) {
        2 -> if (leap(year)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    /** LocalDate.of(year, month, day).toEpochDay(), as java.time computes it. */
    private fun epochDayOf(year: Int, month: Int, day: Int): Long {
        val y = year.toLong()
        val m = month.toLong()
        var total = 365 * y
        total += if (y >= 0) (y + 3) / 4 - (y + 99) / 100 + (y + 399) / 400 else -(y / -4 - y / -100 + y / -400)
        total += (367 * m - 362) / 12
        total += day - 1
        if (m > 2) {
            total--
            if (!leap(year)) total--
        }
        return total - DAYS_0000_TO_1970
    }

    private const val DAYS_0000_TO_1970 = 146_097L * 5L - (30L * 365L + 7L)
}
