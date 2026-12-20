package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Design B's call controls (docs/design/android-design-b, the board's `.cb`): round buttons on the
 * caller's poster with a white label under each. Glass while off, white with a dark glyph while on;
 * red hangs up or declines; green only ever answers (Answer, Pick up); the assistant's is purple
 * glass. Call screens are dark posters in both themes, so these are drawn for the dark only.
 */

/** Text on a call's poster: white in three strengths, and a red that reads on it (a refused change). */
object PosterText {
    val primary: Color = Color.White
    val secondary: Color = Color.White.copy(alpha = 0.78f)
    val tertiary: Color = Color.White.copy(alpha = 0.6f)

    /** iOS's dark red, lighter: at least 7:1 on the deepest poster. */
    val error: Color = Color(0xFFFF8A80)
}

/** What fills a [CallControl]'s circle besides glass. */
enum class ControlFill {
    /** Mute, Keypad, Speaker, Message, Transcribe: glass, white while on. */
    Glass,

    /** End, Decline. */
    Red,

    /** Answer and Pick up: answering a call, the only green. */
    Green,

    /** Return to call: blue, the accent (going back isn't answering). */
    Blue,

    /** Send to the assistant: the assistant's purple glass. */
    Assistant,
}

/**
 * One round call control (the board's `.cb`): [icon] in a [size] circle ([width] wider makes it a
 * pill: the half-folded End) and [label] under it. [toggle] makes it a switch for TalkBack (Mute,
 * Speaker, Transcribe), [onClick] a button; [description] is what TalkBack reads. [locked]: shown
 * on at full strength but can't be changed (Transcribe once a recorded call is connected), and
 * [lockedState] says why. Pressed, the circle lightens, as iOS's do.
 */
@Composable
fun CallControl(
    label: String?,
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier,
    on: Boolean = false,
    enabled: Boolean = true,
    size: Dp = 76.dp,
    width: Dp = size,
    fill: ControlFill = ControlFill.Glass,
    locked: Boolean = false,
    lockedState: String? = null,
    onClick: (() -> Unit)? = null,
    toggle: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val action = if (toggle != null) {
        Modifier.toggleable(
            value = on,
            interactionSource = interaction,
            indication = null,
            enabled = enabled && !locked,
            role = Role.Switch,
            onValueChange = { toggle() },
        )
    } else {
        Modifier.clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick ?: {})
    }
    Column(
        modifier
            .widthIn(min = 48.dp)
            .then(action)
            .semantics {
                contentDescription = description
                if (locked && lockedState != null) stateDescription = lockedState
            }
            .alpha(if (enabled || locked) 1f else 0.4f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ControlFace(icon, fill, on, size, width, pressed)
        if (label != null) {
            Text(
                label,
                style = IosType.footnote.copy(fontWeight = FontWeight.Medium),
                color = PosterText.primary,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = width + 28.dp),
            )
        }
    }
}

/** The circle (or pill) of a [CallControl]. */
@Composable
private fun ControlFace(icon: ImageVector, fill: ControlFill, on: Boolean, size: Dp, width: Dp, pressed: Boolean) {
    val link = LinkTheme.colors
    val shape = RoundedCornerShape(50)
    val glyph = (size * 0.4f).coerceAtMost(32.dp)
    val white = fill == ControlFill.Glass && on
    val press = if (pressed) {
        val over = if (white) Color.Black.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.2f)
        Modifier.drawWithContent {
            drawContent()
            drawRect(over)
        }
    } else {
        Modifier
    }
    val face = Modifier.size(width = width, height = size)
    val glyphTint = if (white) Color(0xFF111111) else Color.White
    when (fill) {
        ControlFill.Glass -> if (on) {
            Box(face.clip(shape).background(Color.White).then(press), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = glyphTint, modifier = Modifier.size(glyph))
            }
        } else {
            GlassSurface(face, shape, GlassTone.Poster) {
                Box(Modifier.matchParentSize().then(press))
                Icon(icon, contentDescription = null, tint = glyphTint, modifier = Modifier.size(glyph))
            }
        }
        ControlFill.Assistant -> Box(
            face
                .shadow(12.dp, shape, spotColor = Color(0xFFAF52DE))
                .clip(shape)
                .background(Brush.linearGradient(listOf(Color(0x8CAF52DE), Color(0x805856D6))))
                .border(0.5.dp, Color.White.copy(alpha = 0.18f), shape)
                .then(press),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(glyph)) }
        else -> {
            val (c, on) = when (fill) {
                ControlFill.Red -> link.callRed to link.onCall
                ControlFill.Green -> link.callGreen to link.onCall
                else -> LinkTheme.ios.tint to LinkTheme.ios.onTint
            }
            Box(
                face
                    .shadow(14.dp, shape, spotColor = c, ambientColor = c.copy(alpha = 0.4f))
                    .clip(shape)
                    .background(c)
                    .then(press),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, contentDescription = null, tint = on, modifier = Modifier.size(glyph)) }
        }
    }
}

/**
 * End: the red circle (with [width], the half-folded screen's wide pill) and [label] under it.
 * TalkBack reads “Hang up”.
 */
@Composable
fun EndCallButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 76.dp,
    width: Dp = size,
    label: String? = "End",
) {
    CallControl(
        label = label,
        icon = Icons.Rounded.CallEnd,
        description = "Hang up",
        modifier = modifier,
        enabled = enabled,
        size = size,
        width = width,
        fill = ControlFill.Red,
        onClick = onClick,
    )
}

/**
 * A glass chip on the poster (the board's `.cchip`): the codec, the speaker the fold turned on,
 * the suspected spam label. [white] fills it white with dark text; [iconTint] colours the icon
 * alone (the spam label's orange).
 */
@Composable
fun CallChip(icon: ImageVector?, text: String, modifier: Modifier = Modifier, white: Boolean = false, iconTint: Color? = null) {
    val fg = if (white) Color(0xFF111111) else PosterText.primary
    val content: @Composable () -> Unit = {
        Row(
            Modifier.heightIn(min = 32.dp).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = iconTint ?: fg, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (white) {
        Box(modifier.clip(RoundedCornerShape(50)).background(Color.White)) { content() }
    } else {
        GlassSurface(modifier, RoundedCornerShape(50), GlassTone.Poster) { content() }
    }
}

/**
 * Transcribe for one call (contract 4.14) as a pill under the timer (the board's in-call chips):
 * glass reading “Transcribe” while off; white while on, reading “Transcribing” once the call is
 * [connected]. It can be turned on at any time; once a recorded call is connected it is [locked]
 * on (a lock in the pill; TalkBack says “On until the call ends”). TalkBack reads “Transcribe”.
 */
@Composable
fun TranscribePill(
    on: Boolean,
    locked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    connected: Boolean = false,
) {
    val active = enabled && !locked
    val label = if (on && connected) TRANSCRIBING else TranscriptRules.CALL_SWITCH
    val fg = if (on) Color(0xFF111111) else PosterText.primary
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(50)
    Box(
        modifier
            .heightIn(min = 48.dp)
            .toggleable(value = on, interactionSource = interaction, indication = null, enabled = active, role = Role.Switch, onValueChange = onChange)
            .semantics {
                contentDescription = TranscriptRules.CALL_SWITCH
                if (locked) stateDescription = TranscriptRules.CALL_LOCKED
            }
            .alpha(if (active || locked) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) {
        val row: @Composable () -> Unit = {
            Row(
                Modifier
                    .heightIn(min = 34.dp)
                    .then(if (pressed) Modifier.background(if (on) Color.Black.copy(alpha = 0.1f) else Color.White.copy(alpha = 0.18f)) else Modifier)
                    .padding(start = 12.dp, end = 14.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Rounded.Subject, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(label, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1)
                if (locked) {
                    Spacer(Modifier.width(5.dp))
                    Icon(Icons.Rounded.Lock, contentDescription = null, tint = fg.copy(alpha = 0.7f), modifier = Modifier.size(13.dp))
                }
            }
        }
        if (on) {
            Box(Modifier.clip(shape).background(Color.White)) { row() }
        } else {
            GlassSurface(shape = shape, tone = GlassTone.Poster) { row() }
        }
    }
}

/** What the Transcribe pill and control read while a connected call is recorded. */
const val TRANSCRIBING = "Transcribing"
