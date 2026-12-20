package nl.digitalpals.link.domain

/**
 * The WhatsApp rules both apps share with the server (contract.ValidateWhatsAppText,
 * contract.NormalizeWhatsAppNumber; docs/call-service-api.md 4.20). The Go, Kotlin and
 * Swift code all run server/callsvc/contract/testdata/whatsapp_rules.json.
 */
object WhatsAppRules {
    /** Unicode scalar values a text Link sends may have. */
    const val MAX_TEXT_CHARS = 1000

    /** Bytes a typed number may have. */
    private const val MAX_NUMBER_INPUT = 32

    private val CHAT_ID = Regex("^wc_[0-9a-f]{32}$")
    private val MESSAGE_ID = Regex("^wm_[0-9a-f]{32}$")

    /** Link's own opaque chat id; never a JID or a number. */
    fun isChatId(s: String): Boolean = CHAT_ID.matches(s)

    fun isMessageId(s: String): Boolean = MESSAGE_ID.matches(s)

    /** Why a text can't be sent; the app words its own message for each. */
    enum class TextProblem(val wire: String) { EMPTY("empty"), TOO_LONG("too_long"), UNSUPPORTED("unsupported") }

    /** A checked text: [text] as it will be sent, or the [problem]. */
    data class TextCheck(val text: String?, val problem: TextProblem?) {
        val ok: Boolean get() = problem == null

        override fun toString(): String = "TextCheck(length=${text?.length}, problem=$problem)"
    }

    /**
     * Checks a text, in this order: a lone surrogate is unsupported; CRLF and CR become LF; a
     * control character other than tab and LF (U+0000–U+001F, U+007F–U+009F) or U+FFFD is
     * unsupported; only White_Space characters is empty; more than [MAX_TEXT_CHARS] Unicode
     * scalar values is too long. Nothing is trimmed: emoji and every other character are fine.
     */
    fun checkText(raw: String): TextCheck {
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= raw.length || !Character.isLowSurrogate(raw[i + 1])) return TextCheck(null, TextProblem.UNSUPPORTED)
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c)) return TextCheck(null, TextProblem.UNSUPPORTED)
            i++
        }
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        var blank = true
        var count = 0
        var j = 0
        while (j < text.length) {
            val cp = text.codePointAt(j)
            j += Character.charCount(cp)
            if ((cp < 0x20 && cp != '\t'.code && cp != '\n'.code) || cp in 0x7f..0x9f || cp == 0xfffd) {
                return TextCheck(null, TextProblem.UNSUPPORTED)
            }
            if (!isSpace(cp)) blank = false
            count++
        }
        return when {
            blank -> TextCheck(null, TextProblem.EMPTY)
            count > MAX_TEXT_CHARS -> TextCheck(null, TextProblem.TOO_LONG)
            else -> TextCheck(text, null)
        }
    }

    /** Unicode's White_Space property, spelled out as the Go and Swift code have it. */
    fun isSpace(cp: Int): Boolean = when (cp) {
        0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x20, 0x85, 0xa0, 0x1680, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000 -> true
        else -> cp in 0x2000..0x200a
    }

    /**
     * A number as typed or picked, in E.164, or null: at most 32 bytes; "(0)" dropped; spaces,
     * no-break spaces, "-", ".", "/", "(" and ")" ignored; "+" only first; "00" first means "+";
     * a single "0" first is a Dutch number (+31); anything else without "+" is refused; the result
     * is "+", a digit 1–9 and 7 to 14 more digits.
     */
    fun normalizeNumber(raw: String): String? {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_NUMBER_INPUT) return null
        val b = StringBuilder()
        for (c in raw.replace("(0)", "")) {
            when (c) {
                ' ', '\u00a0', '-', '.', '/', '(', ')' -> Unit
                '+' -> if (b.isEmpty()) b.append('+') else return null
                in '0'..'9' -> b.append(c)
                else -> return null
            }
        }
        val n = b.toString()
        val e164 = when {
            n.startsWith("+") -> n
            n.startsWith("00") -> "+" + n.substring(2)
            n.startsWith("0") -> "+31" + n.substring(1)
            else -> return null
        }
        return e164.takeIf { validE164(it) }
    }

    /** "+", a digit 1–9 and 7 to 14 more digits. */
    fun validE164(s: String): Boolean =
        s.length in 9..16 && s[0] == '+' && s[1] in '1'..'9' && s.substring(1).all { it in '0'..'9' }
}
