package nl.digitalpals.link.domain

import nl.digitalpals.link.BuildConfig

/** A local preflight of the service's dialing policy. No server response can broaden it. */
enum class DialingProfile(val id: String) {
    NL_ODIDO("nl-odido"),
    NL_GENERIC("nl-generic"),
    BE_GENERIC("be-generic");

    val hasVoicemailShortcut get() = this == NL_ODIDO
    val isDutch get() = this != BE_GENERIC
    val destinationHint get() = if (isDutch) "Only Dutch numbers are supported." else "Use a Belgian mobile number starting with +32."

    companion object {
        val current = entries.single { it.id == BuildConfig.DIALING_PROFILE }
    }
}

/** Refusals mirror contract.NormalizeOutbound and the shared dialing vectors. */
enum class NumberRefusal(val code: String) {
    INVALID("number_invalid"),
    EMERGENCY("number_emergency_blocked"),
    PREMIUM("number_premium_blocked"),
    INTERNATIONAL("number_international_blocked"),
    NOT_ALLOWED("number_not_allowed"),
    ;

    /** The line shown under the number (design README section 2). */
    val message: String
        get() = when (this) {
            EMERGENCY -> "Emergency numbers can't be called from Link."
            PREMIUM -> "Premium-rate numbers can't be called from Link."
            INTERNATIONAL -> DialingProfile.current.destinationHint
            NOT_ALLOWED -> "This number can't be called from Link."
            INVALID -> "That isn't a phone number."
        }

    companion object {
        fun fromCode(code: String): NumberRefusal? = entries.firstOrNull { it.code == code }
    }
}

sealed interface NumberCheck {
    /** [e164] is a full number, or [NumberRules.VOICEMAIL] (`1233`), the one result that is not E.164. */
    data class Allowed(val e164: String) : NumberCheck
    data class Refused(val reason: NumberRefusal) : NumberCheck
}

object NumberRules {
    private const val MAX_INPUT = 32

    /** Odido voicemail: the one short code Link dials (contract.OdidoVoicemail). */
    const val VOICEMAIL = "1233"

    fun normalizeOutbound(raw: String): NumberCheck = normalizeOutbound(raw, DialingProfile.current)

    internal fun normalizeOutbound(raw: String, profile: DialingProfile): NumberCheck {
        val n = raw.length
        if (n == 0 || n > MAX_INPUT) return INVALID
        // The kept characters, written from index 2 on: “+31” can then replace a leading “0” in place.
        val buf = CharArray(n + 2)
        var len = 0
        var starOrHash = false
        for (c in raw) {
            when {
                c == ' ' || c == '-' || c == '.' || c == '(' || c == ')' -> continue
                c in '0'..'9' -> buf[2 + len++] = c
                c == '*' || c == '#' -> {
                    buf[2 + len++] = c
                    starOrHash = true
                }
                c == '+' && len == 0 -> buf[2 + len++] = c
                else -> return INVALID
            }
        }
        if (len < 2) return INVALID
        if (isEmergency(buf, len)) return EMERGENCY_REFUSED
        if (equalsAt(buf, len, VOICEMAIL)) {
            return if (profile.hasVoicemailShortcut) NumberCheck.Allowed(VOICEMAIL) else NOT_ALLOWED_REFUSED
        }
        if (buf[2] == '*' || buf[2] == '#') return NOT_ALLOWED_REFUSED
        if (starOrHash) return INVALID
        if (profile == DialingProfile.BE_GENERIC) {
            val s = String(buf, 2, len)
            return when {
                s in BELGIAN_EMERGENCY -> EMERGENCY_REFUSED
                BELGIAN_MOBILE.matches(s) -> NumberCheck.Allowed(s)
                belgianPremium(s) -> PREMIUM_REFUSED
                s.startsWith("+") || (s.startsWith("00") && len > 2) -> INTERNATIONAL_REFUSED
                else -> NOT_ALLOWED_REFUSED
            }
        }

        // The national number is "0" + buf[rest until 2 + len] (rest after the trunk 0, or after +31 / 0031).
        val rest: Int
        val fromAbroad: Boolean
        when {
            startsWith(buf, len, "+31") -> {
                rest = 5
                fromAbroad = true
            }
            startsWith(buf, len, "0031") -> {
                rest = 6
                fromAbroad = true
            }
            buf[2] == '+' || (len > 2 && buf[2] == '0' && buf[3] == '0') -> return INTERNATIONAL_REFUSED
            else -> {
                // National as typed: it must start with its trunk 0 to be premium or allowed.
                if (buf[2] != '0') return NOT_ALLOWED_REFUSED
                rest = 3
                fromAbroad = false
            }
        }
        val restLen = 2 + len - rest
        if (isPremium(buf, rest, restLen)) return PREMIUM_REFUSED
        if (allowedNational(buf, rest, restLen)) {
            // "+31" + national.substring(1); a number typed that way already is used as it is.
            if (rest == 5 && len == n) return NumberCheck.Allowed(raw)
            buf[rest - 3] = '+'
            buf[rest - 2] = '3'
            buf[rest - 1] = '1'
            return NumberCheck.Allowed(String(buf, rest - 3, restLen + 3))
        }
        return if (fromAbroad) INTERNATIONAL_REFUSED else NOT_ALLOWED_REFUSED
    }

    private val INVALID = NumberCheck.Refused(NumberRefusal.INVALID)
    private val EMERGENCY_REFUSED = NumberCheck.Refused(NumberRefusal.EMERGENCY)
    private val PREMIUM_REFUSED = NumberCheck.Refused(NumberRefusal.PREMIUM)
    private val INTERNATIONAL_REFUSED = NumberCheck.Refused(NumberRefusal.INTERNATIONAL)
    private val NOT_ALLOWED_REFUSED = NumberCheck.Refused(NumberRefusal.NOT_ALLOWED)

    /** The kept characters (buf[2 until 2 + len]) start with [p]. */
    private fun startsWith(buf: CharArray, len: Int, p: String): Boolean {
        if (len < p.length) return false
        for (i in p.indices) if (buf[2 + i] != p[i]) return false
        return true
    }

    /** The kept characters are one of [EMERGENCY]. */
    private fun isEmergency(buf: CharArray, len: Int): Boolean = when (len) {
        3 -> equalsAt(buf, len, "112") || equalsAt(buf, len, "911")
        6 -> equalsAt(buf, len, "+31112")
        7 -> equalsAt(buf, len, "0031112")
        else -> false
    }

    private fun equalsAt(buf: CharArray, len: Int, p: String): Boolean = len == p.length && startsWith(buf, len, p)

    /** isPremium("0" + buf[rest until rest + restLen]). */
    private fun isPremium(buf: CharArray, rest: Int, restLen: Int): Boolean =
        restLen >= 4 && buf[rest] == '9' && buf[rest + 1] == '0' && (buf[rest + 2] == '0' || buf[rest + 2] == '6' || buf[rest + 2] == '9')

    /** allowedNational("0" + buf[rest until rest + restLen]): only digits are left by now. */
    private fun allowedNational(buf: CharArray, rest: Int, restLen: Int): Boolean {
        for (i in rest until rest + restLen) if (buf[i] !in '0'..'9') return false
        // Freephone: 0800 + 4 to 7 digits.
        if (restLen >= 3 && buf[rest] == '8' && buf[rest + 1] == '0' && buf[rest + 2] == '0') return restLen + 1 in 8..11
        if (restLen + 1 != 10) return false
        if (buf[rest] in '1'..'7') return true
        return buf[rest] == '8' && (buf[rest + 1] == '5' || buf[rest + 1] == '8')
    }

    /**
     * What to say while the person is still typing: only refusals that more
     * digits cannot fix (an emergency number, a premium or foreign prefix).
     * Everything else is checked when the call button is pressed.
     */
    fun liveRefusal(raw: String): NumberRefusal? = liveRefusal(raw, DialingProfile.current)

    internal fun liveRefusal(raw: String, profile: DialingProfile): NumberRefusal? {
        val digits = raw.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        if (digits in EMERGENCY) return NumberRefusal.EMERGENCY
        if (profile == DialingProfile.BE_GENERIC) {
            return when {
                digits in BELGIAN_EMERGENCY -> NumberRefusal.EMERGENCY
                belgianPremium(digits) -> NumberRefusal.PREMIUM
                digits.startsWith("0") -> NumberRefusal.INTERNATIONAL
                digits.startsWith("+") && !"+324".startsWith(digits) &&
                    (!digits.startsWith("+324") || digits[4] !in '5'..'9') -> NumberRefusal.INTERNATIONAL
                else -> null
            }
        }
        val national = when {
            digits.startsWith("+31") -> "0" + digits.substring(3)
            digits.startsWith("0031") -> "0" + digits.substring(4)
            digits.startsWith("+") && digits.length >= 2 && !"+31".startsWith(digits) -> return NumberRefusal.INTERNATIONAL
            digits.startsWith("00") && digits.length >= 3 && !"0031".startsWith(digits) -> return NumberRefusal.INTERNATIONAL
            else -> digits
        }
        // As soon as 0900/0906/0909 is typed, before the number is complete.
        if (national.length >= 4 && national.startsWith("090") && national[3] in "069") return NumberRefusal.PREMIUM
        return null
    }

    private val BELGIAN_MOBILE = Regex("""\+324[5-9][0-9]{7}""")
    private val BELGIAN_EMERGENCY = setOf("100", "101", "+32100", "+32101", "+32112", "+32911", "0032100", "0032101", "0032112", "0032911")

    private fun belgianPremium(s: String) = s.startsWith("090") || s.startsWith("+3290") || s.startsWith("003290")

    private val EMERGENCY = setOf("112", "911", "+31112", "0031112")
}
