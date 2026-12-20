package nl.digitalpals.link.domain

/**
 * The keypad's Paste: copied text (a message, a web page, a `tel:` link) to the
 * number the keypad holds. The iPhone's keypad follows the same rule:
 *
 * 1. Trim the text. A leading `tel:` (any case) is dropped and its `%XX` escapes decoded.
 * 2. Runs: the longest stretches of digits, `*`, `#` and separators (space, no-break
 *    space U+00A0 and U+202F, `-`, U+2011, `.`, `/`, `(`, `)`); a `+` only as a run's
 *    first character. The number is the first run with at least 3 digits, less the
 *    separators it starts with.
 * 3. A run that starts with `+` or `00` loses its first `(0)` (`+31 (0)6 …` → `+316…`).
 * 4. Every separator goes.
 * 5. `00CC…` becomes `+CC…`; `+31…` becomes the national `0…`, as the keypad shows
 *    Dutch numbers; other `+CC…` stay international.
 * 6. `*` and `#` stay (service codes). The result must have 3 to 15 digits; otherwise
 *    there is nothing to paste (null).
 *
 * What comes out goes through the keypad's normal checks ([NumberRules]): Paste never
 * calls, and a number Link may not call gets the usual refusal.
 */
object PasteNumber {
    const val MIN_DIGITS = 3
    const val MAX_DIGITS = 15

    private const val SEPARATORS = "   -‑./()"

    /** The number in [text] as the keypad holds it, or null when there is none. */
    fun clean(text: String?): String? {
        if (text == null) return null
        val run = firstRun(unwrapTel(text.trim())) ?: return null
        var s = run
        if (s.startsWith("+") || s.startsWith("00")) {
            val at = s.indexOf("(0)")
            if (at >= 0) s = s.removeRange(at, at + 3)
        }
        s = s.filterNot { it in SEPARATORS }
        if (s.startsWith("00")) s = "+" + s.substring(2)
        if (DialingProfile.current.isDutch && s.startsWith("+31")) s = "0" + s.substring(3)
        val digits = s.count { it in '0'..'9' }
        if (digits < MIN_DIGITS || digits > MAX_DIGITS) return null
        return s
    }

    private fun unwrapTel(text: String): String {
        if (!text.startsWith("tel:", ignoreCase = true)) return text
        val rest = text.substring(4)
        val out = StringBuilder()
        var i = 0
        while (i < rest.length) {
            val c = rest[i]
            if (c == '%' && i + 2 <= rest.lastIndex) {
                val code = rest.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun inRun(c: Char): Boolean = c in '0'..'9' || c == '*' || c == '#' || c in SEPARATORS

    /** The first run (step 2) with at least [MIN_DIGITS] digits. */
    private fun firstRun(text: String): String? {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '+' || inRun(c)) {
                var j = i + 1
                while (j < text.length && inRun(text[j])) j++
                val run = text.substring(i, j)
                if (run.count { it in '0'..'9' } >= MIN_DIGITS) return run.trimStart { it in SEPARATORS }
                i = j
            } else {
                i++
            }
        }
        return null
    }
}
