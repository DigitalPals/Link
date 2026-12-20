package nl.digitalpals.link.domain

import java.net.URLDecoder

/** A number (and maybe a text) handed to Link by another app. */
data class ComposeLink(val number: String, val body: String? = null) {
    /**
     * New message's text once this link opens it, given the recipient [to] and
     * [text] there so far: the link's body when it has one; else the draft for
     * the same number, and an empty text for another number.
     */
    fun draft(to: String, text: String): String = body ?: text.takeIf { national(to) == national(number) }.orEmpty()

    private fun national(n: String) = PhoneFormat.toNational(n.filter { it.isDigit() || it == '+' })
}

/**
 * `tel:` (DIAL and VIEW → keypad) and `sms:`/`smsto:` (SENDTO → New message)
 * links from other apps. The number is only pre-filled: the keypad's and
 * composer's own number rules check it before anything is placed or sent.
 */
object IntentLinks {
    /**
     * `link://open` from Link's setup page (`http://10.42.0.66`): only opens
     * the app. It is not an enrollment link, so it never starts or confirms one.
     */
    fun isOpen(scheme: String?, host: String?): Boolean =
        scheme.equals("link", ignoreCase = true) && host.equals("open", ignoreCase = true)

    /**
     * The number of a `tel:` link's scheme-specific part (already %-decoded by
     * Android's Uri): parameters such as `;phone-context=` and `;ext=` are cut
     * off, and the rest is cleaned like a picked contact's number
     * ([ContactNumber.dialable]), so `+31 (0)6 12345678` becomes `+31612345678`.
     */
    fun telNumber(ssp: String?): String? {
        val head = ssp?.substringBefore(';')?.substringBefore('?') ?: return null
        return ContactNumber.dialable(head).takeIf { it.isNotEmpty() }
    }

    /**
     * `sms:+31612345678?body=Hoi` or `smsto:0612345678`, from the link's
     * still-encoded scheme-specific part: the first recipient and the `body`
     * parameter (or [extraBody], Android's `sms_body` extra), if any.
     */
    fun sms(encodedSsp: String?, extraBody: String? = null): ComposeLink? {
        if (encodedSsp == null) return null
        val head = decode(encodedSsp.substringBefore('?')).substringBefore(',').substringBefore(';')
        // Cleaned like a picked contact's number; texts go to digits only (no * or #).
        val number = ContactNumber.dialable(head).filter { it in '0'..'9' || it == '+' }.takeIf { it.isNotEmpty() } ?: return null
        val body = encodedSsp.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("body=") }
            ?.removePrefix("body=")
            ?.let(::decode)
        return ComposeLink(number, (body ?: extraBody)?.takeIf { it.isNotEmpty() })
    }

    /** Percent-decoding as in URIs: a '+' stays a '+'. */
    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
}
