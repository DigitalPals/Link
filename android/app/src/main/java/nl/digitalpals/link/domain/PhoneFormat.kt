package nl.digitalpals.link.domain

/** Dutch display formatting: "020 123 4567", "06 1234 5678", "0111 123 456". */
object PhoneFormat {
    enum class Kind { MOBILE, LANDLINE, NONE }

    /** Two-digit area codes (after the trunk 0); every other geographic code has three digits. */
    private val TWO_DIGIT_AREAS = setOf(
        "10", "13", "15", "20", "23", "24", "26", "30", "33", "35", "36", "38", "40", "43", "45", "46",
        "50", "53", "55", "58", "70", "71", "72", "73", "74", "75", "76", "77", "78", "79",
    )

    /** [TWO_DIGIT_AREAS] by number (“20” is 20): no substring per number formatted. */
    private val TWO_DIGIT: BooleanArray = BooleanArray(100).also { t -> TWO_DIGIT_AREAS.forEach { t[it.toInt()] = true } }

    private val GROUPS_MOBILE = intArrayOf(2, 4, 4)
    private val GROUPS_3_3_4 = intArrayOf(3, 3, 4)
    private val GROUPS_4_5 = intArrayOf(4, 5)
    private val GROUPS_4_3_3 = intArrayOf(4, 3, 3)

    /** +31… or 0031… to the national 0… form; anything else unchanged. */
    fun toNational(number: String): String = when {
        !DialingProfile.current.isDutch -> number
        number.startsWith("+31") -> "0" + number.substring(3)
        number.startsWith("0031") -> "0" + number.substring(4)
        else -> number
    }

    /** A number as call screens and Recents name it: “020 123 4567”, or “Voicemail” for Odido's 1233. */
    fun display(number: String): String =
        if (DialingProfile.current.hasVoicemailShortcut && number == NumberRules.VOICEMAIL) VOICEMAIL_NAME else format(toNational(number))

    /** “06 1234 5678 · Mobile”: the number under a contact's name, with the label from the address book. */
    fun numberLine(number: String, label: String?): String {
        val formatted = format(toNational(number))
        return if (label == null || label.isBlank()) formatted else "$formatted · $label"
    }

    const val VOICEMAIL_NAME = "Voicemail"

    /** Formats a full or partial number as it is typed or shown. */
    fun format(input: String): String {
        val compact = if (isCompact(input)) input else input.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        if (compact.isEmpty() || !DialingProfile.current.isDutch) return compact
        if (compact.startsWith("+31") || compact.startsWith("0031")) {
            val prefix = if (compact.startsWith("+31")) "+31" else "0031"
            val rest = compact.substring(prefix.length)
            if (rest.isEmpty()) return prefix
            val national = formatNational("0$rest")
            return "$prefix ${national.removePrefix("0")}"
        }
        if (!compact.startsWith("0") || compact.any { !it.isDigit() }) return compact
        return formatNational(compact)
    }

    /** [input] has only the characters [format] keeps (ASCII digits, `+`): nothing to filter. */
    private fun isCompact(input: String): Boolean {
        for (c in input) if (c !in '0'..'9' && c != '+') return false
        return true
    }

    /** "Mobile", "Landline" or nothing, from the number alone (design README section 2.1). */
    fun kind(number: String): Kind {
        if (!DialingProfile.current.isDutch) {
            return if (NumberRules.normalizeOutbound(number) is NumberCheck.Allowed) Kind.MOBILE else Kind.NONE
        }
        val n = toNational(number.filter { it.isDigit() || it == '+' })
        if (n.length < 3 || n[0] != '0') return Kind.NONE
        return when {
            n.startsWith("06") -> Kind.MOBILE
            n[1] == '8' || n[1] == '9' -> Kind.NONE
            n[1] in '1'..'7' -> Kind.LANDLINE
            else -> Kind.NONE
        }
    }

    fun kindLabel(number: String): String? = when (kind(number)) {
        Kind.MOBILE -> "Mobile"
        Kind.LANDLINE -> "Landline"
        Kind.NONE -> null
    }

    private fun formatNational(n: String): String {
        if (n.length < 3) return n
        val groups: IntArray = when {
            n.startsWith("06") -> GROUPS_MOBILE
            n.startsWith("085") || n.startsWith("088") -> GROUPS_3_3_4
            // Short freephone numbers: "0800 1234", "0800 12345" (as on the iPhone).
            n.startsWith("0800") && n.length <= 9 -> GROUPS_4_5
            n[1] == '8' || n[1] == '9' -> GROUPS_4_3_3
            twoDigitArea(n) -> GROUPS_3_3_4
            else -> GROUPS_4_3_3
        }
        val out = StringBuilder(n.length + groups.size)
        var i = 0
        for (index in groups.indices) {
            if (i >= n.length) break
            val last = index == groups.lastIndex
            val end = if (last) n.length else minOf(n.length, i + groups[index])
            if (out.isNotEmpty()) out.append(' ')
            out.append(n, i, end)
            i = end
        }
        return out.toString()
    }

    /** n.substring(1, 3) in [TWO_DIGIT_AREAS]. */
    private fun twoDigitArea(n: String): Boolean {
        val a = n[1]
        val b = n[2]
        if (a !in '0'..'9' || b !in '0'..'9') return false
        return TWO_DIGIT[(a - '0') * 10 + (b - '0')]
    }
}

/** Port of contract.RedactNumber: the only form a number may take in a log line. */
object Redact {
    fun number(n: String?): String = when {
        n.isNullOrEmpty() -> "(none)"
        !n.all { it.isDigit() || it == '+' } -> "(withheld)"
        n.length <= 6 -> "*".repeat(n.length)
        else -> n.substring(0, 3) + "*".repeat(n.length - 5) + n.substring(n.length - 2)
    }
}
