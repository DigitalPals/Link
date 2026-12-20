package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The fast paths (the fold table, the number key, the outbound rules, the initials,
 * the timestamp reader) against the code they replaced, kept here as it was written:
 * every code point of the Basic Multilingual Plane, the edge cases, and many random
 * strings built from the characters that matter. The contract vectors are tested in
 * their own tests; these prove the rewrites give the same answer everywhere else too.
 * The made-up inputs never hold a real number.
 */
class FastPathParityTest {
    private val random = Random(20261211)

    // ---- the fold ---------------------------------------------------------------------

    @Test
    fun foldMatchesTheOriginalForEveryCodePoint() {
        for (cp in 0..0xFFFF) {
            if (cp in 0xD800..0xDFFF) continue
            val s = String(Character.toChars(cp))
            assertEquals("U+%04X".format(cp), Reference.fold(s), ContactSearch.fold(s))
            val word = "a${s}b"
            assertEquals("U+%04X in a word".format(cp), Reference.fold(word), ContactSearch.fold(word))
        }
        for (cp in listOf(0x10000, 0x1D400, 0x1F600, 0x10400, 0x10428, 0x1E900, 0x10FFFF)) {
            val s = "x" + String(Character.toChars(cp)) + "Y"
            assertEquals(Reference.fold(s), ContactSearch.fold(s))
        }
    }

    @Test
    fun foldAndNameMatchMatchTheOriginalOnRandomNames() {
        repeat(20_000) {
            val name = randomText(random.nextInt(14))
            val query = if (random.nextInt(3) == 0) randomText(random.nextInt(5)) else piece(name)
            assertEquals(name, Reference.fold(name), ContactSearch.fold(name))
            assertEquals("$query in $name", Reference.nameMatch(query, name), ContactSearch.nameMatch(query, name))
            assertEquals(Reference.nameMatch(query, name) != null, ContactSearch.name(query, name))
        }
    }

    @Test
    fun numberSearchMatchesTheOriginal() {
        repeat(20_000) {
            val query = randomNumberText(random.nextInt(9))
            val raw = randomNumberText(random.nextInt(16))
            val key = ContactNumber.key(raw)
            assertEquals("$query / $key", Reference.number(query, key), ContactSearch.number(query, key))
            val display = PhoneFormat.display(raw)
            assertEquals("$query / $display", Reference.numberMatch(query, display), ContactSearch.numberMatch(query, display))
            assertEquals(Reference.queryDigits(query), ContactSearch.queryDigits(query))
        }
    }

    // ---- numbers ----------------------------------------------------------------------

    @Test
    fun theNumberKeyMatchesTheOriginal() {
        val fixed = listOf(
            "", "+", "++31", "+310", "+3106", "+31061", "+310612345678", "+31 (0)6 12345678", "0031612345678", "00",
            "0", "06", "0612345678", "+123", "+1234567890123456", "+12345678901234567", "123", "12", "tel:+31612345678",
            "TEL:0612345678", "tel:", "tel", "+31612345678ext12", "+31612345678 x 12", "0612345678,1", "06-1234-5678",
            "‎+31 6 1234 5678‏", "+316 12345678", "06‑1234‑5678", "٠٦١٢٣٤٥٦٧٨", "+31𝟔12345678",
            "+31-6-12345678", "(020) 123 4567", "+0031612345678", "+4930123456", "0800 1234", "112", "1233", "#31#",
        )
        for (s in fixed) assertEquals(s, Reference.key(s), ContactNumber.key(s))
        repeat(50_000) {
            val s = randomNumberText(random.nextInt(22))
            assertEquals(s, Reference.key(s), ContactNumber.key(s))
            assertEquals(s, Reference.key(s) ?: s.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' }, ContactNumber.dialable(s))
        }
    }

    @Test
    fun outboundRulesMatchTheOriginalAndStayPutOnTheirOwnAnswers() {
        val fixed = listOf(
            "", "1", "11", "112", "911", "+31112", "0031112", "1233", "12 33", "*31#0612345678", "#31#", "06*1", "0900 1234",
            "0906123456", "0909", "09001234567", "0800 1234", "08001234567", "080012345678", "0612345678", "+31612345678",
            "0031612345678", "+32470123456", "0032470123456", "00", "001", "+", "+3", "+31", "+310612345678", "0851234567",
            "0881234567", "0871234567", "06 (1234) 56.78", "06-12345678", "+31 6 12345678", "0612345678x", "0" .repeat(40),
        )
        for (s in fixed) assertEquals(s, Reference.normalizeOutbound(s), NumberRules.normalizeOutbound(s))
        repeat(50_000) {
            val s = randomDialText(random.nextInt(18))
            val check = NumberRules.normalizeOutbound(s)
            assertEquals(s, Reference.normalizeOutbound(s), check)
            // What `callable in favouriteKeys` relies on: an allowed number normalises to itself.
            if (check is NumberCheck.Allowed) assertEquals(check, NumberRules.normalizeOutbound(check.e164))
        }
    }

    // ---- avatars ----------------------------------------------------------------------

    @Test
    fun initialsAndTintMatchTheOriginal() {
        val fixed = listOf(
            "", " ", "Anna de Vries", "Mam", "  anna  ", "élodie", "ßtraße", "ǆemal", "Ǉ", "ﬁona", "1 2 3", "!! ??", "Anna Bakker",
            "Anna Bakker", "anna\tbakker\nCees", "😀 Smile", "𐐨bc", "Ann\u000Bie", "x\u001Cy", "a\u0085b", "İstanbul",
        )
        for (s in fixed) {
            assertEquals(s, Reference.initials(s), AvatarSpec.initials(s))
            assertEquals(s, Reference.tint(s), AvatarSpec.tint(s))
        }
        repeat(20_000) {
            val s = randomText(random.nextInt(16))
            assertEquals(s, Reference.initials(s), AvatarSpec.initials(s))
            assertEquals(s, Reference.tint(s), AvatarSpec.tint(s))
        }
    }

    // ---- timestamps -------------------------------------------------------------------

    @Test
    fun timestampsMatchInstantParse() {
        val fixed = listOf(
            "2026-12-10T20:45:00Z", "2026-12-10T20:45:00.1Z", "2026-12-10T20:45:00.123456789Z", "2026-12-10T20:45:00.1234567890Z",
            "2026-12-10T20:45:00.Z", "2026-12-10T20:45:00+01:00", "2026-12-10t20:45:00z", "2026-12-10 20:45:00Z", "2026-02-29T00:00:00Z",
            "2024-02-29T00:00:00Z", "2100-02-29T00:00:00Z", "2000-02-29T23:59:59Z", "2026-12-31T23:59:60Z", "2026-13-01T00:00:00Z",
            "2026-00-10T00:00:00Z", "2026-12-32T00:00:00Z", "2026-04-31T00:00:00Z", "2026-12-10T24:00:00Z", "2026-12-10T23:60:00Z",
            "0000-01-01T00:00:00Z", "9999-12-31T23:59:59.999999999Z", "1969-12-31T23:59:59Z", "1970-01-01T00:00:00Z", "+12026-12-10T20:45:00Z",
            "2026-12-10T20:45Z", "2026-12-10T20:45:00", "", "Z", "not a time", "2026-1２-10T20:45:00Z", "2026-12-10T20:45:00.12a4Z",
        )
        for (s in fixed) assertEquals(s, runCatching { Instant.parse(s) }.getOrNull(), Timestamps.parse(s))
        assertEquals(null, Timestamps.parse(null))
        repeat(50_000) {
            val at = Instant.ofEpochSecond(random.nextLong() % 253_402_300_799L, random.nextInt(1_000_000_000).toLong())
                .let { if (it.isBefore(Instant.parse("0000-01-01T00:00:00Z"))) it.plusSeconds(253_402_300_799L) else it }
            val s = at.toString()
            assertEquals(s, Instant.parse(s), Timestamps.parse(s))
            val mangled = mangle(s)
            assertEquals(mangled, runCatching { Instant.parse(mangled) }.getOrNull(), Timestamps.parse(mangled))
        }
    }

    @Test
    fun clockTimesAndDaysMatchZonedDateTime() {
        val hhmm = DateTimeFormatter.ofPattern("HH:mm")
        val zones = listOf("Europe/Amsterdam", "UTC", "America/St_Johns", "Asia/Kathmandu", "Pacific/Chatham", "America/Los_Angeles")
            .map(ZoneId::of)
        repeat(20_000) {
            val at = Instant.ofEpochSecond(1_600_000_000L + (random.nextLong() % 900_000_000L))
            for (zone in zones) {
                val z = ZonedDateTime.ofInstant(at, zone)
                assertEquals("$at $zone", hhmm.format(z), Timestamps.hhmm(at, zone))
                assertEquals("$at $zone", z.toLocalDate().toEpochDay(), Timestamps.epochDay(at, zone))
            }
        }
    }

    // ---- random inputs ----------------------------------------------------------------

    /** Letters of many scripts, accents (precomposed and combining), ligatures, spaces of every kind, digits, marks. */
    private val textChars: List<String> = buildList {
        addAll("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".map { it.toString() })
        addAll("àÀéÉëËïÏöÖüÜçÇñÑåÅøØæÆœŒßĳĲÿŸłŁđĐþÞðıİſǅǆǈǉǋǌﬁﬂ".map { it.toString() })
        addAll(listOf("́", "̈", "̧", "ͯ", "Ͱ", "ẞ", "K", "Ω", "Σ", "ς", "σ", "Ω", "Я", "я", "ά"))
        addAll(listOf(" ", " ", " ", "\t", "\n", "\u000B", "\u000C", "\r", "\u0085", " ", " ", " ", " ", " ", " ", " ", " ", "　", "​", "\u001C"))
        addAll(listOf("-", "'", ".", "(", ")", "&", "/", "_", "@", "+", "’", "·"))
        addAll(listOf("😀", "𝐀", "𐐀", "𐐨", "中", "日", "ä", "ä"))
    }

    private fun randomText(len: Int): String = buildString { repeat(len) { append(textChars[random.nextInt(textChars.size)]) } }

    /** A part of [name] (so matches are common), or a mangled version of it. */
    private fun piece(name: String): String {
        if (name.isEmpty()) return randomText(2)
        val from = random.nextInt(name.length)
        val to = (from + 1 + random.nextInt(4)).coerceAtMost(name.length)
        val p = name.substring(from, to)
        return when (random.nextInt(4)) {
            0 -> p.uppercase(Locale.ROOT)
            1 -> " $p  "
            else -> p
        }
    }

    private val numberChars: List<String> = buildList {
        repeat(6) { addAll("0123456789".map { it.toString() }) }
        addAll(listOf("+", "+", "0", "0", " ", "-", ".", "/", "(", ")", " ", "‎", "‑", "−", "﻿", "　"))
        addAll(listOf(",", ";", "p", "P", "w", "W", "x", "X", "e", "E", "t", "T", "l", "L", "ext", "EXT", "tel:", "TEL:", "*", "#"))
        addAll(listOf("٣", "۵", "𝟔", "a", "😀"))
    }

    private fun randomNumberText(len: Int): String {
        val prefix = listOf("", "", "", "+31", "0031", "06", "+310", "00", "+", "tel:", "0800", "0900")[random.nextInt(12)]
        return prefix + buildString { repeat(len) { append(numberChars[random.nextInt(numberChars.size)]) } }
    }

    private val dialChars = listOf("0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "6", "8", " ", "-", ".", "(", ")", "+", "*", "#", "x", "/")

    private fun randomDialText(len: Int): String {
        val prefix = listOf("", "", "06", "+31", "0031", "+316", "00", "+32", "0800", "0900", "0906", "085", "088", "112", "1233", "*31#")[random.nextInt(16)]
        return prefix + buildString { repeat(len) { append(dialChars[random.nextInt(dialChars.size)]) } }
    }

    /** [s] with one character changed, dropped or doubled. */
    private fun mangle(s: String): String {
        val i = random.nextInt(s.length)
        return when (random.nextInt(3)) {
            0 -> s.substring(0, i) + "0123456789:-.TZ+x"[random.nextInt(17)] + s.substring(i + 1)
            1 -> s.removeRange(i, i + 1)
            else -> s.substring(0, i + 1) + s.substring(i)
        }
    }

    /** The code as it was before the fast paths (commit 83b1e0d), unchanged apart from naming. */
    private object Reference {
        fun fold(s: String): String = Folded.of(s).text

        fun nameMatch(query: String, name: String): IntRange? {
            val q = fold(query)
            if (q.isEmpty()) return null
            val f = Folded.of(name)
            val t = f.text
            var p = 0
            while (p <= t.length - q.length) {
                val start = p == 0 || !Character.isLetterOrDigit(t.codePointBefore(p))
                if (start && t.startsWith(q, p)) return f.origin[p] until f.originEnd[p + q.length - 1]
                p += Character.charCount(t.codePointAt(p))
            }
            return null
        }

        fun queryDigits(query: String): String? {
            var d = query.filter { it in '0'..'9' }
            if (d.startsWith("00")) d = d.substring(2)
            return d.takeIf { it.length >= 2 }
        }

        fun number(query: String, key: String?): Boolean {
            val q = queryDigits(query) ?: return false
            val k = key ?: return false
            val intl = k.removePrefix("+")
            if (intl.isEmpty() || !intl.all { it in '0'..'9' }) return false
            if (intl.contains(q)) return true
            return k.startsWith("+31") && ("0" + k.substring(3)).contains(q)
        }

        fun numberMatch(query: String, display: String): IntRange? {
            val q = queryDigits(query) ?: return null
            val idx = ArrayList<Int>()
            val digits = StringBuilder()
            display.forEachIndexed { i, c ->
                if (c in '0'..'9') {
                    digits.append(c)
                    idx += i
                }
            }
            var at = digits.indexOf(q)
            var len = q.length
            if (at < 0 && q.startsWith("31") && digits.startsWith("0")) {
                val national = "0" + q.substring(2)
                if (digits.startsWith(national)) {
                    at = 0
                    len = national.length
                }
            }
            if (at < 0 || len == 0) return null
            return idx[at]..idx[at + len - 1]
        }

        class Folded(val text: String, val origin: IntArray, val originEnd: IntArray) {
            companion object {
                fun of(s: String): Folded {
                    val out = StringBuilder()
                    val origin = ArrayList<Int>()
                    val originEnd = ArrayList<Int>()
                    var pendingSpace = false
                    var i = 0
                    while (i < s.length) {
                        val cp = s.codePointAt(i)
                        val n = Character.charCount(cp)
                        if (isSpace(cp)) {
                            if (out.isNotEmpty()) pendingSpace = true
                        } else {
                            val piece = foldCodePoint(cp)
                            if (piece.isNotEmpty()) {
                                if (pendingSpace) {
                                    out.append(' ')
                                    origin += i
                                    originEnd += i
                                    pendingSpace = false
                                }
                                for (c in piece) {
                                    out.append(c)
                                    origin += i
                                    originEnd += i + n
                                }
                            }
                        }
                        i += n
                    }
                    return Folded(out.toString(), origin.toIntArray(), originEnd.toIntArray())
                }

                private fun foldCodePoint(cp: Int): String {
                    if (cp in 0x0300..0x036F) return ""
                    val c = Character.toLowerCase(Character.toUpperCase(cp))
                    return TABLE[c] ?: String(Character.toChars(c))
                }

                private val TABLE: Map<Int, String> = buildMap {
                    listOf(
                        "àáâãäåāăą" to "a", "æ" to "ae", "çćĉċč" to "c", "ðďđ" to "d", "èéêëēĕėęě" to "e",
                        "ĝğġģ" to "g", "ĥħ" to "h", "ìíîïĩīĭį" to "i", "ĳ" to "ij", "ĵ" to "j", "ķ" to "k",
                        "ĺļľŀł" to "l", "ñńņň" to "n", "òóôõöøōŏő" to "o", "œ" to "oe", "ŕŗř" to "r",
                        "śŝşš" to "s", "ß" to "ss", "ţťŧ" to "t", "þ" to "th", "ùúûüũūŭůűų" to "u",
                        "ŵ" to "w", "ýÿŷ" to "y", "źżž" to "z",
                    ).forEach { (from, to) -> from.codePoints().forEach { put(it, to) } }
                }

                private fun isSpace(cp: Int): Boolean = when (cp) {
                    '\t'.code, '\n'.code, 0x0B, 0x0C, '\r'.code, ' '.code, 0x85, 0xA0 -> true
                    0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
                    in 0x2000..0x200A -> true
                    else -> false
                }
            }
        }

        fun key(raw: String): String? {
            var s = raw
            if (s.length >= 4 && asciiLower(s[0]) == 't' && asciiLower(s[1]) == 'e' && asciiLower(s[2]) == 'l' && s[3] == ':') {
                s = s.substring(4)
            }
            for (i in s.indices) {
                if (i + 3 <= s.length && asciiLower(s[i]) == 'e' && asciiLower(s[i + 1]) == 'x' && asciiLower(s[i + 2]) == 't') {
                    s = s.substring(0, i)
                    break
                }
                if (s[i] in ",;pPwWxX") {
                    s = s.substring(0, i)
                    break
                }
            }
            val b = StringBuilder()
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                when {
                    separator(cp) -> continue
                    cp in '0'.code..'9'.code -> b.append(cp.toChar())
                    cp == '+'.code && b.isEmpty() -> b.append('+')
                    else -> return null
                }
            }
            s = b.toString()
            if (s.startsWith("00")) s = "+" + s.substring(2)
            s = when {
                s.length >= 5 && s.startsWith("+310") -> "+31" + s.substring(4)
                s.length >= 2 && s[0] == '0' && s[1] in '1'..'9' -> "+31" + s.substring(1)
                else -> s
            }
            val digits = s.removePrefix("+")
            if (digits.length < 3 || digits.length > 15) return null
            return s
        }

        private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') c + 32 else c

        private fun separator(r: Int): Boolean = when {
            r in 0x09..0x0d || r == 0x20 || r == 0x85 || r == 0xa0 || r == 0x1680 -> true
            r in 0x2000..0x200a || r == 0x2028 || r == 0x2029 || r == 0x202f || r == 0x205f || r == 0x3000 -> true
            r in 0x200b..0x200f || r in 0x202a..0x202e || r in 0x2060..0x2069 || r == 0xfeff -> true
            r == '-'.code || r == '.'.code || r == '/'.code || r == '('.code || r == ')'.code || r in 0x2010..0x2015 -> true
            else -> false
        }

        fun normalizeOutbound(raw: String): NumberCheck {
            if (raw.isEmpty() || raw.length > 32) return NumberCheck.Refused(NumberRefusal.INVALID)
            val b = StringBuilder()
            for (c in raw) {
                when {
                    c == ' ' || c == '-' || c == '.' || c == '(' || c == ')' -> continue
                    c in '0'..'9' || c == '*' || c == '#' -> b.append(c)
                    c == '+' && b.isEmpty() -> b.append(c)
                    else -> return NumberCheck.Refused(NumberRefusal.INVALID)
                }
            }
            val s = b.toString()
            if (s.length < 2) return NumberCheck.Refused(NumberRefusal.INVALID)
            if (s in setOf("112", "911", "+31112", "0031112")) return NumberCheck.Refused(NumberRefusal.EMERGENCY)
            if (s == "1233") return NumberCheck.Allowed("1233")
            if (s[0] == '*' || s[0] == '#') return NumberCheck.Refused(NumberRefusal.NOT_ALLOWED)
            if (s.any { it == '*' || it == '#' }) return NumberCheck.Refused(NumberRefusal.INVALID)
            val national = when {
                s.startsWith("+31") -> "0" + s.substring(3)
                s.startsWith("0031") -> "0" + s.substring(4)
                s.startsWith("+") || (s.startsWith("00") && s.length > 2) -> return NumberCheck.Refused(NumberRefusal.INTERNATIONAL)
                else -> s
            }
            if (national.length >= 5 && national.startsWith("090") && national[3] in "069") return NumberCheck.Refused(NumberRefusal.PREMIUM)
            if (allowedNational(national)) return NumberCheck.Allowed("+31" + national.substring(1))
            if (national != s) return NumberCheck.Refused(NumberRefusal.INTERNATIONAL)
            return NumberCheck.Refused(NumberRefusal.NOT_ALLOWED)
        }

        private fun allowedNational(n: String): Boolean {
            if (n.isEmpty() || n[0] != '0' || !n.all { it in '0'..'9' }) return false
            if (n.startsWith("0800")) return n.length in 8..11
            if (n.length != 10) return false
            if (n[1] in '1'..'7') return true
            return n[1] == '8' && (n[2] == '5' || n[2] == '8')
        }

        fun initials(name: String): String? {
            val firsts = name.trim().split(Regex("\\s+")).mapNotNull { word ->
                var i = 0
                var found: String? = null
                while (i < word.length) {
                    val cp = word.codePointAt(i)
                    if (Character.isLetterOrDigit(cp)) {
                        found = String(Character.toChars(cp)).uppercase(Locale.ROOT)
                        break
                    }
                    i += Character.charCount(cp)
                }
                found
            }
            if (firsts.isEmpty()) return null
            return if (firsts.size == 1) firsts[0] else firsts.first() + firsts.last()
        }

        fun tint(name: String): Int {
            val t = name.trim()
            var sum = 0L
            var i = 0
            while (i < t.length) {
                val cp = t.codePointAt(i)
                sum += cp
                i += Character.charCount(cp)
            }
            return (sum % 5).toInt()
        }
    }
}
