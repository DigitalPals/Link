package nl.digitalpals.link.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBackIosNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/*
 * Design B's kit (docs/design/android-design-b): the iOS 26 / ColorOS 17 pieces that pages are
 * built from. The grouped list itself is SegGroup / SegItem (Expressive.kt), restyled in place;
 * glass is in Glass.kt. Sizes are iOS's in dp and sp, not the board's px.
 */

/** Layout sizes shared by pages: the side margins, the groups' corner and a row's least height. */
object Kit {
    /** A page's text inset from the screen edge (titles, group headers' start). */
    val TextSide: Dp = 20.dp

    /** A group's corner (iOS 26's inset grouped list). */
    val GroupCorner: Dp = 26.dp

    /** The least height of a grouped row. */
    val RowMin: Dp = 52.dp

    /** A coloured icon square in a row, and its corner. */
    val IconSize: Dp = 30.dp
    val IconCorner: Dp = 8.dp

    /** The floating tab bar's height, and how far it sits from the bottom. */
    val TabBarHeight: Dp = 64.dp
    val TabBarMargin: Dp = 12.dp
}

/**
 * How much of the bottom the floating tab bar and keypad orb cover, for a tab's list to add to its
 * bottom padding so its last row scrolls clear of them. 0 where nothing floats (pages over the tabs).
 */
val LocalTabBarInset = compositionLocalOf { 0.dp }

// ---- titles and the nav row ----------------------------------------------------------------------

/**
 * A page's Large Title (iOS, 34 sp bold) with an optional [subtitle] under it (“At home · checked
 * 4 s ago”) and [trailing] content at its end (a segmented control unfolded).
 */
@Composable
fun LargeTitle(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = Kit.TextSide, end = 16.dp, top = 2.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = IosType.largeTitle,
                color = ios.label,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (subtitle != null) {
                Text(subtitle, style = IosType.subheadline, color = ios.secondaryLabel, modifier = Modifier.padding(top = 2.dp))
            }
        }
        trailing?.invoke(this)
    }
}

/**
 * The row of round glass buttons on top of a page (the board's `.nav`, 56 dp): a back chevron when
 * [onBack] is set ([close] makes it ✕), [leading] after it, an inline [title] in the middle, and
 * [actions] at the end (search, This phone, …: [GlassIconButton]s, 8 dp apart). [spokenTitle] is a
 * title for TalkBack alone, a heading in the title's place, for a page whose head names it in a
 * drawing (the paired Gateway).
 */
@Composable
fun NavRow(
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    close: Boolean = false,
    title: String? = null,
    leading: (@Composable RowScope.() -> Unit)? = null,
    spokenTitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (title == null && spokenTitle != null) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 104.dp)
                    .fillMaxWidth()
                    .height(22.dp)
                    .semantics {
                        contentDescription = spokenTitle
                        heading()
                    },
            )
        }
        if (title != null) {
            Text(
                title,
                style = IosType.headline,
                color = LinkTheme.ios.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 104.dp)
                    .semantics { heading() },
            )
        }
        Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) BackButton(onBack, close = close)
            leading?.invoke(this)
        }
        Row(
            Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(0.dp),
            content = actions,
        )
    }
}

/** The round glass back button: a chevron (“Back”), or ✕ (“Close”) with [close]. */
@Composable
fun BackButton(onBack: () -> Unit, modifier: Modifier = Modifier, close: Boolean = false) {
    GlassIconButton(
        icon = if (close) Icons.Rounded.Close else Icons.Filled.ArrowBackIosNew,
        contentDescription = if (close) "Close" else "Back",
        onClick = onBack,
        modifier = modifier,
        iconSize = if (close) 22.dp else 18.dp,
    )
}

// ---- grouped lists ---------------------------------------------------------------------------------

/**
 * A rounded group for content that isn't rows (a chart, the remote control's grid, a slider):
 * white (dark grey in dark mode), [Kit.GroupCorner] corners, the page's side margin.
 */
@Composable
fun GroupCard(
    modifier: Modifier = Modifier,
    side: Dp = Seg.Side,
    padding: Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .padding(horizontal = side)
            .fillMaxWidth()
            .clip(RoundedCornerShape(Kit.GroupCorner))
            .background(cardColor())
            .padding(padding),
        content = content,
    )
}

/** The grey note under a group (the board's `.gf`): what a setting does, when it applies. */
@Composable
fun GroupFooter(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = IosType.footnote,
        color = LinkTheme.ios.secondaryLabel,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = Seg.Side + 16.dp, end = Seg.Side + 16.dp, top = 7.dp, bottom = 4.dp),
    )
}

/** The hairline between two rows of a group, from [inset] (the text's start) to the end. */
@Composable
fun GroupSeparator(modifier: Modifier = Modifier, inset: Dp = 16.dp) {
    val color = LinkTheme.ios.separator
    Box(
        modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .padding(start = inset)
            .background(color),
    )
}

// ---- switch and segmented control ------------------------------------------------------------------

/**
 * The iOS switch: 51×31 dp, blue (the tint) when on, light grey when off, a white thumb. With
 * [onCheckedChange] it toggles itself, touched anywhere in 51×48 dp; without, it only shows (the
 * row around it toggles). [pending] spins in the thumb while a change is on its way.
 */
@Composable
fun IosSwitch(
    checked: Boolean,
    modifier: Modifier = Modifier,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    pending: Boolean = false,
) {
    if (onCheckedChange == null) {
        SwitchFace(checked, pending, modifier)
        return
    }
    TouchTarget(
        interactive = { Modifier.toggleable(value = checked, interactionSource = it, indication = null, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange) },
        modifier = modifier,
    ) { ripple ->
        SwitchFace(checked, pending, Modifier.alpha(if (enabled) 1f else 0.5f), ripple)
    }
}

@Composable
private fun SwitchFace(checked: Boolean, pending: Boolean, modifier: Modifier, ripple: Modifier = Modifier) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    val x by animateDpAsState(if (checked) 20.dp else 0.dp, label = "thumb")
    val track by animateColorAsState(if (checked) tint else ios.switchOff, label = "track")
    Box(
        modifier
            .size(width = 51.dp, height = 31.dp)
            .clip(RoundedCornerShape(50))
            .background(track)
            .then(ripple)
            .padding(2.dp),
    ) {
        Box(
            Modifier
                .offset(x = x)
                .size(27.dp)
                .shadow(3.dp, CircleShape, spotColor = Color.Black.copy(alpha = 0.3f))
                .clip(CircleShape)
                .background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            if (pending) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = tint)
        }
    }
}

/** One segment of a [SegmentedControl]: its [label] and an optional red [badge] after it (“Missed 2”). */
@Immutable
data class Segment(val label: String, val badge: String? = null)

/**
 * The iOS segmented control: a grey capsule with the chosen segment on a white thumb. Each segment
 * is selectable (TalkBack reads it as a tab) and touched anywhere at least 48 dp tall, a little
 * past the capsule; [fill] spreads them over the width.
 */
@Composable
fun SegmentedControl(
    segments: List<Segment>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    fill: Boolean = true,
) {
    val ios = LinkTheme.ios
    Row(modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
        segments.forEachIndexed { i, s ->
            val on = i == selected
            // Each segment draws its own stretch of the grey capsule (3 dp round its thumb, 1 dp
            // either side of a join), so the capsule hugs the thumbs while the touch box is larger.
            val first = i == 0
            val last = i == segments.lastIndex
            val track: Shape = when {
                first && last -> RoundedCornerShape(50)
                first -> RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
                last -> RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)
                else -> RectangleShape
            }
            TouchTarget(
                interactive = { Modifier.selectable(selected = on, interactionSource = it, indication = null, role = Role.Tab, onClick = { onSelect(i) }) },
                modifier = if (fill) Modifier.weight(1f) else Modifier,
            ) { ripple ->
                Box(
                    (if (fill) Modifier.fillMaxWidth() else Modifier)
                        .background(ios.fill, track)
                        .padding(start = if (first) 3.dp else 1.dp, end = if (last) 3.dp else 1.dp, top = 3.dp, bottom = 3.dp),
                ) {
                    Box(
                        (if (fill) Modifier.fillMaxWidth() else Modifier)
                            .heightIn(min = 36.dp)
                            .then(if (on) Modifier.shadow(4.dp, RoundedCornerShape(50), spotColor = Color.Black.copy(alpha = 0.2f)) else Modifier)
                            .clip(RoundedCornerShape(50))
                            .background(if (on) (if (ios.dark) Color(0xFF636366) else Color.White) else Color.Transparent)
                            .then(ripple)
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            buildAnnotatedString {
                                append(s.label)
                                if (s.badge != null) {
                                    append(" ")
                                    withStyle(SpanStyle(color = ios.red)) { append(s.badge) }
                                }
                            },
                            style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
                            color = ios.label,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A control drawn smaller than a finger (iOS's sizes) with a touch box of at least 48 × 48 dp,
 * Material's minimum and TalkBack's focus box. [interactive] is its clickable, selectable or
 * toggleable modifier, made with the given interaction source and no indication; [visual] draws at
 * its own size in the middle and puts the `ripple` modifier after its clip and fill, so a press
 * shows on what is drawn rather than on the larger box.
 */
@Composable
fun TouchTarget(
    interactive: (MutableInteractionSource) -> Modifier,
    modifier: Modifier = Modifier,
    visual: @Composable (ripple: Modifier) -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            .then(interactive(source))
            .minimumInteractiveComponentSize(),
        contentAlignment = Alignment.Center,
    ) { visual(Modifier.indication(source, ripple())) }
}

// ---- the live card ----------------------------------------------------------------------------------

/** The live card's orb: a soft rainbow ring of colour behind [icon] (the board's `.orb`). */
@Composable
fun LiveOrb(modifier: Modifier = Modifier, size: Dp = 40.dp, icon: ImageVector = Icons.Rounded.GraphicEq) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(
                Brush.sweepGradient(
                    listOf(Color(0xFF7A5CFF), Color(0xFFFF6FB1), Color(0xFFFFB35C), Color(0xFF57C7FF), Color(0xFF7A5CFF)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.52f))
    }
}

/**
 * The black live card (the assistant answering a call): the orb, a [kicker] and [title], the
 * running [time], the caller's latest line ([quote]) and its [actions] ([LiveCardButton]s:
 * Listen or Open, and the green Pick up). Black in both themes; its top row is a polite live region.
 * [mark]: a short word on its own line under the [title] (the suspected spam label).
 */
@Composable
fun LiveCard(
    kicker: String,
    title: String,
    modifier: Modifier = Modifier,
    time: String? = null,
    timeDescription: String? = time,
    quote: String? = null,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    mark: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(
        modifier
            .padding(horizontal = Seg.Side)
            .fillMaxWidth()
            .shadow(14.dp, RoundedCornerShape(Kit.GroupCorner), spotColor = Color.Black.copy(alpha = 0.45f))
            .clip(RoundedCornerShape(Kit.GroupCorner))
            .background(Color(0xFF0C0C0E))
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = if (actions != null) 12.dp else 14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        ) {
            LiveOrb()
            Column(Modifier.weight(1f)) {
                Text(kicker, style = IosType.footnote, color = Color.White.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(title, style = IosType.headline, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // Its own line: beside the kicker it would cut the kicker short on the cover screen.
                mark?.let { Box(Modifier.padding(top = 2.dp)) { it() } }
            }
            if (time != null) {
                Text(
                    time,
                    style = IosType.headline.tabular(),
                    color = Color.White,
                    modifier = Modifier.semantics { if (timeDescription != null) contentDescription = timeDescription },
                )
            }
        }
        if (quote != null) {
            Text(
                "“$quote”",
                style = IosType.subheadline,
                color = Color.White.copy(alpha = 0.84f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp, start = 2.dp, end = 2.dp),
            )
        }
        if (actions != null) {
            // 10 dp: the buttons' 44 dp capsules sit 2 dp inside their 48 dp touch boxes.
            Row(Modifier.padding(top = 10.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = actions)
        }
    }
}

/**
 * A live card's button: a white-on-black capsule, or green with [answer] (Pick up: answering).
 * The capsule is 44 dp; it is touched anywhere 48 dp tall.
 */
@Composable
fun RowScope.LiveCardButton(label: String, icon: ImageVector?, onClick: () -> Unit, modifier: Modifier = Modifier, answer: Boolean = false) {
    val green = LinkTheme.colors.callGreen
    TouchTarget(
        interactive = { Modifier.clickable(interactionSource = it, indication = null, role = Role.Button, onClick = onClick) },
        modifier = modifier.weight(1f),
    ) { ripple ->
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(50))
                .background(if (answer) green else Color.White.copy(alpha = 0.15f))
                .then(ripple)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            if (icon != null) Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
            Text(label, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = Color.White, maxLines = 1)
        }
    }
}

// ---- widgets, round actions and chips ---------------------------------------------------------------

/**
 * A small widget card (the board's `.wg`: Signal, Battery, Heat): a [label] with an optional
 * [accessory] (a ring) at its end, a big [value] in tabular figures with [valueAccessory] after it
 * (the bars), and a [note] at the bottom.
 */
@Composable
fun WidgetCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    note: String? = null,
    valueColor: Color = LinkTheme.ios.label,
    accessory: (@Composable () -> Unit)? = null,
    valueAccessory: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    Column(
        modifier
            .heightIn(min = 100.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(cardColor())
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
            .semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = ios.secondaryLabel, modifier = Modifier.weight(1f), maxLines = 1)
            accessory?.invoke()
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(value, style = IosType.title2.tabular(), color = valueColor, maxLines = 1)
            valueAccessory?.invoke()
        }
        Spacer(Modifier.weight(1f, fill = false))
        if (note != null) Text(note, style = IosType.caption, color = ios.secondaryLabel, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** One of the remote control's round buttons. [busy] spins in place of the icon. */
@Immutable
data class RoundAction(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val busy: Boolean = false,
    /** What TalkBack says when it differs from [label]. */
    val description: String? = null,
)

/** A round action (the board's `.rb`): a 56 dp circle on the fill with the icon in the tint, its label under it. */
@Composable
fun RoundActionButton(action: RoundAction, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.primary) {
    val ios = LinkTheme.ios
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = action.enabled && !action.busy, role = Role.Button, onClick = action.onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) { action.description?.let { contentDescription = it } },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(ios.fill), contentAlignment = Alignment.Center) {
            if (action.busy) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp, color = tint)
            } else {
                Icon(action.icon, contentDescription = null, tint = if (action.enabled) tint else ios.tertiaryLabel, modifier = Modifier.size(26.dp))
            }
        }
        Text(
            action.label,
            style = IosType.caption.copy(fontWeight = FontWeight.Medium),
            color = if (action.enabled) ios.label else ios.tertiaryLabel,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

/** Round actions in a white group, [columns] to a row (the Gateway's Remote control). */
@Composable
fun RoundActionGrid(actions: List<RoundAction>, modifier: Modifier = Modifier, columns: Int = 3) {
    GroupCard(modifier, padding = 8.dp) {
        actions.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                row.forEach { a -> RoundActionButton(a, Modifier.weight(1f)) }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * A status chip (This phone's “Server reachable”): a white capsule with a [dot] of colour and the
 * [text]. The dot says how it is: the tint for OK, orange to check, red for a problem, grey unknown.
 */
@Composable
fun DotChip(text: String, dot: Color?, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    val ios = LinkTheme.ios
    Row(
        modifier
            .heightIn(min = 30.dp)
            .clip(RoundedCornerShape(50))
            .background(cardColor())
            .padding(start = if (dot != null || icon != null) 10.dp else 12.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            icon != null -> Icon(icon, contentDescription = null, tint = dot ?: ios.secondaryLabel, modifier = Modifier.size(16.dp))
            dot != null -> Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        }
        Text(text, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = ios.label, maxLines = 1)
    }
}

// ---- avatars ------------------------------------------------------------------------------------------

/** The soft gradient of [spec]'s avatar (top to bottom); grey for a number that isn't a contact. */
@Composable
fun avatarGradient(spec: AvatarSpec?): Pair<Color, Color> {
    val link = LinkTheme.colors
    return if (spec?.initials != null && spec.tint in link.avatars.indices) link.avatars[spec.tint] else link.avatarNumber
}

/** A round avatar on a soft [gradient] (the board's `.av`), with [content] (initials or a glyph) in white. */
@Composable
fun GradientAvatar(gradient: Pair<Color, Color>, modifier: Modifier = Modifier, size: Dp = 40.dp, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .drawBehind {
                // The board's 160° gradient: top a little left to bottom a little right.
                drawRect(Brush.linearGradient(listOf(gradient.first, gradient.second), start = Offset(this.size.width * 0.32f, 0f), end = Offset(this.size.width * 0.68f, this.size.height)))
            },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides Color.White, content = { content() })
    }
}

// ---- sheets and alerts ----------------------------------------------------------------------------------

/** A sheet's grabber: a short grey bar at its top. */
@Composable
fun SheetGrabber(modifier: Modifier = Modifier) {
    Box(
        modifier
            .padding(top = 7.dp, bottom = 4.dp)
            .size(width = 38.dp, height = 5.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(LinkTheme.ios.tertiaryLabel),
    )
}

/**
 * A sheet's top row (the board's `.snav`): its [title] in the middle, a glass ✕ (“Close”) at the
 * start when [onClose] is set and a blue ✓ ([doneLabel]) at the end when [onDone] is set.
 */
@Composable
fun SheetNav(title: String, modifier: Modifier = Modifier, onClose: (() -> Unit)? = null, onDone: (() -> Unit)? = null, doneLabel: String = "Done") {
    NavRow(
        modifier,
        onBack = onClose,
        close = true,
        title = title,
        actions = {
            if (onDone != null) {
                GlassIconButton(Icons.Rounded.Check, doneLabel, onDone, filled = true)
            }
        },
    )
}

/**
 * An alert's button for [LinkDialog]'s actions (iOS: blue text, the whole cell to tap):
 * [destructive] is red, [emphasized] (the default action) semibold.
 */
@Composable
fun AlertButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, destructive: Boolean = false, emphasized: Boolean = false) {
    val ios = LinkTheme.ios
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = IosType.body.copy(fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal),
            color = when {
                !enabled -> ios.tertiaryLabel
                destructive -> ios.red
                else -> MaterialTheme.colorScheme.primary
            },
            textAlign = TextAlign.Center,
        )
    }
}

// ---- call screens -------------------------------------------------------------------------------------

/** A call's poster colours, from the caller's avatar gradient: a glow, a second glow, and the deep base. */
@Immutable
data class PosterColors(val glow: Color, val glow2: Color, val top: Color, val bottom: Color)

/** The poster for [spec] (unknown callers get Link's blue): its avatar's hues, deepened to night. */
@Composable
fun posterColors(spec: AvatarSpec?): PosterColors {
    val (a, b) = if (spec?.initials != null) avatarGradient(spec) else (Color(0xFF86BEFF) to Color(0xFF3C6BE6))
    return PosterColors(
        glow = lerp(a, b, 0.45f),
        glow2 = lerp(b, Color(0xFF7C5CFF), 0.35f),
        top = lerp(b, Color(0xFF0B1130), 0.72f),
        bottom = lerp(b, Color(0xFF05060F), 0.93f),
    )
}

/**
 * A call screen's background (the board's `.poster-*`): the caller's colour filling the screen,
 * glowing from the top left and right, deep at the bottom, with white text on it. Glass on it uses
 * [GlassTone.Poster]; [content] is its backdrop for glass when [glass] is given. [dim] lays a
 * black veil of that strength over the colours (and so under the glass), for text that must stay
 * readable on the brightest glow.
 */
@Composable
fun PosterBackground(
    spec: AvatarSpec?,
    modifier: Modifier = Modifier,
    glass: Glass? = null,
    dim: Float = 0f,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = posterColors(spec)
    Box(modifier.fillMaxSize()) {
        // The colour alone is the backdrop: the glass on it is its sibling, never inside it.
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(Brush.verticalGradient(0f to p.top, 0.62f to p.bottom, 1f to Color(0xFF05060C)))
                    drawRect(Brush.radialGradient(listOf(p.glow, Color.Transparent), center = Offset(size.width * 0.15f, size.height * 0.05f), radius = size.width * 1.1f))
                    drawRect(Brush.radialGradient(listOf(p.glow2.copy(alpha = 0.85f), Color.Transparent), center = Offset(size.width, size.height * 0.38f), radius = size.width * 0.8f))
                    if (dim > 0f) drawRect(Color.Black.copy(alpha = dim))
                }
                .glassBackdrop(glass),
        )
        CompositionLocalProvider(LocalContentColor provides Color.White, LocalGlass provides glass) {
            Box(Modifier.fillMaxSize(), content = content)
        }
    }
}

// ---- the bottom fade -----------------------------------------------------------------------------------

/** The soft fade at the bottom of a tab, under the floating tab bar: the page colour, fading up. */
@Composable
fun BottomFade(modifier: Modifier = Modifier, height: Dp = 120.dp) {
    val bg = LinkTheme.ios.background
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .background(Brush.verticalGradient(0f to bg.copy(alpha = 0f), 0.75f to bg.copy(alpha = 0.96f), 1f to bg.copy(alpha = 0.96f))),
    )
}

/** A thin vertical space between groups. */
@Composable
fun GroupGap(height: Dp = 8.dp) = Spacer(Modifier.height(height).width(1.dp))
