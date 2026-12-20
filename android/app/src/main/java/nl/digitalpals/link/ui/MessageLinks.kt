package nl.digitalpals.link.ui

import android.text.SpannableString
import android.text.style.URLSpan
import android.text.util.Linkify
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration

/** Detect web addresses locally. Keep the original text, including the bubble's colour, for selection and Copy. */
@Composable
internal fun messageText(body: String): AnnotatedString = remember(body) {
    val text = SpannableString(body)
    if (!Linkify.addLinks(text, Linkify.WEB_URLS)) return@remember AnnotatedString(body)
    val styles = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline))
    buildAnnotatedString {
        append(body)
        for (span in text.getSpans(0, text.length, URLSpan::class.java)) {
            val url = span.url
            if (url.startsWith("https://") || url.startsWith("http://")) {
                addLink(LinkAnnotation.Url(url, styles), text.getSpanStart(span), text.getSpanEnd(span))
            }
        }
    }
}
