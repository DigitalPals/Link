package nl.digitalpals.link.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/*
 * Design B (docs/design/android-design-b): iOS 26 and ColorOS 17's system colours, kept here and
 * nowhere else. Blue is the one accent. Green only ever means answering a call (Accept, Pick up):
 * never a switch, an OK state, a status dot, a chart or an icon square. Problems are orange or red.
 */

/** iOS green: answering a call, and nothing else. Light and dark. */
val AnswerGreenLight = Color(0xFF34C759)
val AnswerGreenDark = Color(0xFF30D158)

/** Hang-up red, as iOS's system red. */
val CallRed = Color(0xFFFF3B30)

/** Answer green for call screens, which are dark in both themes. */
val CallGreen = AnswerGreenDark
val OnCall = Color.White

/**
 * The iOS system colours of one theme: the grouped backgrounds, the labels, the separator and fill,
 * the accent and the system hues. Read them through [LinkTheme.ios].
 */
@Immutable
data class IosColors(
    val dark: Boolean,
    /** systemGroupedBackground: the page. */
    val background: Color,
    /** secondarySystemGroupedBackground: groups, cards and tiles. */
    val card: Color,
    /** Something raised on a card (dark: #2C2C2E): a segmented control's thumb, a sheet's row. */
    val raised: Color,
    /** The unfolded right pane, a shade off the page. */
    val pane: Color,
    val label: Color,
    val secondaryLabel: Color,
    val tertiaryLabel: Color,
    /** The hairline between rows. */
    val separator: Color,
    /** Fills behind controls: a search field, a segmented control, a round action. */
    val fill: Color,
    /** A switch's track when it is off. */
    val switchOff: Color,
    /** A row whose page is open on the right (unfolded). */
    val selected: Color,
    /** The one accent: system blue (or the wallpaper's, when This phone › Colours says so). */
    val tint: Color,
    /**
     * Text and glyphs on the [tint] (a filled button, our bubbles, a tile that is on, the call
     * button): white on Link blue; the wallpaper scheme's `onPrimary` on its accent, which is a
     * light pastel in dark mode, where white would be unreadable.
     */
    val onTint: Color,
    /** Answering a call only. */
    val green: Color,
    val red: Color,
    val orange: Color,
    val yellow: Color,
    val indigo: Color,
    val purple: Color,
    val teal: Color,
    val pink: Color,
    val gray: Color,
)

val IosLight = IosColors(
    dark = false,
    background = Color(0xFFF2F2F7),
    card = Color(0xFFFFFFFF),
    raised = Color(0xFFFFFFFF),
    pane = Color(0xFFF7F7FA),
    label = Color(0xFF000000),
    secondaryLabel = Color(0x993C3C43),
    tertiaryLabel = Color(0x4D3C3C43),
    separator = Color(0x4A3C3C43),
    fill = Color(0x1F787880),
    switchOff = Color(0xFFE9E9EB),
    selected = Color(0xFFE6F0FF),
    tint = Color(0xFF007AFF),
    onTint = Color.White,
    green = AnswerGreenLight,
    red = Color(0xFFFF3B30),
    orange = Color(0xFFFF9500),
    yellow = Color(0xFFFFCC00),
    indigo = Color(0xFF5856D6),
    purple = Color(0xFFAF52DE),
    teal = Color(0xFF30B0C7),
    pink = Color(0xFFFF2D55),
    gray = Color(0xFF8E8E93),
)

val IosDark = IosColors(
    dark = true,
    background = Color(0xFF000000),
    card = Color(0xFF1C1C1E),
    raised = Color(0xFF2C2C2E),
    pane = Color(0xFF0B0B0D),
    label = Color(0xFFFFFFFF),
    secondaryLabel = Color(0x99EBEBF5),
    tertiaryLabel = Color(0x4DEBEBF5),
    separator = Color(0x99545458),
    fill = Color(0x3D787880),
    switchOff = Color(0xFF39393D),
    selected = Color(0xFF17364E),
    tint = Color(0xFF0A84FF),
    onTint = Color.White,
    green = AnswerGreenDark,
    red = Color(0xFFFF453A),
    orange = Color(0xFFFF9F0A),
    yellow = Color(0xFFFFD60A),
    indigo = Color(0xFF5E5CE6),
    purple = Color(0xFFBF5AF2),
    teal = Color(0xFF40C8E0),
    pink = Color(0xFFFF375F),
    gray = Color(0xFF8E8E93),
)

/**
 * The roles Material 3 doesn't have, in design B's colours: “OK” is the blue tint (never green),
 * “needs attention” orange, problems red; the call colours; the avatars' soft gradients.
 */
@Immutable
data class LinkColors(
    /** OK / ready: the blue tint. */
    val ok: Color,
    val okContainer: Color,
    val onOkContainer: Color,
    val warnContainer: Color,
    val onWarnContainer: Color,
    /** Orange for “needs attention” icons and the countdown under a minute. */
    val warn: Color,
    /** The Gateway invitation's digits and symbols. */
    val invitationDigit: Color,
    val invitationSymbol: Color,
    /** Answer a call (Accept, Pick up): the only green in the app. */
    val callGreen: Color,
    val callRed: Color,
    val onCall: Color = OnCall,
    /** Placing a call (the keypad's Call): the blue tint, as green means answering. */
    val dial: Color,
    /** The glyph on [dial]: [IosColors.onTint]. */
    val onDial: Color,
    /** The five avatar gradients, top to bottom ([nl.digitalpals.link.domain.AvatarSpec.tint]); none green. */
    val avatars: List<Pair<Color, Color>>,
    /** A number that isn't a contact: grey. */
    val avatarNumber: Pair<Color, Color> = Color(0xFFBEC2CB) to Color(0xFF8C919C),
    /** The 24-hour signal strip: in service, weak, no service. */
    val stripOk: Color,
    val stripWarn: Color,
    val stripBad: Color,
    /**
     * WhatsApp's teal (design B of docs/design/whatsapp): its lane's icon, labels and route line
     * ([whatsAppText]), our WhatsApp bubbles ([whatsAppBubble], white text) and a chosen row or
     * chip ([whatsAppContainer]). SMS keeps the blue tint, so the two never look alike.
     */
    val whatsApp: Color,
    val whatsAppText: Color,
    val whatsAppBubble: Color,
    val whatsAppContainer: Color,
)

/** The board's avatar gradients (`.a1`…`.a7`) minus green: blue, peach, teal, amber, lilac. */
private val AvatarGradients = listOf(
    Color(0xFF86BEFF) to Color(0xFF3C6BE6),
    Color(0xFFFFB98A) to Color(0xFFEF6A8E),
    Color(0xFF86E6E1) to Color(0xFF1C9DB5),
    Color(0xFFFFD47A) to Color(0xFFF0891F),
    Color(0xFFCDA8FF) to Color(0xFF7B57E0),
)

private fun linkColors(ios: IosColors) = LinkColors(
    ok = ios.tint,
    okContainer = if (ios.dark) Color(0xFF0B2D52) else Color(0xFFE5F0FF),
    onOkContainer = if (ios.dark) Color(0xFFCFE4FF) else Color(0xFF00346E),
    warnContainer = if (ios.dark) Color(0xFF3D2A0A) else Color(0xFFFFF1DC),
    onWarnContainer = if (ios.dark) Color(0xFFFFC777) else Color(0xFF8A4A00),
    warn = ios.orange,
    invitationDigit = ios.tint,
    invitationSymbol = ios.orange,
    callGreen = ios.green,
    callRed = ios.red,
    dial = ios.tint,
    onDial = ios.onTint,
    avatars = AvatarGradients,
    stripOk = ios.tint,
    stripWarn = ios.orange,
    stripBad = ios.red,
    whatsApp = if (ios.dark) Color(0xFF38C2D8) else Color(0xFF12A1B7),
    whatsAppText = if (ios.dark) Color(0xFF5CD3E8) else Color(0xFF087F92),
    whatsAppBubble = if (ios.dark) Color(0xFF0E7E91) else Color(0xFF0B8FA4),
    whatsAppContainer = if (ios.dark) Color(0xFF0B3A42) else Color(0xFFDDF3F6),
)

/**
 * The iOS colours as a Material scheme, so Material components left as they are fall in line:
 * the page is `surface`, groups and cards `surfaceContainerLow` (white), fills
 * `surfaceContainerHigh`, labels `onSurface` and `onSurfaceVariant`, the hairline `outlineVariant`.
 * The assistant keeps purple as `tertiary`.
 */
val LinkLightScheme: ColorScheme = lightColorScheme(
    primary = IosLight.tint,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE5F0FF),
    onPrimaryContainer = Color(0xFF00346E),
    inversePrimary = IosDark.tint,
    secondary = Color(0xFF636366),
    onSecondary = Color.White,
    secondaryContainer = IosLight.selected,
    onSecondaryContainer = IosLight.label,
    tertiary = IosLight.purple,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF3E8FC),
    onTertiaryContainer = Color(0xFF5B1F7A),
    error = IosLight.red,
    onError = Color.White,
    errorContainer = Color(0xFFFFE5E3),
    onErrorContainer = Color(0xFF9B1C14),
    background = IosLight.background,
    onBackground = IosLight.label,
    surface = IosLight.background,
    onSurface = IosLight.label,
    surfaceVariant = Color(0xFFE5E5EA),
    onSurfaceVariant = IosLight.secondaryLabel,
    surfaceTint = IosLight.tint,
    inverseSurface = Color(0xFF1C1C1E),
    inverseOnSurface = Color.White,
    outline = Color(0xFFC6C6C8),
    outlineVariant = IosLight.separator,
    scrim = Color.Black,
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFE5E5EA),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = IosLight.card,
    surfaceContainer = IosLight.card,
    surfaceContainerHigh = Color(0xFFE5E5EA),
    surfaceContainerHighest = Color(0xFFD1D1D6),
)

val LinkDarkScheme: ColorScheme = darkColorScheme(
    primary = IosDark.tint,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF0B2D52),
    onPrimaryContainer = Color(0xFFCFE4FF),
    inversePrimary = IosLight.tint,
    secondary = Color(0xFF8E8E93),
    onSecondary = Color.White,
    secondaryContainer = IosDark.selected,
    onSecondaryContainer = IosDark.label,
    tertiary = IosDark.purple,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFF3A1F4D),
    onTertiaryContainer = Color(0xFFEBD1FA),
    error = IosDark.red,
    onError = Color.White,
    errorContainer = Color(0xFF4A1512),
    onErrorContainer = Color(0xFFFFB4AB),
    background = IosDark.background,
    onBackground = IosDark.label,
    surface = IosDark.background,
    onSurface = IosDark.label,
    surfaceVariant = Color(0xFF2C2C2E),
    onSurfaceVariant = IosDark.secondaryLabel,
    surfaceTint = IosDark.tint,
    inverseSurface = Color(0xFFE5E5EA),
    inverseOnSurface = Color.Black,
    outline = Color(0xFF38383A),
    outlineVariant = IosDark.separator,
    scrim = Color.Black,
    surfaceBright = Color(0xFF2C2C2E),
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color(0xFF0D0D0F),
    surfaceContainerLow = IosDark.card,
    surfaceContainer = IosDark.card,
    surfaceContainerHigh = Color(0xFF2C2C2E),
    surfaceContainerHighest = Color(0xFF3A3A3C),
)

/** iOS's rounder corners: chips 10 dp, controls 14, cards 22, grouped lists 26, sheets 38. */
val LinkShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(38.dp),
)

val LocalLinkColors = staticCompositionLocalOf { linkColors(IosLight) }
val LocalIosColors = staticCompositionLocalOf { IosLight }

/** Link's extra colour roles and the iOS tokens, next to [MaterialTheme.colorScheme]. */
object LinkTheme {
    val colors: LinkColors
        @Composable @ReadOnlyComposable get() = LocalLinkColors.current

    val ios: IosColors
        @Composable @ReadOnlyComposable get() = LocalIosColors.current
}

/**
 * This phone's colour choice (This phone › Colours, AppPrefs.wallpaperColours): Link blue (the
 * default) or the wallpaper's accent. Every window of the app follows it at once.
 */
object ColourChoice {
    var wallpaper: Boolean by mutableStateOf(false)
}

/** The wallpaper's accent on design B's neutrals: only the blue (and the assistant's purple) change. */
private fun withWallpaper(base: ColorScheme, wall: ColorScheme): ColorScheme = base.copy(
    primary = wall.primary,
    onPrimary = wall.onPrimary,
    primaryContainer = wall.primaryContainer,
    onPrimaryContainer = wall.onPrimaryContainer,
    inversePrimary = wall.inversePrimary,
    secondaryContainer = wall.secondaryContainer,
    onSecondaryContainer = wall.onSecondaryContainer,
    tertiary = wall.tertiary,
    onTertiary = wall.onTertiary,
    tertiaryContainer = wall.tertiaryContainer,
    onTertiaryContainer = wall.onTertiaryContainer,
    surfaceTint = wall.primary,
)

/**
 * Design B in light or dark ([darkTheme]); with [dynamicColor] the accent is the wallpaper's
 * (minSdk 34 always has it) on the same grey and white. Tests pass [dynamicColor] = false so
 * screenshots don't depend on a wallpaper, or a made-up [wallpaper] scheme in its place.
 */
@Composable
fun LinkTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = ColourChoice.wallpaper,
    /** With [dynamicColor]: the wallpaper's scheme to use instead of this phone's (tests). */
    wallpaper: ColorScheme? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val base = if (darkTheme) LinkDarkScheme else LinkLightScheme
    val scheme = if (dynamicColor) {
        withWallpaper(base, wallpaper ?: if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context))
    } else {
        base
    }
    val ios = (if (darkTheme) IosDark else IosLight).let {
        if (dynamicColor) it.copy(tint = scheme.primary, onTint = scheme.onPrimary, selected = scheme.secondaryContainer) else it
    }
    val link = linkColors(ios)
    CompositionLocalProvider(LocalLinkColors provides link, LocalIosColors provides ios) {
        MaterialTheme(colorScheme = scheme, shapes = LinkShapes, typography = LinkTypography, content = content)
    }
}
