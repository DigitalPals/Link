package nl.digitalpals.link.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.R

/*
 * Design B's type: Inter (rsms/inter 4.1, SIL Open Font License 1.1, res/font/inter_variable.ttf),
 * the closest open font to Apple's SF Pro, on the iOS text scale in sp. One variable file holds
 * every weight; text sizes use Inter's text optical size, titles its display size, as SF Pro does.
 */

private val Weights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.ExtraBold)

@OptIn(ExperimentalTextApi::class)
private fun inter(opticalSize: Float): FontFamily = FontFamily(
    Weights.map { w ->
        Font(
            R.font.inter_variable,
            weight = w,
            variationSettings = FontVariation.Settings(FontVariation.weight(w.weight), FontVariation.Setting("opsz", opticalSize)),
        )
    },
)

/** Inter for text (17 sp and under). */
val Inter: FontFamily = inter(14f)

/** Inter Display, for titles (20 sp and over). */
val InterDisplay: FontFamily = inter(32f)

/**
 * The board's Inter features: a single-storey a (`cv11`) and round quotes and commas (`ss03`).
 * [TABULAR] adds even-width digits for times and durations that line up.
 */
const val INTER_FEATURES = "cv11, ss03"
const val TABULAR = "cv11, ss03, tnum"

private fun style(size: TextUnit, line: TextUnit, weight: FontWeight, tracking: TextUnit, display: Boolean = false) = TextStyle(
    fontFamily = if (display) InterDisplay else Inter,
    fontSize = size,
    lineHeight = line,
    fontWeight = weight,
    letterSpacing = tracking,
    fontFeatureSettings = INTER_FEATURES,
)

/** The iOS text styles (Apple HIG, default size), in Inter. Material's roles map onto them in [LinkTypography]. */
@Immutable
object IosType {
    val largeTitle = style(34.sp, 41.sp, FontWeight.Bold, (-0.4).sp, display = true)
    val title1 = style(28.sp, 34.sp, FontWeight.Bold, (-0.4).sp, display = true)
    val title2 = style(22.sp, 28.sp, FontWeight.Bold, (-0.3).sp, display = true)
    val title3 = style(20.sp, 25.sp, FontWeight.SemiBold, (-0.3).sp, display = true)
    val headline = style(17.sp, 22.sp, FontWeight.SemiBold, (-0.3).sp)
    val body = style(17.sp, 22.sp, FontWeight.Normal, (-0.3).sp)
    val callout = style(16.sp, 21.sp, FontWeight.Normal, (-0.25).sp)
    val subheadline = style(15.sp, 20.sp, FontWeight.Normal, (-0.2).sp)
    val footnote = style(13.sp, 18.sp, FontWeight.Normal, (-0.08).sp)
    val caption = style(12.sp, 16.sp, FontWeight.Normal, 0.sp)
    val caption2 = style(11.sp, 13.sp, FontWeight.Normal, 0.06.sp)
}

/** [this] with even-width digits, for times, durations and counts that line up. */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = TABULAR)

/**
 * Material's roles on the iOS scale, so Material components and untouched screens get Inter at
 * iOS sizes: display = Large Title, headline = Title 1 and 2, title = Title 2, Headline and
 * Subheadline semibold, body = Body, Subheadline and Footnote, label = buttons and captions.
 */
val LinkTypography = Typography(
    displayLarge = IosType.largeTitle,
    displayMedium = IosType.largeTitle,
    displaySmall = IosType.title1,
    headlineLarge = IosType.title1,
    headlineMedium = IosType.title1,
    headlineSmall = IosType.title2,
    titleLarge = IosType.title2.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = IosType.headline,
    titleSmall = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
    bodyLarge = IosType.body,
    bodyMedium = IosType.subheadline,
    bodySmall = IosType.footnote,
    labelLarge = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
    labelMedium = IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
    labelSmall = IosType.caption.copy(fontWeight = FontWeight.Medium),
)
