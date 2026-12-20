package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.PhoneView

/**
 * Settings › Manage phones (docs/server-settings.md, section B; contract 4.13): every word the
 * screen, its check and its dialogs show, the name rule (contract.validText: 1 to 64
 * characters, no control characters) and what each refusal means. The screen only lays
 * these out.
 */
object PhonesRules {
    const val TITLE = "Phones"
    const val MAX_NAME = 64

    /** contract.AppEnrollmentCodeTTL: how long a code made here works. */
    const val CODE_MINUTES = 10

    /** What a refusal or failure is about: it decides the words. */
    enum class Act { LOAD, RENAME, DISABLE, ENABLE, REMOVE, ADD }

    /** A refusal shown as a card: a title, and what to do. */
    data class Problem(val title: String, val body: String?)

    /** The name as sent: trimmed; null when it can't be a phone's name. */
    fun cleanName(input: String): String? {
        val name = input.trim()
        if (name.isEmpty() || name.codePointCount(0, name.length) > MAX_NAME) return null
        var i = 0
        while (i < name.length) {
            val cp = name.codePointAt(i)
            if (Character.isISOControl(cp) || cp == 0xFFFD || Character.getType(cp) == Character.SURROGATE.toInt()) return null
            i += Character.charCount(cp)
        }
        return name
    }

    fun platform(p: String): String = when (p) {
        "android" -> "Android"
        "ios" -> "iPhone"
        else -> p
    }

    /** “Galaxy Z Fold8 (this phone)”. */
    fun title(p: PhoneView): String = if (p.thisDevice) "${p.name} (this phone)" else p.name

    /**
     * Under the name: “Android · 0.13.0 (13) · Seen 03:33”, “iPhone · 0.1.0 (1) · Seen
     * yesterday 22:10”; a disabled phone starts with “Disabled”.
     */
    fun subtitle(p: PhoneView, serverNow: Instant, zone: ZoneId): String {
        val seen = GatewayRules.lastSeenClock(p.lastSeenAt, serverNow, zone)?.let { "Seen $it" } ?: "Not seen yet"
        return listOfNotNull(
            "Disabled".takeIf { !p.enabled },
            platform(p.platform),
            p.appVersion.takeIf { it.isNotBlank() },
            seen,
        ).joinToString(" · ")
    }

    /** The switch's words for TalkBack and its row. */
    fun switchLabel(p: PhoneView): String = if (p.enabled) "Disable ${p.name}" else "Enable ${p.name}"

    const val THIS_PHONE_NOTE =
        "You can't disable or remove the phone you're using here. To sign it out, use Sign out in App preferences, or remove it from another phone."
    const val ADD = "Add a phone"
    const val ADD_HINT = "Only on home Wi-Fi. The new phone enrolls with a code that works for 10 minutes."
    const val FOOTNOTE =
        "Every phone gets a notice when a phone is added, disabled, enabled or removed. A disabled phone doesn't ring and can't call or text until it is enabled again."

    // ---- the check before Phones opens --------------------------------------------------------

    const val LOCKED_TITLE = "Confirm it's you"
    const val LOCKED_BODY = "Phones can add and remove phones from Link, so it asks for your fingerprint, face or screen lock first."
    const val UNLOCK = "Unlock"
    const val PROMPT_TITLE = "Manage phones"
    const val PROMPT_SUBTITLE = "Confirm it's you to manage the phones that use Link"
    const val NO_SCREEN_LOCK = "Set a screen lock to manage phones"
    const val NO_SCREEN_LOCK_BODY = "Phones needs a fingerprint, face or screen lock on this phone. Set one in the phone's settings, then try again."
    const val LOCKED_OUT = "Too many tries. Try again later, or unlock with your screen lock."

    // ---- dialogs ---------------------------------------------------------------------------------

    fun removeTitle(p: PhoneView) = "Remove ${p.name}?"
    const val REMOVE_BODY =
        "It stops ringing and can't call or text at once. To use Link again, it must pair again. Every phone gets a notice."
    const val RENAME_TITLE = "Rename phone"
    const val NAME_LABEL = "Name"
    const val BAD_NAME = "Use 1 to 64 letters, digits or signs."
    const val ADD_TITLE = "Add a phone"
    const val ADD_BODY = "Name the new phone. You can change it later."

    // ---- the code ----------------------------------------------------------------------------------

    const val CODE_TITLE = "Code to add a phone"
    const val CODE_HOW =
        "On the new phone, open Link and tap Scan enrollment code, or Enter code by hand with the server address below. The new phone must be on the home Wi-Fi (without Tailscale)."

    /** The address to type by hand: the host of the code's own link (“10.42.0.66”), or null. */
    fun serverHost(enrollUri: String): String? = (EnrollLink.parse(enrollUri) as? EnrollParse.Ok)?.target?.host
    const val CODE_ONCE = "The code works once. Making a new one stops this one. It isn't shown again."
    const val CODE_RAN_OUT = "This code has run out"
    const val CODE_RAN_OUT_BODY = "Make a new one to add a phone."

    /** The code for TalkBack: one character at a time, a pause between groups (“Code: H 3 R W, 8 K X Q, P M 4 T”). */
    fun spokenCode(shown: String): String =
        "Code: " + shown.split('-').joinToString(", ") { g -> g.toList().joinToString(" ") }

    /** “Works until 03:43 · 9 min left”, or “Works for less than a minute” near the end. */
    fun codeExpiry(expiresAt: Instant, serverNow: Instant, zone: ZoneId): String {
        // Run out exactly when the page says so (now >= expiresAt); a part second left counts as one.
        val ms = expiresAt.toEpochMilli() - serverNow.toEpochMilli()
        val left = (ms + 999) / 1000
        val until = Timestamps.hhmm(expiresAt, zone)
        return when {
            ms <= 0 -> CODE_RAN_OUT
            left < 60 -> "Works until $until · less than a minute left"
            else -> "Works until $until · ${(left + 59) / 60} min left"
        }
    }

    // ---- refusals ----------------------------------------------------------------------------------

    /** contract.AppEnrollmentCodesPerDevice: how many codes a phone may make in an hour. */
    const val CODES_PER_HOUR = 5

    /**
     * `429 rate_limited`. A wait of a minute or more is said in minutes (rounded up): past 5
     * codes an hour Link asks for up to an hour (“You've made 5 codes this hour. Try again in
     * 55 minutes.”). A short wait stays “Wait a moment”.
     */
    private fun rateLimited(act: Act, retryAfterS: Int?): Problem {
        if (retryAfterS == null || retryAfterS < 60) return Problem("Too many tries", "Wait a moment, then try again.")
        val m = (retryAfterS + 59) / 60
        val wait = if (m == 1) "1 minute" else "$m minutes"
        return if (act == Act.ADD) {
            Problem("Too many codes", "You've made $CODES_PER_HOUR codes this hour. Try again in $wait.")
        } else {
            Problem("Too many tries", "Try again in $wait.")
        }
    }

    /** Link's refusal of [act], or a failure to reach it ([e] null). */
    fun problem(act: Act, e: ApiException?): Problem {
        if (e == null) return Problem("Can't reach Link", "Check this phone's connection and try again.")
        return when (e.code) {
            "device_self" -> Problem(
                "That's this phone",
                "You can't disable or remove the phone you're using. Use Sign out in App preferences, or another phone.",
            )
            "home_lan_only" -> Problem(
                "Only on home Wi-Fi",
                "Link makes a code to add a phone only for a phone on the home Wi-Fi, without Tailscale. Turn Tailscale off, then try again.",
            )
            "device_limit_reached" -> Problem("Too many phones", "Link takes at most 8 enabled phones. Disable or remove one first.")
            "not_found" -> Problem("That phone is gone", "It was removed meanwhile. The list is up to date now.")
            "device_disabled" -> Problem("This phone is paused", "A paused phone can't manage phones. Another phone can enable it.")
            "invalid_field" -> when (e.field) {
                "name", "device_name" -> Problem("That name can't be used", BAD_NAME)
                else -> Problem("Link didn't take the change", "Try again.")
            }
            "rate_limited" -> rateLimited(act, e.retryAfterS)
            else -> when (act) {
                Act.LOAD -> Problem("Link didn't answer", "Try again.")
                Act.ADD -> Problem("Link didn't make a code", "Try again.")
                else -> Problem("Link didn't take the change", "Try again.")
            }
        }
    }
}
