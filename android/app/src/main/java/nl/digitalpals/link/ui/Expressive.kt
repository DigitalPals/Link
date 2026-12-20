package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * The grouped lists and controls every page is built from, in design B (docs/design/android-design-b):
 * iOS 26's inset grouped lists (one rounded white group, rows split by an inset hairline), its
 * switch, Control Center tiles, coloured icon squares and the round This phone button.
 * The names and parameters stay those of the redesign, so pages built on them change look alone.
 */

/** A grouped list's sizes: 26 dp outside corners, square inside, no gap (a hairline instead). */
object Seg {
    val Outer: Dp = Kit.GroupCorner
    val Inner: Dp = 0.dp
    val Gap: Dp = 0.dp

    /** The usual side margin of groups, cards and tiles on a page. */
    val Side: Dp = 16.dp
}

/**
 * The shape of row [index] of [count] in a group: the first rounded on top, the last at the
 * bottom, a single one all round. It knows its place, so a row can draw the hairline above it.
 */
class SegShape(val index: Int, val count: Int) : Shape {
    private val shape = RoundedCornerShape(
        topStart = if (index == 0) Seg.Outer else Seg.Inner,
        topEnd = if (index == 0) Seg.Outer else Seg.Inner,
        bottomStart = if (index == count - 1) Seg.Outer else Seg.Inner,
        bottomEnd = if (index == count - 1) Seg.Outer else Seg.Inner,
    )

    /** A row under another one: it has a hairline on top. */
    val follows: Boolean get() = index > 0

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        shape.createOutline(size, layoutDirection, density)

    override fun equals(other: Any?): Boolean = other is SegShape && other.index == index && other.count == count

    override fun hashCode(): Int = index * 31 + count
}

/** Row [index] of [count]: the first rounded on top, the last at the bottom, a single one all round. */
fun segShape(index: Int, count: Int): Shape = SegShape(index, count)

/**
 * The hairline over a row that follows another in its group, from [inset] to the end; drawn over
 * the row's content. For custom rows; [SegItem] draws its own.
 */
fun Modifier.rowSeparator(show: Boolean, color: Color, inset: Dp = 16.dp): Modifier =
    if (!show) {
        this
    } else {
        drawWithContent {
            drawContent()
            val h = 0.5.dp.toPx()
            drawRect(color, topLeft = Offset(inset.toPx(), 0f), size = Size(size.width - inset.toPx(), h))
        }
    }

/** The same for a row in [shape]: a hairline when it is a [SegShape] row under another. */
fun Modifier.rowSeparator(shape: Shape, color: Color, inset: Dp = 16.dp): Modifier =
    rowSeparator((shape as? SegShape)?.follows == true, color, inset)

/** Collects a group's rows, so each gets its place's shape (rows can be left out by condition). */
class SegBuilder {
    internal val rows = ArrayList<@Composable (Shape) -> Unit>()

    fun row(content: @Composable (Shape) -> Unit) {
        rows += content
    }
}

/** A grouped list: the rows [build] adds in one rounded group, split by hairlines; nothing when it adds none. */
@Composable
fun SegGroup(modifier: Modifier = Modifier, side: Dp = Seg.Side, build: SegBuilder.() -> Unit) {
    val rows = SegBuilder().apply(build).rows
    if (rows.isEmpty()) return
    Column(modifier.padding(horizontal = side).fillMaxWidth().clip(RoundedCornerShape(Seg.Outer))) {
        rows.forEachIndexed { i, r -> r(segShape(i, rows.size)) }
    }
}

/** The colour rows sit on: white groups (dark grey in dark mode); a page can give its own. */
val LocalCardColor = compositionLocalOf<Color?> { null }

@Composable
fun cardColor(): Color = LocalCardColor.current ?: MaterialTheme.colorScheme.surfaceContainerLow

/** The square's colour for a row's [iconTint]: grey for the default, else that colour. */
@Composable
private fun squareColor(iconTint: Color): Color =
    if (iconTint == MaterialTheme.colorScheme.onSurfaceVariant) LinkTheme.ios.gray else iconTint

/**
 * One row of a grouped list (the board's `.row`): a coloured icon square ([icon] in [iconTint]'s
 * colour, grey by default) or a [leading] slot, a title and a line, [below] them, and an end slot
 * ([Chevron], a value, a switch). [onClick] makes it a button; [selected] tints it (unfolded, the
 * row whose page is open). A row under another in its group draws the inset hairline above it.
 */
@Composable
fun SegItem(
    title: String,
    shape: Shape,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    selected: Boolean = false,
    minHeight: Dp = Kit.RowMin,
    leading: (@Composable () -> Unit)? = null,
    below: (@Composable ColumnScope.() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val ios = LinkTheme.ios
    val start = 16.dp
    var textStart by remember { mutableFloatStateOf(-1f) }
    val follows = (shape as? SegShape)?.follows == true && !selected
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) colors.secondaryContainer else cardColor())
            .drawBehind {
                if (follows && textStart >= 0f) {
                    val x = start.toPx() + textStart
                    drawRect(ios.separator, topLeft = Offset(x, 0f), size = Size(size.width - x, 0.5.dp.toPx()))
                }
            }
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier)
            .heightIn(min = minHeight)
            .padding(start = start, end = 14.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when {
            leading != null -> leading()
            icon != null -> IconSquare(icon, container = squareColor(iconTint))
        }
        Column(Modifier.weight(1f).onPlaced { textStart = it.positionInParent().x }) {
            Text(
                title,
                style = IosType.body,
                color = if (selected) colors.onSecondaryContainer else titleColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = IosType.subheadline,
                    color = subtitleColor,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            below?.invoke(this)
        }
        trailing?.invoke()
    }
}

/** The chevron at a row's end: it opens a page (iOS's grey ›). */
@Composable
fun Chevron() {
    Icon(
        Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = LinkTheme.ios.tertiaryLabel,
        modifier = Modifier.size(24.dp),
    )
}

/** A row with a switch (the whole row toggles); [pending] spins in the thumb while the change is on its way. */
@Composable
fun SegSwitch(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    pending: Boolean = false,
    /** Kept for the callers: the assistant's switches are blue like the rest (design B). */
    @Suppress("UNUSED_PARAMETER") assistant: Boolean = false,
    /** Dimmed while it can't change; [pending] keeps it bright (the choice shows as made). */
    dimWhenOff: Boolean = true,
    /** The icon square's colour (grey by default), as on [SegItem]. */
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    SegItem(
        title = title,
        shape = shape,
        subtitle = subtitle,
        subtitleColor = subtitleColor,
        icon = icon,
        iconTint = iconTint,
        modifier = modifier
            .clip(shape)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .alpha(if (enabled || pending || !dimWhenOff) 1f else 0.38f),
        trailing = { LinkSwitch(checked, pending) },
    )
}

/** The iOS switch, display only (the row toggles): blue when on. [assistant] is kept for callers. */
@Composable
fun LinkSwitch(checked: Boolean, pending: Boolean = false, @Suppress("UNUSED_PARAMETER") assistant: Boolean = false) {
    IosSwitch(checked, pending = pending)
}

/**
 * A group's header. By default iOS's small grey header over a settings group (the board's
 * `.gh.sm`); [big] makes it the bold black section title of a tab (“Favourites”, “Your setup”).
 * A note ([aside]) or a blue action ([action], “Edit”, “All”) sits at its end.
 */
@Composable
fun GroupLabel(
    text: String,
    modifier: Modifier = Modifier,
    aside: String? = null,
    asideColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** Kept for the callers: every small header is grey now. */
    @Suppress("UNUSED_PARAMETER") plain: Boolean = false,
    action: String? = null,
    actionEnabled: Boolean = true,
    onAction: (() -> Unit)? = null,
    actionLabel: String? = null,
    big: Boolean = false,
) {
    val ios = LinkTheme.ios
    Row(
        modifier
            .fillMaxWidth()
            .padding(
                start = if (big) Kit.TextSide else Seg.Side + 16.dp,
                end = if (big) 12.dp else Seg.Side + 8.dp,
                top = if (big) 20.dp else 18.dp,
                bottom = if (big) 8.dp else 7.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = if (big) IosType.title3.copy(fontWeight = FontWeight.Bold) else IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = if (big) ios.label else ios.secondaryLabel,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (aside != null) {
            Text(aside, style = IosType.footnote, color = asideColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (action != null && onAction != null) {
            Text(
                action,
                style = if (big) IosType.body else IosType.subheadline,
                color = if (actionEnabled) MaterialTheme.colorScheme.primary else ios.tertiaryLabel,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = actionEnabled, role = Role.Button, onClickLabel = actionLabel, onClick = onAction)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }
}

/** On a shared page: “Shared · changes reach all phones”, a small blue capsule. */
@Composable
fun SharedChip(modifier: Modifier = Modifier) {
    val tint = MaterialTheme.colorScheme.primary
    Row(
        modifier
            .padding(start = Kit.TextSide, bottom = 12.dp)
            .heightIn(min = 30.dp)
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.12f))
            .padding(start = 9.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Rounded.Devices, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Text(SHARED_CHIP, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = tint)
    }
}

const val SHARED_CHIP = "Shared · changes reach all phones"

/** A tone's colour: the tint for OK (never green), orange to check, red for a problem, grey unknown. */
@Composable
private fun toneColor(tone: Tone): Color {
    val ios = LinkTheme.ios
    return when (tone) {
        Tone.GOOD -> MaterialTheme.colorScheme.primary
        Tone.WARN -> ios.orange
        Tone.BAD -> ios.red
        Tone.NONE -> ios.gray
    }
}

/** A small health chip (This phone's header, the Server's checks): a white capsule with a dot of the tone's colour. */
@Composable
fun HealthChip(text: String, tone: Tone, modifier: Modifier = Modifier) {
    DotChip(text, toneColor(tone), modifier)
}

/** The same Settings gear on each tab. */
@Composable
fun SettingsButton(onClick: () -> Unit, modifier: Modifier = Modifier, selected: Boolean? = null) {
    GlassIconButton(
        icon = Icons.Filled.Settings,
        contentDescription = SETTINGS,
        onClick = onClick,
        modifier = modifier,
        onClickLabel = "Open Settings",
        selected = selected,
    )
}

const val THIS_PHONE = "This phone"

/**
 * The summary under a call: the assistant's soft purple card with its sparkle, or a grey box for
 * a transcript's summary. [container] overrides the background.
 */
@Composable
fun SummaryBox(text: String, assistant: Boolean, modifier: Modifier = Modifier, container: Color? = null) {
    val ios = LinkTheme.ios
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .clip(shape)
            .then(
                when {
                    container != null -> Modifier.background(container)
                    assistant && !ios.dark -> Modifier.background(Brush.linearGradient(listOf(Color(0xFFF5EEFF), Color(0xFFFBF8FF))))
                    assistant -> Modifier.background(ios.purple.copy(alpha = 0.16f))
                    else -> Modifier.background(ios.fill)
                },
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            Icons.Rounded.AutoAwesome,
            contentDescription = null,
            tint = if (assistant) ios.purple else ios.secondaryLabel,
            modifier = Modifier.padding(top = 1.dp).size(16.dp),
        )
        Text(text, style = IosType.subheadline, color = ios.label)
    }
}

/**
 * A coloured icon square (iOS Settings): [icon] in white on [container] (grey by default; on the
 * tint, the on-tint colour), [size] 30 dp with 8 dp corners in a row; larger for a page's head
 * (58–68 dp). [content] overrides the glyph's colour.
 */
@Composable
fun IconSquare(icon: ImageVector, modifier: Modifier = Modifier, size: Dp = Kit.IconSize, container: Color? = null, content: Color? = null) {
    val ios = LinkTheme.ios
    val bg = container ?: ios.gray
    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.27f))
            .background(bg)
            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.2f), Color.White.copy(alpha = 0f)))),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = content ?: if (bg == ios.tint) ios.onTint else Color.White, modifier = Modifier.size(size * 0.62f))
    }
}

/** A tab's or page's cards at their usual colour, with [content] given a card colour of its own. */
@Composable
fun ProvideCardColor(color: Color?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalCardColor provides color, content = content)
}

/** The Link tab's icon: the app icon's two interlocking links, as one colour. */
val LinkGlyph: ImageVector by lazy {
    ImageVector.Builder(
        name = "LinkGlyph",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 384f,
        viewportHeight = 384f,
    ).addGroup(translationX = -64f, translationY = -64f)
        .addPath(
            pathData = PathParser().parsePathString(
                "M341 184L352 184Q387.62 184 412.81 209.19Q438 234.38 438 270L438 418Q438 426.28 432.14 432.14Q426.28 438 418 438L270 438" +
                    "Q234.38 438 209.19 412.81Q184 387.62 184 352L184 270Q184 236.41 206.76 211.72Q229.52 187.02 263 184.29L263 236.73" +
                    "Q251.2 239.21 243.6 248.58Q236 257.94 236 270L236 352Q236 366.08 245.96 376.04Q255.92 386 270 386L386 386L386 270" +
                    "Q386 255.92 376.04 245.96Q366.08 236 352 236L341 236Z",
            ).toNodes(),
            fill = SolidColor(Color.Black),
        )
        .addPath(
            pathData = PathParser().parsePathString(
                "M171 328L94 328Q85.72 328 79.86 322.14Q74 316.28 74 308L74 160Q74 124.38 99.19 99.19Q124.38 74 160 74L242 74" +
                    "Q277.62 74 302.81 99.19Q328 124.38 328 160L328 242Q328 275.59 305.24 300.28Q282.48 324.98 249 327.71L249 275.27" +
                    "Q260.8 272.79 268.4 263.42Q276 254.06 276 242L276 160Q276 145.92 266.04 135.96Q256.08 126 242 126L160 126" +
                    "Q145.92 126 135.96 135.96Q126 145.92 126 160L126 276L171 276Z",
            ).toNodes(),
            fill = SolidColor(Color.Black),
        )
        .clearGroup()
        .build()
}
