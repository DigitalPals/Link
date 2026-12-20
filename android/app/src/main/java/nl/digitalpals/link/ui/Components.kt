package nl.digitalpals.link.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Voicemail
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.R
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/** A column that fills the screen and scrolls when the content (say at 130 % text) is taller: weights still work. */
@Composable
fun ScrollFill(
    modifier: Modifier = Modifier,
    maxContentWidth: Dp = Dp.Unspecified,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
        val min = maxHeight
        Column(
            Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = min)
                .padding(contentPadding),
            horizontalAlignment = horizontalAlignment,
            content = content,
        )
    }
}

/**
 * The Link mark: the app icon (Interlock, docs/design/icon) as a rounded square. The
 * launcher's foreground layer is drawn at 108/72 of [size], as a launcher shows its middle
 * 72 units, so the glyph sits in the mark as it does on the home screen.
 */
@Composable
fun LinkMark(size: Dp = 40.dp, corner: Dp = 12.dp) {
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(colorResource(R.color.ic_launcher_background)),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.requiredSize(size * 1.5f),
        )
    }
}

/** The 112 dp round avatar of the call screens and the signed-out screen. */
@Composable
fun BigAvatar(icon: ImageVector, container: Color, content: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(112.dp)
            .clip(CircleShape)
            .background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(48.dp))
    }
}

/** The keypad's status chip (design README section 2). */
@Composable
fun StatusChip(status: LineStatus, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val led = when (status) {
        LineStatus.READY -> LinkTheme.colors.ok
        LineStatus.OFFLINE -> colors.outline
        LineStatus.PIN_MISMATCH -> colors.error
        LineStatus.PUSH_NOT_SET_UP -> LinkTheme.colors.onWarnContainer
        LineStatus.PAUSED -> colors.error
        LineStatus.CHECKING -> colors.outlineVariant
    }
    // Design B: a white capsule with the dot, as This phone's chips.
    Row(
        modifier
            .heightIn(min = 32.dp)
            .clip(RoundedCornerShape(50))
            .background(cardColor())
            .padding(start = 11.dp, end = 13.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(led))
        Text(status.label, style = MaterialTheme.typography.labelMedium, color = colors.onSurface)
    }
}

enum class CardTone { HIGH, OUTLINE, ERROR, WARN, OK }

/** A card tinted by [tone] (design B: 20 dp corners; white, outlined, red, orange or blue). */
@Composable
fun ToneCard(
    tone: CardTone,
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val link = LinkTheme.colors
    val (bg, fg) = when (tone) {
        CardTone.HIGH -> cardColor() to colors.onSurface
        CardTone.OUTLINE -> Color.Transparent to colors.onSurfaceVariant
        CardTone.ERROR -> colors.errorContainer to colors.onErrorContainer
        CardTone.WARN -> link.warnContainer to link.onWarnContainer
        CardTone.OK -> link.okContainer to link.onOkContainer
    }
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .then(if (tone == CardTone.OUTLINE) Modifier.border(1.dp, colors.outlineVariant, shape) else Modifier)
            .padding(padding),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides fg) {
            content()
        }
    }
}

/** An icon and a message (bold first line, then plain text) inside a [ToneCard]. */
@Composable
fun BannerText(icon: ImageVector, title: String?, body: String?) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(top = 1.dp).size(20.dp))
        Column {
            if (title != null) Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
            if (body != null) Text(body, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Grey monospace box for commands and codes. */
@Composable
fun CodeBox(text: String, modifier: Modifier = Modifier) {
    SelectionContainer {
        Text(
            text,
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, lineHeight = 18.sp),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Section header of a list (“Today”, “Connection”). */
@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, primary: Boolean = false) {
    Text(
        text,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 32.dp, end = 16.dp, top = 18.dp, bottom = 7.dp)
            .semantics { heading() },
        style = MaterialTheme.typography.labelMedium,
        color = if (primary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The mockups' `.li`: leading slot, two lines of text, trailing slot. */
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    minHeight: Dp = 60.dp,
    startPadding: Dp = 16.dp,
    trailingEndPadding: Dp = 8.dp,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier)
            .padding(start = startPadding, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (trailing != null) Box(Modifier.padding(end = trailingEndPadding)) { trailing() }
    }
}

/** A 40 dp wide leading icon in [MaterialTheme.colorScheme.onSurfaceVariant]. */
@Composable
fun LeadIcon(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Box(Modifier.width(40.dp), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = tint)
    }
}

// ---- keypad -----------------------------------------------------------------------------------

private val KEYS = listOf(
    '1' to "", '2' to "ABC", '3' to "DEF",
    '4' to "GHI", '5' to "JKL", '6' to "MNO",
    '7' to "PQRS", '8' to "TUV", '9' to "WXYZ",
    '*' to "", '0' to "+", '#' to "",
)

/**
 * Key sizes of the [DialPad]: 92 dp wide pills, 74 dp tall where there is room
 * (board 2) and down to 48 dp on a short window (the Fold's cover screen, split
 * screen); the gaps between rows shrink with them.
 */
object DialPadMetrics {
    val MAX_KEY: Dp = 74.dp
    val MIN_KEY: Dp = 48.dp
    private const val GAP_RATIO = 12f / 74f

    fun gap(key: Dp): Dp = key * GAP_RATIO

    /** The pad's height with keys [key] tall. */
    fun height(key: Dp): Dp = key * 4 + gap(key) * 3

    /** The tallest key that fits a pad [height] tall, between [MIN_KEY] and [max]. */
    fun keyFor(height: Dp, max: Dp = MAX_KEY): Dp = (height / (4 + 3 * GAP_RATIO)).coerceIn(MIN_KEY, max)
}

/**
 * The 3×4 keypad of board 2 (keys 92 dp wide and [keyHeight] tall, see
 * [DialPadMetrics]). [flat] drops the key backgrounds, as on the in-call tone pad.
 * A long press on 0 types “+” when [allowPlus] is true; with [onVoicemail], a long
 * press on 1 calls voicemail (the keypad, not the tone pad).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DialPad(
    onKey: (Char) -> Unit,
    modifier: Modifier = Modifier,
    flat: Boolean = false,
    allowPlus: Boolean = !flat,
    horizontalPadding: Dp = 40.dp,
    onVoicemail: (() -> Unit)? = null,
    keyHeight: Dp = DialPadMetrics.MAX_KEY,
) {
    val view = LocalView.current
    // Smaller digits on short keys; the letters go only when even those don't fit (large text).
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val small = keyHeight < 64.dp * fontScale
    val letters = keyHeight >= 46.dp * fontScale
    Column(modifier.padding(horizontal = horizontalPadding), verticalArrangement = Arrangement.spacedBy(DialPadMetrics.gap(keyHeight))) {
        KEYS.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { (digit, sub) ->
                    val canPlus = allowPlus && digit == '0'
                    val subLabel = if (digit == '0' && !allowPlus) "" else sub
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier
                                .size(width = 92.dp, height = keyHeight)
                                .clip(RoundedCornerShape(keyHeight / 2))
                                .background(if (flat) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh)
                                .combinedClickable(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                        onKey(digit)
                                    },
                                    onLongClick = when {
                                        canPlus -> {
                                            {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                onKey('+')
                                            }
                                        }
                                        digit == '1' && onVoicemail != null -> {
                                            {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                onVoicemail()
                                            }
                                        }
                                        else -> null
                                    },
                                    onLongClickLabel = when {
                                        canPlus -> "Type +"
                                        digit == '1' && onVoicemail != null -> "Call voicemail"
                                        else -> null
                                    },
                                )
                                .semantics { contentDescription = digit.toString() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clearAndSetSemantics { }) {
                                Text(
                                    digit.toString(),
                                    style = if (small) TextStyle(fontSize = 26.sp, lineHeight = 28.sp) else TextStyle(fontSize = 32.sp, lineHeight = 34.sp),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (!letters) {
                                    // No second line: the digit alone, centred.
                                } else if (digit == '1' && onVoicemail != null) {
                                    Icon(
                                        Icons.Filled.Voicemail,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
                                    )
                                } else {
                                    Text(
                                        subLabel.ifEmpty { " " },
                                        style = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.14.em, fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A dial pad that takes the height its parent gives it (see [PadLayout]): keys as
 * tall as fit, between [DialPadMetrics.MIN_KEY] and [maxKey]. [allowPlus] as [DialPad]'s:
 * off on a call's tone pad, where '+' is no tone.
 */
@Composable
fun FittedDialPad(
    onKey: (Char) -> Unit,
    modifier: Modifier = Modifier,
    flat: Boolean = false,
    allowPlus: Boolean = !flat,
    onVoicemail: (() -> Unit)? = null,
    maxKey: Dp = DialPadMetrics.MAX_KEY,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val key = if (constraints.hasBoundedHeight) DialPadMetrics.keyFor(maxHeight, maxKey) else maxKey
        DialPad(onKey = onKey, flat = flat, allowPlus = allowPlus, onVoicemail = onVoicemail, keyHeight = key)
    }
}

/**
 * The keypad screens' column (the keypad, the in-call tone pad): [header] at the
 * top, then [body] (the number) at most [topGap] below it, the dial pad as large as
 * the height left allows, and [footer] (the call row) at the bottom. On a short
 * window (the Fold's cover screen) the gap and the keys shrink first, so the
 * footer always stays on screen; only when even the smallest keys don't fit (very
 * large text) does the column grow past [viewport] and scroll.
 *
 * [flexible] (the keypad's suggestions) sits between header and body and gets what
 * is left above the smallest pad; it scrolls itself when that is less than it needs.
 * [background] is laid out under everything above the pad (the keypad's long-press
 * to paste). The pad slot is measured at its exact height: use [FittedDialPad].
 */
@Composable
fun PadLayout(
    viewport: Dp,
    header: @Composable () -> Unit,
    body: @Composable () -> Unit,
    pad: @Composable () -> Unit,
    footer: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    topGap: Dp = 0.dp,
    minTopGap: Dp = 8.dp,
    minPadGap: Dp = 16.dp,
    flexibleGap: Dp = 18.dp,
    maxKey: Dp = DialPadMetrics.MAX_KEY,
    flexible: (@Composable () -> Unit)? = null,
    background: @Composable () -> Unit = {},
) {
    androidx.compose.ui.layout.Layout(
        contents = listOf(background, header, flexible ?: {}, body, pad, footer),
        modifier = modifier,
    ) { slots, constraints ->
        val (bgM, headerM, flexM, bodyM, padM) = slots
        val footerM = slots[5]
        val w = constraints.maxWidth
        val loose = androidx.compose.ui.unit.Constraints(maxWidth = w)
        val headerP = headerM.map { it.measure(loose) }
        val bodyP = bodyM.map { it.measure(loose) }
        val footerP = footerM.map { it.measure(loose) }
        val headerH = headerP.sumOf { it.height }
        val bodyH = bodyP.sumOf { it.height }
        val footerH = footerP.sumOf { it.height }
        val vp = viewport.roundToPx()
        val padMin = DialPadMetrics.height(DialPadMetrics.MIN_KEY).roundToPx()
        val padMax = DialPadMetrics.height(maxKey).roundToPx()
        val gapTopMin = minTopGap.roundToPx()
        val gapPadMin = minPadGap.roundToPx()
        val hasFlex = flexible != null && flexM.isNotEmpty()
        val flexGap = if (hasFlex) flexibleGap.roundToPx() else 0
        val free = vp - headerH - bodyH - footerH - gapTopMin - gapPadMin
        val flexP = if (hasFlex) {
            val room = (free - padMin - flexGap).coerceAtLeast(0)
            flexM.map { it.measure(androidx.compose.ui.unit.Constraints(maxWidth = w, maxHeight = room)) }
        } else {
            emptyList()
        }
        val flexH = flexP.sumOf { it.height }
        val padH = (free - flexH - flexGap).coerceIn(padMin, padMax)
        val padP = padM.map { it.measure(androidx.compose.ui.unit.Constraints(maxWidth = w, minHeight = padH, maxHeight = padH)) }
        val rest = (free - flexH - flexGap - padH).coerceAtLeast(0)
        val extraTop = if (hasFlex) 0 else (topGap.roundToPx() - gapTopMin).coerceIn(0, rest)
        val gapTop = gapTopMin + extraTop
        val gapPad = gapPadMin + rest - extraTop
        val total = headerH + gapTop + flexH + flexGap + bodyH + gapPad + padH + footerH
        val height = maxOf(total, vp, constraints.minHeight)
        val padTop = height - footerH - padH
        val bgP = bgM.map { it.measure(androidx.compose.ui.unit.Constraints.fixed(w, padTop.coerceAtLeast(0))) }
        layout(w, height) {
            bgP.forEach { it.place(0, 0) }
            var y = 0
            fun stack(ps: List<androidx.compose.ui.layout.Placeable>) {
                ps.forEach {
                    it.place((w - it.width) / 2, y)
                    y += it.height
                }
            }
            stack(headerP)
            y += gapTop
            stack(flexP)
            y += flexGap
            stack(bodyP)
            y = padTop
            stack(padP)
            stack(footerP)
        }
    }
}

/** The 96×64 call button (the tint: green only answers a call) and the red hang-up button. */
@Composable
fun CallPill(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    hangUp: Boolean = false,
) {
    val link = LinkTheme.colors
    val off = MaterialTheme.colorScheme.onSurface
    Box(
        modifier
            .size(width = 96.dp, height = 64.dp)
            .clip(RoundedCornerShape(32.dp))
            .background(if (!enabled) off.copy(alpha = 0.12f) else if (hangUp) link.callRed else link.dial)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (hangUp) Icons.Filled.CallEnd else Icons.Filled.Call,
            contentDescription = null,
            tint = if (!enabled) off.copy(alpha = 0.38f) else if (hangUp) link.onCall else link.onDial,
            modifier = Modifier.size(if (hangUp) 36.dp else 32.dp),
        )
    }
}

/** Answer and decline: a 76 dp circle with a label under it (board 4). */
@Composable
fun RoundCallButton(
    label: String,
    icon: ImageVector,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** The icon's colour on [color]. */
    iconColor: Color = LinkTheme.colors.onCall,
) {
    val off = MaterialTheme.colorScheme.onSurface
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(76.dp)
                .clip(CircleShape)
                .background(if (enabled) color else off.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = if (enabled) iconColor else off.copy(alpha = 0.38f), modifier = Modifier.size(36.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else off.copy(alpha = 0.5f),
        )
    }
}

// ---- overlays -----------------------------------------------------------------------------------
// Dialogs and sheets are drawn inside the layout, over a scrim, as in the mockups. That keeps
// them in the same window as the screen (so screenshot tests see them) while the content
// behind is hidden from accessibility services.

@Composable
private fun scrimColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color.Black.copy(alpha = 0.55f) else Color.Black.copy(alpha = 0.28f)

/** Draws [content], and [overlay] over it with a scrim; the content behind is hidden from TalkBack. */
@Composable
fun OverlayHost(
    overlay: (@Composable () -> Unit)?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier.fillMaxSize()) {
        Box(if (overlay != null) Modifier.fillMaxSize().clearAndSetSemantics { } else Modifier.fillMaxSize()) { content() }
        if (overlay != null) {
            BackHandler(onBack = onDismiss)
            Box(
                Modifier
                    .fillMaxSize()
                    .background(scrimColor())
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = "Close",
                        onClick = onDismiss,
                    ),
            )
            overlay()
        }
    }
}

/**
 * An iOS alert, drawn in the layout (use inside [OverlayHost]): a rounded card with the [title]
 * and [body] centred ([centered] = false keeps a long body, such as a list, at the start), then
 * a hairline and the [actions] side by side as equal cells (one under the other when there are
 * more than two or they don't fit). Actions are [AlertButton]s, or Material TextButtons.
 */
@Composable
fun LinkDialog(
    title: String,
    modifier: Modifier = Modifier,
    centered: Boolean = true,
    actions: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    val ios = LinkTheme.ios
    val shape = RoundedCornerShape(30.dp)
    Box(modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .shadow(24.dp, shape, spotColor = Color.Black.copy(alpha = 0.3f))
                .clip(shape)
                .background(if (ios.dark) Color(0xFF2C2C2E) else Color.White)
                .semantics { paneTitle = title },
        ) {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 18.dp),
                horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
            ) {
                Text(
                    title,
                    style = IosType.headline,
                    color = ios.label,
                    textAlign = if (centered) TextAlign.Center else TextAlign.Start,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.material3.LocalContentColor provides ios.label,
                    androidx.compose.material3.LocalTextStyle provides IosType.subheadline.copy(textAlign = if (centered) TextAlign.Center else TextAlign.Start),
                ) {
                    body()
                }
            }
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(ios.separator))
            AlertActions(ios.separator, actions)
        }
    }
}

/** Where an alert's hairlines go between its actions; written by the layout, read when drawing. */
private class AlertLines {
    var vertical: Boolean = false
    var at: IntArray = IntArray(0)
}

/** The alert's actions as equal cells with hairlines between: side by side when two fit, else stacked. */
@Composable
private fun AlertActions(separator: Color, actions: @Composable RowScope.() -> Unit) {
    val lines = remember { AlertLines() }
    Row(Modifier.fillMaxWidth()) {
        val scope = this
        androidx.compose.ui.layout.Layout(
            content = { scope.actions() },
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    drawContent()
                    val hair = 0.5.dp.toPx()
                    lines.at.forEach { p ->
                        if (lines.vertical) {
                            drawRect(separator, topLeft = androidx.compose.ui.geometry.Offset(p.toFloat(), 0f), size = androidx.compose.ui.geometry.Size(hair, size.height))
                        } else {
                            drawRect(separator, topLeft = androidx.compose.ui.geometry.Offset(0f, p.toFloat()), size = androidx.compose.ui.geometry.Size(size.width, hair))
                        }
                    }
                },
        ) { measurables, constraints ->
            val w = constraints.maxWidth
            val n = measurables.size
            val minH = 48.dp.roundToPx()
            if (n == 0) return@Layout layout(w, 0) {}
            val cell = w / n
            val side = n <= 2 && measurables.all { it.maxIntrinsicWidth(minH) <= cell }
            if (side) {
                val placed = measurables.mapIndexed { i, m ->
                    val cw = if (i == n - 1) w - cell * (n - 1) else cell
                    m.measure(androidx.compose.ui.unit.Constraints(minWidth = cw, maxWidth = cw, minHeight = minH))
                }
                val h = placed.maxOf { it.height }
                lines.vertical = true
                lines.at = IntArray(n - 1) { (it + 1) * cell }
                layout(w, h) {
                    var x = 0
                    placed.forEach {
                        it.place(x, (h - it.height) / 2)
                        x += it.width
                    }
                }
            } else {
                val placed = measurables.map { it.measure(androidx.compose.ui.unit.Constraints(minWidth = w, maxWidth = w, minHeight = minH)) }
                var y = 0
                lines.vertical = false
                lines.at = IntArray(n - 1) { i -> placed.take(i + 1).sumOf { it.height } }
                layout(w, placed.sumOf { it.height }) {
                    placed.forEach {
                        it.place(0, y)
                        y += it.height
                    }
                }
            }
        }
    }
}

/**
 * A modal sheet, drawn in the layout (use inside [OverlayHost]): a grabber, big top corners, the
 * page grey with white groups in it, and its [title] centred on top.
 */
@Composable
fun LinkSheet(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val ios = LinkTheme.ios
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 38.dp, topEnd = 38.dp))
                .background(ios.background)
                // As Surface: a tap anywhere on the sheet, the navigation bar's strip too, stays on
                // it instead of reaching the backdrop, which closes it.
                .pointerInput(Unit) {}
                .semantics { paneTitle = title },
        ) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 22.dp),
            ) {
                SheetGrabber(Modifier.align(Alignment.CenterHorizontally))
                Text(
                    title,
                    style = IosType.headline,
                    color = ios.label,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = 14.dp)
                        .semantics { heading() },
                )
                content()
            }
        }
    }
}

/** A grey bar for the loading skeleton. */
@Composable
fun SkeletonBar(width: Dp, modifier: Modifier = Modifier, height: Dp = 12.dp) {
    Box(
        modifier
            .size(width = width, height = height)
            .clip(RoundedCornerShape(height / 2))
            .background(LinkTheme.ios.fill),
    )
}

/** Centred text block used by empty states. */
@Composable
fun EmptyState(icon: ImageVector, title: String, modifier: Modifier = Modifier, body: String? = null) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = LinkTheme.ios.tertiaryLabel, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(16.dp))
        Text(title, style = IosType.title3, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
        if (body != null) {
            Spacer(Modifier.height(6.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

/** The unseen dot on a recents avatar. */
@Composable
fun UnseenDot(modifier: Modifier = Modifier) {
    Box(
        modifier
            .offset(x = 2.dp, y = (-2).dp)
            .size(12.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .padding(2.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.error),
    )
}
