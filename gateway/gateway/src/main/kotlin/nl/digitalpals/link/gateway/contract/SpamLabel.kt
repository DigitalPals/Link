package nl.digitalpals.link.gateway.contract

import java.util.Locale

/**
 * The suspected spam rule (gateway/contract/README.md, "Suspected spam"; vectors in
 * `fixtures/spam-labels.json`): whether the text fields of one Google Phone incoming-call notification
 * label the call as spam. Only for a notification from [DIALER_PACKAGE] with category `call`, while
 * this Gateway has one incoming cellular call ringing; the listener checks that first.
 *
 * A field counts when, lower-cased with the root locale, with every run of white space made one space
 * and every [NEGATIVES] phrase removed, it still contains [WORD]. A substring, not a word: Dutch and
 * German compound it ("spambeller", "Spamanruf"). Pure, and it keeps nothing: the texts are never
 * logged, stored or sent; only the one yes or no leaves it.
 */
object SpamLabel {
    /** Google Phone, the Pixel's dialer: the only package whose notifications are read. */
    const val DIALER_PACKAGE = "com.google.android.dialer"

    const val WORD = "spam"

    /** Google Phone's "Not spam" buttons in English, Dutch and German: never a label. */
    val NEGATIVES = listOf("not spam", "geen spam", "kein spam")

    /** Any field of [texts] labels the call; absent and empty fields don't. */
    fun suspectedSpam(texts: Iterable<CharSequence?>): Boolean = texts.any { it != null && field(it) }

    /** This one text field labels the call. */
    fun field(text: CharSequence): Boolean {
        var t = normalize(text)
        for (negative in NEGATIVES) t = t.replace(negative, " ")
        return WORD in t
    }

    /** Lower case (root locale), each run of white space one space. */
    private fun normalize(text: CharSequence): String {
        val out = StringBuilder(text.length)
        var space = false
        for (c in text.toString().lowercase(Locale.ROOT)) {
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                if (!space) out.append(' ')
                space = true
            } else {
                out.append(c)
                space = false
            }
        }
        return out.toString()
    }
}
