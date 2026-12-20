package nl.digitalpals.link.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Report
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * “Suspected spam” (contract 4.19): Google Phone on the Pixel flagged the caller. Design B's
 * calm “needs attention” orange: not red, because Google can be wrong, and no accent of its
 * own. Always beside the caller, never instead of the name or number. Two of the kit's forms:
 * a word on a row, and the poster's glass chip.
 */

/**
 * The label on a row (Recents, search): a word after the call's line, as Urgent is
 * ([UrgentMark]), in the needs-attention text colour. [color]: on the black live card,
 * [LinkTheme.ios]'s orange, which reads on black in both themes.
 */
@Composable
fun SuspectedSpamMark(modifier: Modifier = Modifier, color: Color = LinkTheme.colors.onWarnContainer) {
    Text(
        ReceptionistRules.SUSPECTED_SPAM,
        modifier = modifier,
        style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
        color = color,
        maxLines = 1,
    )
}

/**
 * The label on the poster (ringing, in a call, the ended ring, the live view): the glass chip
 * the codec uses ([CallChip]), with the warning in orange and the words in white.
 */
@Composable
fun SuspectedSpamChip(modifier: Modifier = Modifier) {
    CallChip(Icons.Rounded.Report, ReceptionistRules.SUSPECTED_SPAM, modifier, iconTint = LinkTheme.ios.orange)
}
