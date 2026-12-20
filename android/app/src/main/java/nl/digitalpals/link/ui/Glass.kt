package nl.digitalpals.link.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Design B's frosted glass (docs/design/android-design-b): what floats over the page (the tab bar,
 * the keypad orb, the round buttons at the top and the call buttons) blurs what scrolls under it,
 * with Haze (dev.chrisbanes.haze) on Android's own RenderEffect blur.
 *
 * A screen with glass over content gives that content to [glassBackdrop] and provides its [Glass]
 * in [LocalGlass]; every [GlassSurface] below reads it. Without one, without blur (Robolectric,
 * battery saver, Android before 12) glass is a solid, readable surface of the same shape.
 */

/** One backdrop that glass blurs. Make it with [rememberGlass]. */
@Stable
class Glass internal constructor(blur: Boolean) {
    internal val haze = HazeState(initialBlurEnabled = blur)

    /** Whether glass blurs now: false on battery saver and under Robolectric. */
    var blur: Boolean by mutableStateOf(blur)
        internal set
}

/** The [Glass] that [GlassSurface]s blur; null draws them solid (nothing is behind them to blur). */
val LocalGlass = staticCompositionLocalOf<Glass?> { null }

private val isRobolectric: Boolean = Build.FINGERPRINT == "robolectric"

/**
 * Whether this device blurs glass now: Android 12 and later, not in a preview or under Robolectric,
 * and not while battery saver is on (it follows the switch).
 */
@Composable
fun rememberGlassBlur(): Boolean {
    if (LocalInspectionMode.current || isRobolectric) return false
    val context = LocalContext.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    var saver by remember { mutableStateOf(power?.isPowerSaveMode == true) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                saver = power?.isPowerSaveMode == true
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        saver = power?.isPowerSaveMode == true
        onDispose { context.unregisterReceiver(receiver) }
    }
    return !saver && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
}

/** A backdrop for glass, kept for the screen's life and following battery saver. */
@Composable
fun rememberGlass(): Glass {
    val blur = rememberGlassBlur()
    val glass = remember { Glass(blur) }
    glass.blur = blur
    glass.haze.blurEnabled = blur
    return glass
}

/** Marks this content as what [glass] blurs (only while it blurs: a solid glass needs no backdrop). */
fun Modifier.glassBackdrop(glass: Glass?): Modifier = if (glass != null && glass.blur) this.hazeSource(glass.haze) else this

/** Where glass sits: on the page (light or dark), or on a call's poster ([Poster]: white glass on colour). */
enum class GlassTone { Page, Poster }

/**
 * A floating glass surface in [shape]: a frosted, translucent fill over [LocalGlass]'s backdrop,
 * a hairline, a top highlight and (on the page) a soft shadow. Solid when nothing blurs.
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    tone: GlassTone = GlassTone.Page,
    shadow: Boolean = tone == GlassTone.Page,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val ios = LinkTheme.ios
    val glass = LocalGlass.current
    val poster = tone == GlassTone.Poster
    val blur = glass != null && glass.blur
    // Over a blurred backdrop: the board's `.tabbar` (light), iOS's dark material, `.gd` on posters.
    val frosted = when {
        poster -> Color.White.copy(alpha = 0.16f)
        ios.dark -> Color(0xFF1C1C1E).copy(alpha = 0.66f)
        else -> Color(0xFFFCFCFE).copy(alpha = 0.66f)
    }
    // Without blur: opaque on the page; on a poster, white a little stronger (its white text stays readable).
    val solid = when {
        poster -> Color.White.copy(alpha = 0.22f)
        ios.dark -> Color(0xFF2C2C2E)
        else -> Color(0xFFFBFBFD)
    }
    val hairline = when {
        poster -> Color.White.copy(alpha = 0.16f)
        ios.dark -> Color.White.copy(alpha = 0.10f)
        else -> Color.Black.copy(alpha = 0.08f)
    }
    val highlight = when {
        poster -> Color.White.copy(alpha = 0.28f)
        ios.dark -> Color.White.copy(alpha = 0.08f)
        else -> Color.White.copy(alpha = 0.95f)
    }
    Box(
        modifier
            .then(
                if (shadow) {
                    Modifier.shadow(12.dp, shape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = if (ios.dark) 0.5f else 0.18f))
                } else {
                    Modifier
                },
            )
            .clip(shape)
            .then(
                if (blur) {
                    Modifier.hazeEffect(
                        glass!!.haze,
                        HazeStyle(
                            backgroundColor = if (poster) Color.Black else ios.background,
                            tint = HazeTint(frosted),
                            blurRadius = if (poster) 22.dp else 20.dp,
                            noiseFactor = 0f,
                        ),
                    )
                } else {
                    Modifier.background(solid)
                },
            )
            .border(0.5.dp, hairline, shape)
            .border(1.dp, Brush.verticalGradient(0f to highlight, 0.35f to Color.Transparent), shape),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/**
 * A round glass button (the board's `.gb`): [icon] in a [size] circle, 48 dp to touch. [selected]
 * is a state TalkBack reads (This phone open, as the rail's was): true fills it with the tint; null
 * for a button that is never selected. [filled] is the tint fill alone (a Done). On a poster use
 * [GlassTone.Poster].
 */
@Composable
fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onClickLabel: String? = null,
    size: Dp = 44.dp,
    iconSize: Dp = 22.dp,
    selected: Boolean? = null,
    filled: Boolean = selected == true,
    enabled: Boolean = true,
    tone: GlassTone = GlassTone.Page,
) {
    val ios = LinkTheme.ios
    Box(
        modifier
            .size(maxOf(size, 48.dp))
            .clickable(
                interactionSource = null,
                indication = ripple(bounded = false, radius = size / 2),
                enabled = enabled,
                role = Role.Button,
                onClickLabel = onClickLabel,
                onClick = onClick,
            )
            .semantics {
                if (contentDescription != null) this.contentDescription = contentDescription
                if (selected != null) this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        val fg = when {
            filled -> ios.onTint
            tone == GlassTone.Poster -> Color.White
            !enabled -> ios.tertiaryLabel
            else -> ios.label
        }
        if (filled) {
            Box(
                Modifier
                    .size(size)
                    .shadow(8.dp, CircleShape, spotColor = ios.tint.copy(alpha = 0.5f))
                    .clip(CircleShape)
                    .background(ios.tint),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(iconSize)) }
        } else {
            GlassSurface(Modifier.size(size), CircleShape, tone) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(iconSize))
            }
        }
    }
}

/**
 * A glass capsule (the board's `.shared` and the call chips): [content] in a row, 36 dp tall
 * (32 dp [compact]), with an optional [onClick].
 */
@Composable
fun GlassPill(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    tone: GlassTone = GlassTone.Page,
    compact: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(50)
    GlassSurface(modifier, shape = shape, tone = tone) {
        Row(
            Modifier
                .heightIn(min = if (compact) 32.dp else 36.dp)
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick) else Modifier)
                .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}
