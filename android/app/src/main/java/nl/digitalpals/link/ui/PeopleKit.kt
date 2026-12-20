package nl.digitalpals.link.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.FavouriteTile
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/*
 * Design B's pieces for the people screens (docs/design/android-design-b): Calls, the person
 * page, Messages, Contacts, the keypad and a call's transcript. The page structure, groups and
 * glass come from Kit.kt and Glass.kt; these are what only these screens use.
 */

// ---- buttons -------------------------------------------------------------------------------------

/**
 * An iOS capsule button (the board's `.lbtn` on a page): [filled] is the tint with the on-tint
 * text (white on Link blue; the main action: Call back, Allow), else a soft tint with the tint's text.
 */
@Composable
fun PillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    filled: Boolean = false,
    enabled: Boolean = true,
    onClickLabel: String? = null,
    /** A smaller capsule (the keypad's chips), so a row of them fits. */
    small: Boolean = false,
) {
    val tint = MaterialTheme.colorScheme.primary
    val fg = if (filled) LinkTheme.ios.onTint else tint
    // The capsule is 40 dp (34 small); it is touched anywhere 48 dp tall.
    TouchTarget(
        interactive = { Modifier.clickable(interactionSource = it, indication = null, enabled = enabled, role = Role.Button, onClickLabel = onClickLabel, onClick = onClick) },
        modifier = modifier,
    ) { ripple ->
        Row(
            Modifier
                .heightIn(min = if (small) 34.dp else 40.dp)
                .clip(RoundedCornerShape(50))
                .background(if (filled) tint else tint.copy(alpha = if (LinkTheme.ios.dark) 0.22f else 0.12f))
                .then(ripple)
                .alpha(if (enabled) 1f else 0.4f)
                .padding(horizontal = if (small) 12.dp else 16.dp, vertical = if (small) 6.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (small) 5.dp else 6.dp, Alignment.CenterHorizontally),
        ) {
            if (icon != null) Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(if (small) 16.dp else 18.dp))
            Text(label, style = (if (small) IosType.footnote else IosType.subheadline).copy(fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1)
        }
    }
}

/** A blue text link with an optional glyph (iOS's plain button): a call's Transcript, Show all. Grey and off for TalkBack when not [enabled]. */
@Composable
fun TintLink(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    val tint = if (enabled) MaterialTheme.colorScheme.primary else LinkTheme.ios.tertiaryLabel
    Row(
        modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Text(label, style = IosType.subheadline, color = tint, maxLines = 1)
    }
}

// ---- summaries -----------------------------------------------------------------------------------

/** The assistant's purple, for its sparkle (a call's summary) and its marks. */
@Composable
fun sparkleColor(): Color = LinkTheme.ios.purple

/** A call's summary line under its row (the board's `.t3`): the purple sparkle and two lines of text. */
@Composable
fun SparkLine(text: String, modifier: Modifier = Modifier, maxLines: Int = 2) {
    val ios = LinkTheme.ios
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = sparkleColor(), modifier = Modifier.padding(top = 2.dp).size(15.dp))
        Text(
            text,
            style = IosType.subheadline,
            color = ios.label.copy(alpha = if (ios.dark) 0.85f else 0.78f),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The summary card (the board's `.sumc`): a soft purple gradient with the sparkle, a bold
 * [title], its [time] at the end, the [text], and [content] under it (Copy and Share). A tap
 * ([onClick]) opens what it sums up.
 */
@Composable
fun SummaryCard(
    title: String,
    modifier: Modifier = Modifier,
    time: String? = null,
    text: String? = null,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    /** At the header's end, after [time]: the urgent mark. */
    trailing: (@Composable RowScope.() -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    val shape = RoundedCornerShape(22.dp)
    val card = cardColor()
    val top = if (ios.dark) androidx.compose.ui.graphics.lerp(card, ios.purple, 0.22f) else Color(0xFFF5EEFF)
    Column(
        modifier
            .padding(horizontal = Seg.Side)
            .fillMaxWidth()
            .clip(shape)
            .background(Brush.linearGradient(0f to top, 0.6f to card, start = Offset(0f, 0f), end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)))
            .border(0.5.dp, ios.purple.copy(alpha = 0.22f), shape)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = sparkleColor(), modifier = Modifier.size(17.dp))
            Text(
                title,
                style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = ios.label,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            if (time != null) Text(time, style = IosType.footnote.tabular(), color = ios.secondaryLabel, maxLines = 1)
            trailing?.invoke(this)
        }
        if (text != null) Text(text, style = IosType.subheadline, color = ios.label, modifier = Modifier.padding(top = 8.dp))
        content?.invoke(this)
    }
}

// ---- chat bubbles --------------------------------------------------------------------------------

/** The grey of a bubble from the other side (iMessage's received bubble). */
@Composable
fun receivedBubbleColor(): Color = MaterialTheme.colorScheme.surfaceContainerHigh

/** A bubble's shape: iMessage's 18 dp. */
val BubbleShape: Shape = RoundedCornerShape(18.dp)

/**
 * A chat bubble (iMessage; the board's `.bub`): [mine] (our side: what this phone sent, the owner, the
 * assistant) on the right in blue with the on-tint text, the other side on the left in grey. [content]
 * is the text, in [bubbleTextColor].
 */
@Composable
fun ChatBubble(mine: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .widthIn(max = 560.dp)
            .clip(BubbleShape)
            .background(if (mine) MaterialTheme.colorScheme.primary else receivedBubbleColor())
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) { content() }
}

/** The text colour in a [ChatBubble]. */
@Composable
fun bubbleTextColor(mine: Boolean): Color = if (mine) LinkTheme.ios.onTint else LinkTheme.ios.label

// ---- the assistant's live card ---------------------------------------------------------------------

/** The live card's first button: follow the call live (its transcript, and Pick up there). */
const val LISTEN = "Listen"

/**
 * The assistant's call on top of Calls (contract 4.16; the board's `.live`): the black live card
 * with who and for how long, the caller's latest line when one is known, **Listen** (the live
 * view) and the green **Pick up** (answering: the only green).
 */
@Composable
fun LiveAssistantCard(live: AssistantLiveUi, nowMs: Long, onListen: () -> Unit, onPickUp: () -> Unit, modifier: Modifier = Modifier) {
    val elapsed = ((nowMs - live.sinceMs) / 1000).coerceAtLeast(0)
    val time = "%d:%02d".format(elapsed / 60, elapsed % 60)
    LiveCard(
        kicker = ASSISTANT_ANSWERING,
        title = live.who,
        time = time,
        timeDescription = "for $time",
        quote = live.lastLine,
        modifier = modifier.padding(top = 12.dp, bottom = 4.dp),
        mark = if (live.suspectedSpam) { { SuspectedSpamMark(color = LinkTheme.ios.orange) } } else null,
    ) {
        LiveCardButton(LISTEN, Icons.Rounded.Hearing, onListen)
        LiveCardButton(PICK_UP, Icons.Rounded.Call, onPickUp, answer = true)
    }
}

// ---- favourites ------------------------------------------------------------------------------------

/** A favourite's round avatar (the board's `.fav .av`, 48 px). */
private val FavouriteSize: Dp = 60.dp

/**
 * Calls' favourites (the board's `.favs`): “Favourites” with **Edit**, then round gradient
 * avatars (or photos) with the name under each, ending in **Add**; unfolded they wrap into a
 * grid. A tap opens the person's page; a long press opens its sheet. Nothing until a list is known.
 */
@Composable
fun FavouritesRow(
    state: FavouritesUiState,
    onOpen: (FavouriteTile) -> Unit,
    onMenu: (FavouriteTile) -> Unit,
    onEdit: () -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.loaded && state.favourites.isEmpty()) return
    Column(modifier) {
        GroupLabel(
            "Favourites",
            aside = if (state.canEdit) null else "Can't reach the Link server",
            action = "Edit",
            actionEnabled = state.canEdit,
            onAction = onEdit,
            actionLabel = "Edit favourites",
            big = true,
        )
        when {
            state.favourites.isEmpty() -> Text(
                "Star a number to keep it here",
                style = IosType.subheadline,
                color = LinkTheme.ios.secondaryLabel,
                modifier = Modifier.padding(start = Kit.TextSide, end = 16.dp, bottom = 6.dp),
            )
            state.twoPane -> FlowRow(
                Modifier.padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.favourites.forEach { FavouriteAvatar(it, { onOpen(it) }, { onMenu(it) }) }
                if (state.canEdit) AddFavouriteAvatar(onAdd)
            }
            else -> LazyRow(
                contentPadding = PaddingValues(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(state.favourites, key = { it.number }) { FavouriteAvatar(it, { onOpen(it) }, { onMenu(it) }) }
                if (state.canEdit) item(key = "add") { AddFavouriteAvatar(onAdd) }
            }
        }
    }
}

/** One favourite: its round avatar and the name under it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FavouriteAvatar(tile: FavouriteTile, onOpen: () -> Unit, onMenu: () -> Unit) {
    val wide = tile.name == null
    Column(
        Modifier
            .width(if (wide) 84.dp else 76.dp)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = onOpen,
                onLongClick = onMenu,
                onClickLabel = "Open ${tile.label}'s page",
                onLongClickLabel = "More for ${tile.label}",
            )
            .padding(vertical = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = "${tile.label}, favourite" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PersonAvatar(tile.avatar, size = FavouriteSize, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, contactId = tile.contactId)
        Text(
            tile.label,
            style = IosType.caption.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
            color = LinkTheme.ios.label,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AddFavouriteAvatar(onAdd: () -> Unit) {
    val tint = MaterialTheme.colorScheme.primary
    Column(
        Modifier
            .width(76.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClickLabel = "Add favourite", onClick = onAdd)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(FavouriteSize).clip(CircleShape).background(LinkTheme.ios.fill), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = tint, modifier = Modifier.size(28.dp))
        }
        Text("Add", style = IosType.caption.copy(fontSize = 12.5.sp, lineHeight = 16.sp), color = tint)
    }
}

// ---- grouped rows in lazy lists ----------------------------------------------------------------------

/**
 * A lazy list's row as part of a rounded group (rows can't share one parent there): the page's
 * side margin, its place's [shape], the card colour, and the inset hairline from [inset] when it
 * follows another row.
 */
@Composable
fun Modifier.groupRow(shape: Shape, inset: Dp = 68.dp, selected: Boolean = false): Modifier =
    this
        .padding(horizontal = Seg.Side)
        .clip(shape)
        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else cardColor())
        .rowSeparator(shape, LinkTheme.ios.separator, inset)

/** Space for a list's end, so its last row scrolls clear of the tab bar. */
@Composable
fun listEnd(extra: Dp = 24.dp): Dp = extra + LocalTabBarInset.current

/** A plain spacer row. */
@Composable
fun VSpace(height: Dp) = Spacer(Modifier.heightIn(min = height).width(1.dp))
