package nl.digitalpals.link.domain

/**
 * Search by name and by number: a port of contract.SearchName and
 * contract.SearchNumber (server/callsvc/contract), tested against
 * server/callsvc/contract/testdata/contact_search.json, so both apps find the
 * same people for the same query.
 *
 * - A name matches when the folded query (case and accents off, ligatures
 *   split, spaces trimmed and collapsed) is a prefix of the folded name at a word start: position 0,
 *   or after a character that is not a letter or digit. An empty query matches
 *   nothing.
 * - A number matches on the query's digits (a leading `00` dropped; fewer than
 *   two digits match nothing) as a substring of the contact key's digits, or for
 *   `+31…` of its national form `0…`.
 *
 * A [Query] holds a query folded once, for searching many names and numbers with it.
 */
object ContactSearch {
    /** Lower case, accents off, spaces trimmed and collapsed: how names and queries compare. */
    fun fold(s: String): String = Folded.text(s)

    /** SearchName. */
    fun name(query: String, name: String): Boolean {
        val q = Folded.text(query)
        return q.isNotEmpty() && Folded.matchStart(Folded.text(name), q) >= 0
    }

    /** Where [query] matches in [name], in [name]'s own character indices (for bold), or null. */
    fun nameMatch(query: String, name: String): IntRange? = Query(query).nameMatch(name)

    /** The digits a number query searches for, or null when it has fewer than two. */
    fun queryDigits(query: String): String? {
        var count = 0
        for (c in query) if (c in '0'..'9') count++
        if (count < 2) return null
        val out = CharArray(count)
        var i = 0
        for (c in query) if (c in '0'..'9') out[i++] = c
        val from = if (count >= 2 && out[0] == '0' && out[1] == '0') 2 else 0
        return if (count - from < 2) null else String(out, from, count - from)
    }

    /** SearchNumber: [key] is the contact number key ([ContactNumber.key]) of the number searched. */
    fun number(query: String, key: String?): Boolean = numberDigits(queryDigits(query), key)

    /**
     * Where [query]'s digits fall in [display] (a number as Link writes it, “06 1234 5678”),
     * for bold; a query typed as `+31…` or `0031…` is read as `0…`.
     */
    fun numberMatch(query: String, display: String): IntRange? = numberMatchDigits(queryDigits(query), display)

    /** [numberMatch] with the query's digits already taken ([queryDigits]). */
    internal fun numberMatchDigits(q: String?, display: String): IntRange? {
        if (q == null) return null
        // The display's digits, and where each sits in it.
        var count = 0
        for (c in display) if (c in '0'..'9') count++
        if (count == 0) return null
        val digits = CharArray(count)
        val idx = IntArray(count)
        var k = 0
        for (i in display.indices) {
            val c = display[i]
            if (c in '0'..'9') {
                digits[k] = c
                idx[k] = i
                k++
            }
        }
        var at = indexOf(digits, count, q, 0, q.length)
        var len = q.length
        if (at < 0 && q.startsWith("31") && digits[0] == '0') {
            // "0" + q.substring(2) as a prefix of the digits.
            val nationalLen = 1 + q.length - 2
            if (nationalLen <= count && regionEquals(digits, 1, q, 2, q.length - 2)) {
                at = 0
                len = nationalLen
            }
        }
        if (at < 0 || len == 0) return null
        return idx[at]..idx[at + len - 1]
    }

    private fun indexOf(hay: CharArray, hayLen: Int, needle: String, from: Int, len: Int): Int {
        if (len == 0) return 0
        val last = hayLen - len
        var i = 0
        while (i <= last) {
            if (hay[i] == needle[from] && regionEquals(hay, i, needle, from, len)) return i
            i++
        }
        return -1
    }

    private fun regionEquals(a: CharArray, at: Int, b: String, from: Int, len: Int): Boolean {
        for (j in 0 until len) if (a[at + j] != b[from + j]) return false
        return true
    }

    /**
     * A search query taken apart once: [folded] for names (empty: no name matches) and
     * [digits] for numbers (null: no number matches), so a search over hundreds of
     * names and numbers folds it only once.
     */
    class Query(val raw: String) {
        val folded: String = Folded.text(raw)
        val digits: String? = queryDigits(raw)

        /** SearchName on a name that isn't folded yet. */
        fun name(name: String): Boolean {
            if (folded.isEmpty()) return false
            return Folded.matchStart(Folded.text(name), folded) >= 0
        }

        /** Where this matches in [name] (its own indices), or null. */
        fun nameMatch(name: String): IntRange? {
            if (folded.isEmpty()) return null
            return Folded.of(name).match(folded)
        }

        /** SearchNumber on a contact number key. */
        fun number(key: String?): Boolean = numberDigits(digits, key)

        /** [numberMatch] for this query. */
        fun numberMatch(display: String): IntRange? = numberMatchDigits(digits, display)

        override fun toString(): String = "Query(…)"
    }

    /** SearchNumber with the query's digits [q] already taken. */
    internal fun numberDigits(q: String?, key: String?): Boolean {
        if (q == null || key == null) return false
        val from = if (key.startsWith('+')) 1 else 0
        if (key.length == from) return false
        for (i in from until key.length) if (key[i] !in '0'..'9') return false
        if (containsAt(key, from, q)) return true
        // +31…: its national form "0" + key.substring(3).
        return key.startsWith("+31") && nationalContains(key, q)
    }

    /** [s] from [from] on contains [q]. */
    private fun containsAt(s: String, from: Int, q: String): Boolean {
        val i = s.indexOf(q, from)
        return i >= 0
    }

    /** ("0" + key.substring(3)).contains(q), without building the string. */
    private fun nationalContains(key: String, q: String): Boolean {
        // Matches that start at the leading "0": q starts with '0' and the rest follows at index 3.
        if (q[0] == '0' && key.regionMatches(3, q, 1, q.length - 1)) return true
        // Matches inside key.substring(3).
        return key.indexOf(q, 3) >= 0
    }

    /**
     * A folded string and, for each of its characters, where it came from in the
     * original ([origin], [originEnd]), with its word starts ([starts], ascending).
     */
    internal class Folded(val text: String, val origin: IntArray, val originEnd: IntArray) {
        /** Word starts: 0, or after a code point that is not a letter or digit. */
        val starts: IntArray = wordStarts(text)

        /** Where folded [q] matches at a word start, in the original's indices, or null. */
        fun match(q: String): IntRange? {
            val p = matchIn(text, starts, 0, starts.size, q)
            if (p < 0) return null
            return origin[p] until originEnd[p + q.length - 1]
        }

        companion object {
            fun of(s: String): Folded {
                val out = StringBuilder(s.length)
                var origin = IntArray(s.length + 4)
                var originEnd = IntArray(s.length + 4)
                var count = 0
                var pendingSpace = false
                var i = 0
                while (i < s.length) {
                    val cp = s.codePointAt(i)
                    val n = Character.charCount(cp)
                    if (isSpace(cp)) {
                        // Collapsed into one space, and only between words (trimmed).
                        if (out.isNotEmpty()) pendingSpace = true
                    } else if (!isCombining(cp)) {
                        // Every other code point folds to at least one char.
                        if (count + 4 > origin.size) {
                            origin = origin.copyOf(origin.size * 2 + 4)
                            originEnd = originEnd.copyOf(originEnd.size * 2 + 4)
                        }
                        if (pendingSpace) {
                            out.append(' ')
                            origin[count] = i
                            originEnd[count] = i
                            count++
                            pendingSpace = false
                        }
                        val before = out.length
                        foldInto(cp, out)
                        for (k in before until out.length) {
                            origin[count] = i
                            originEnd[count] = i + n
                            count++
                        }
                    }
                    i += n
                }
                return Folded(
                    out.toString(),
                    if (origin.size == count) origin else origin.copyOf(count),
                    if (originEnd.size == count) originEnd else originEnd.copyOf(count),
                )
            }

            /** The folded text only ([of]'s text, without the index maps). */
            fun text(s: String): String {
                // Most names and queries are plain lower-case ASCII words with single spaces: nothing changes.
                if (isFoldedAscii(s)) return s
                val out = StringBuilder(s.length)
                var pendingSpace = false
                var i = 0
                while (i < s.length) {
                    val cp = s.codePointAt(i)
                    if (isSpace(cp)) {
                        if (out.isNotEmpty()) pendingSpace = true
                    } else if (!isCombining(cp)) {
                        if (pendingSpace) {
                            out.append(' ')
                            pendingSpace = false
                        }
                        foldInto(cp, out)
                    }
                    i += Character.charCount(cp)
                }
                return out.toString()
            }

            /** [s] is already its own fold: ASCII without upper case or control characters, single inner spaces. */
            private fun isFoldedAscii(s: String): Boolean {
                if (s.isEmpty()) return true
                if (s[0] == ' ' || s[s.length - 1] == ' ') return false
                var prevSpace = false
                for (c in s) {
                    if (c.code >= 0x80 || c.code < 0x20 || c.code == 0x7F || c in 'A'..'Z') return false
                    if (c == ' ') {
                        if (prevSpace) return false
                        prevSpace = true
                    } else {
                        prevSpace = false
                    }
                }
                return true
            }

            /** The word starts of folded [t] (code point boundaries), ascending. */
            fun wordStarts(t: String): IntArray {
                if (t.isEmpty()) return EMPTY
                var out = IntArray(4)
                var count = 0
                var prevWord = false
                var p = 0
                while (p < t.length) {
                    val cp = t.codePointAt(p)
                    if (p == 0 || !prevWord) {
                        if (count == out.size) out = out.copyOf(out.size * 2)
                        out[count++] = p
                    }
                    prevWord = if (cp < 0x80) isAsciiWord(cp) else Character.isLetterOrDigit(cp)
                    p += Character.charCount(cp)
                }
                return if (count == out.size) out else out.copyOf(count)
            }

            /** The first of [starts] in [from] until [to] where [t] has [q], or -1. */
            fun matchIn(t: String, starts: IntArray, from: Int, to: Int, q: String): Int {
                val last = t.length - q.length
                for (k in from until to) {
                    val s = starts[k]
                    if (s > last) return -1
                    if (t.regionMatches(s, q, 0, q.length)) return s
                }
                return -1
            }

            /** Where folded [q] matches folded [t] at a word start, or -1 (no index maps built). */
            fun matchStart(t: String, q: String): Int {
                val last = t.length - q.length
                var prevWord = false
                var p = 0
                while (p <= last) {
                    val cp = t.codePointAt(p)
                    if ((p == 0 || !prevWord) && t.regionMatches(p, q, 0, q.length)) return p
                    prevWord = if (cp < 0x80) isAsciiWord(cp) else Character.isLetterOrDigit(cp)
                    p += Character.charCount(cp)
                }
                return -1
            }

            private fun isAsciiWord(c: Int): Boolean =
                (c >= 'a'.code && c <= 'z'.code) || (c >= 'A'.code && c <= 'Z'.code) || (c >= '0'.code && c <= '9'.code)

            /**
             * One code point folded into [out], as foldSearchText: a combining accent (U+0300–U+036F)
             * goes, the case is folded (lower of upper: “Å” and “å” are “å”), and a Latin
             * letter with an accent or a ligature becomes its base letters ([BASE]).
             * No Unicode normalisation, so both apps fold alike. ASCII, Latin-1 and Latin
             * Extended-A come from [LUT], built once from that same rule.
             */
            private fun foldInto(cp: Int, out: StringBuilder) {
                if (cp < LUT_SIZE) {
                    val c = LUT_CHAR[cp]
                    if (c != MULTI) out.append(c) else out.append(LUT[cp])
                    return
                }
                if (isCombining(cp)) return
                val c = Character.toLowerCase(Character.toUpperCase(cp))
                val base = if (c < LUT_SIZE) BASE[c] else null
                if (base != null) out.append(base) else out.appendCodePoint(c)
            }

            /** A combining accent (U+0300–U+036F): it folds to nothing. */
            private fun isCombining(cp: Int): Boolean = cp in 0x0300..0x036F

            /** The fold of one code point, by the rule itself (builds [LUT]). */
            private fun foldSlow(cp: Int): String {
                if (isCombining(cp)) return ""
                val c = Character.toLowerCase(Character.toUpperCase(cp))
                val base = if (c < LUT_SIZE) BASE[c] else null
                return base ?: String(Character.toChars(c))
            }

            /** Code points below this (U+0000–U+017F) fold through [LUT]. */
            private const val LUT_SIZE = 0x180

            /** [LUT_CHAR]'s mark for a fold that isn't exactly one char (see [LUT]). */
            private const val MULTI = '￿'

            private val EMPTY = IntArray(0)

            /** contract.searchFoldTable: case-folded Latin-1 and Latin Extended-A letters to their base letters. */
            private val BASE: Array<String?> = arrayOfNulls<String>(LUT_SIZE).also { table ->
                listOf(
                    "àáâãäåāăą" to "a", "æ" to "ae", "çćĉċč" to "c", "ðďđ" to "d", "èéêëēĕėęě" to "e",
                    "ĝğġģ" to "g", "ĥħ" to "h", "ìíîïĩīĭį" to "i", "ĳ" to "ij", "ĵ" to "j", "ķ" to "k",
                    "ĺļľŀł" to "l", "ñńņň" to "n", "òóôõöøōŏő" to "o", "œ" to "oe", "ŕŗř" to "r",
                    "śŝşš" to "s", "ß" to "ss", "ţťŧ" to "t", "þ" to "th", "ùúûüũūŭůűų" to "u",
                    "ŵ" to "w", "ýÿŷ" to "y", "źżž" to "z",
                ).forEach { (from, to) -> from.forEach { table[it.code] = to } }
            }

            /** The fold of every code point below [LUT_SIZE] (some are two letters, “æ” is “ae”, or none). */
            private val LUT: Array<String> = Array(LUT_SIZE) { foldSlow(it) }

            /** [LUT] where it is one char, else [MULTI]: the common case appends a char. */
            private val LUT_CHAR: CharArray = CharArray(LUT_SIZE) { cp -> LUT[cp].singleOrNull() ?: MULTI }

            /** Unicode White_Space, as Go's unicode.IsSpace. */
            private fun isSpace(cp: Int): Boolean = when (cp) {
                '\t'.code, '\n'.code, 0x0B, 0x0C, '\r'.code, ' '.code, 0x85, 0xA0 -> true
                0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
                in 0x2000..0x200A -> true
                else -> false
            }
        }
    }
}
