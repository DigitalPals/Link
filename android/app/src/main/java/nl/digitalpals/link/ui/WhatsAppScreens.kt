package nl.digitalpals.link.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Poll
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.TabletAndroid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.WhatsAppMessageKind
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.Tone
import nl.digitalpals.link.domain.WhatsAppAction
import nl.digitalpals.link.domain.WhatsAppAttachment
import nl.digitalpals.link.domain.WhatsAppChatRow
import nl.digitalpals.link.domain.WhatsAppEmpty
import nl.digitalpals.link.domain.WhatsAppItem
import nl.digitalpals.link.domain.WhatsAppLaneLine
import nl.digitalpals.link.domain.WhatsAppPhotoLoad
import nl.digitalpals.link.domain.WhatsAppPhotoSlot
import nl.digitalpals.link.domain.WhatsAppTextCheck
import nl.digitalpals.link.domain.WhatsAppTick
import nl.digitalpals.link.domain.WhatsAppView
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/*
 * WhatsApp in Messages (design B, docs/design/whatsapp/android): two lanes, WhatsApp in teal and
 * Texts in blue, each with its own count, list, drafts and composer; one chat with its route
 * label, ticks, photos and reply suggestions that only fill the draft; and the WhatsApp page with
 * the link's settings. Plain
 * state in, lambdas out; nothing here sends by itself.
 */

/** Which lane of Messages shows. */
enum class MessageLane { WHATSAPP, TEXTS }

// ---- the lanes -------------------------------------------------------------------------------

/**
 * The switch under the Messages title: WhatsApp (teal glyph) and Texts (blue glyph), each with
 * its own unread count, and an orange dot after WhatsApp while it can't send ([whatsAppWarn],
 * [WhatsAppView.laneWarn]). Swiping the list moves between them as well.
 */
@Composable
fun MessageLaneSwitch(
    lane: MessageLane,
    whatsAppUnread: Int,
    textsUnread: Int,
    onLane: (MessageLane) -> Unit,
    modifier: Modifier = Modifier,
    whatsAppWarn: Boolean = false,
) {
    val ios = LinkTheme.ios
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(ios.fill)
            .padding(3.dp)
            .selectableGroup(),
    ) {
        LaneSegment(Icons.Rounded.ChatBubble, "WhatsApp", whatsAppUnread, LinkTheme.colors.whatsApp, lane == MessageLane.WHATSAPP, Modifier.weight(1f), warn = whatsAppWarn) { onLane(MessageLane.WHATSAPP) }
        LaneSegment(Icons.Outlined.ChatBubbleOutline, "Texts", textsUnread, ios.tint, lane == MessageLane.TEXTS, Modifier.weight(1f)) { onLane(MessageLane.TEXTS) }
    }
}

@Composable
private fun LaneSegment(icon: ImageVector, label: String, count: Int, glyph: Color, on: Boolean, modifier: Modifier, warn: Boolean = false, onClick: () -> Unit) {
    val ios = LinkTheme.ios
    Row(
        modifier
            .heightIn(min = 38.dp)
            .then(if (on) Modifier.shadow(3.dp, RoundedCornerShape(50), spotColor = Color.Black.copy(alpha = 0.18f)) else Modifier)
            .clip(RoundedCornerShape(50))
            .background(if (on) (if (ios.dark) Color(0xFF636366) else Color.White) else Color.Transparent)
            .selectable(selected = on, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = listOfNotNull(label, if (warn) "not connected" else null, if (count > 0) "$count unread" else null).joinToString(", ")
            },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = glyph, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = ios.label, maxLines = 1)
        if (warn) {
            Spacer(Modifier.width(6.dp))
            Box(Modifier.size(7.dp).clip(CircleShape).background(ios.orange))
        }
        if (count > 0) {
            Spacer(Modifier.width(6.dp))
            CountBadge(count)
        }
    }
}

@Composable
private fun CountBadge(count: Int, color: Color = LinkTheme.ios.tint) {
    Box(
        Modifier
            .heightIn(min = 20.dp)
            .widthIn(min = 20.dp)
            .clip(CircleShape)
            .background(color)
            .padding(horizontal = 6.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(if (count > 99) "99+" else count.toString(), style = IosType.caption.copy(fontWeight = FontWeight.SemiBold), color = LinkTheme.ios.onTint)
    }
}

/**
 * Messages with both lanes: the switch, then the lane's list in a pager (swipe left for Texts,
 * right for WhatsApp). [lane] is the source of truth; the pager follows and reports swipes.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageLanes(
    lane: MessageLane,
    whatsAppUnread: Int,
    textsUnread: Int,
    onLane: (MessageLane) -> Unit,
    whatsApp: @Composable () -> Unit,
    texts: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    whatsAppWarn: Boolean = false,
) {
    val pager = rememberPagerState(initialPage = lane.ordinal) { 2 }
    val scope = rememberCoroutineScope()
    LaunchedEffect(lane) { if (pager.currentPage != lane.ordinal) pager.animateScrollToPage(lane.ordinal) }
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { page -> MessageLane.entries[page].let { if (it != lane) onLane(it) } }
    }
    Column(modifier.fillMaxSize()) {
        MessageLaneSwitch(
            lane = lane,
            whatsAppUnread = whatsAppUnread,
            textsUnread = textsUnread,
            onLane = { l ->
                onLane(l)
                scope.launch { pager.animateScrollToPage(l.ordinal) }
            },
            modifier = Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 8.dp),
            whatsAppWarn = whatsAppWarn,
        )
        HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth(), beyondViewportPageCount = 1) { page ->
            if (page == MessageLane.WHATSAPP.ordinal) whatsApp() else texts()
        }
    }
}

/** The small footer under a lane's list. */
const val WHATSAPP_LANE_FOOTER = "WhatsApp only. Swipe left for texts."
const val TEXTS_LANE_FOOTER = "Texts only, from your mobile number. Swipe right for WhatsApp."

/** The Texts lane's line over its list, and a text's route under its composer, while WhatsApp shows too. */
const val TEXTS_LANE_HEADER = "Mobile line · through the Gateway"
const val TEXT_ROUTE = "Text from the Gateway"

/** The Texts lane's line over its list: how texts reach the line, in blue, as WhatsApp's line is in teal. */
@Composable
internal fun TextsLaneLine(text: String) {
    val ios = LinkTheme.ios
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
            .padding(start = Seg.Side + 6.dp, end = Seg.Side - 4.dp, bottom = 4.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null, tint = ios.tint, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = IosType.footnote, color = ios.secondaryLabel, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

// ---- the WhatsApp lane ----------------------------------------------------------------------

@Immutable
data class WhatsAppInboxUi(
    val rows: List<WhatsAppChatRow> = emptyList(),
    val lane: WhatsAppLaneLine,
    val empty: WhatsAppEmpty? = null,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    /** Unfolded: the row open on the right ([WhatsAppChatRow.key]: a chat, or a first message). */
    val selected: String? = null,
    val moreChats: Boolean = false,
)

/**
 * The WhatsApp lane: its status line with Manage or Resume, then the chats, newest first, with
 * this phone's first messages that have no chat yet among them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhatsAppInbox(
    state: WhatsAppInboxUi,
    onOpen: (WhatsAppChatRow) -> Unit,
    onLaneAction: (WhatsAppLaneLine.Action) -> Unit,
    onEmptyButton: () -> Unit,
    onRefresh: () -> Unit,
    onMoreChats: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PullToRefreshBox(isRefreshing = state.refreshing && !state.loading, onRefresh = onRefresh, modifier = modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 0.dp, bottom = listEnd())) {
            // The empty card says the same, with its own button: no second line above it.
            if (state.empty == null || state.rows.isNotEmpty() || state.loading) item(key = "lane") { LaneLine(state.lane, onLaneAction) }
            when {
                state.loading -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp).semantics { contentDescription = "Loading WhatsApp" }, color = LinkTheme.colors.whatsApp)
                    }
                }
                state.empty != null && state.rows.isEmpty() -> item(key = "empty") { LaneEmpty(state.empty, onEmptyButton) }
                state.rows.isEmpty() -> item(key = "none") {
                    EmptyState(Icons.Rounded.ChatBubble, "No WhatsApp chats yet", body = "Chats from when Link was linked show here.")
                }
                else -> {
                    itemsIndexed(state.rows, key = { _, r -> r.key }) { i, row ->
                        val shape = segShape(i, state.rows.size)
                        Box(Modifier.padding(horizontal = Seg.Side).rowSeparator(shape, LinkTheme.ios.separator, inset = CONVERSATION_TEXT_START)) {
                            WhatsAppRowItem(row, selected = row.key == state.selected, shape = shape) { onOpen(row) }
                        }
                    }
                    if (state.moreChats) {
                        item(key = "more") {
                            LaunchedEffect(state.rows.size) { onMoreChats() }
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }
            }
            item(key = "footer") { LaneFooter(WHATSAPP_LANE_FOOTER) }
        }
    }
}

@Composable
internal fun LaneFooter(text: String) {
    Text(
        text,
        style = IosType.footnote,
        color = LinkTheme.ios.secondaryLabel,
        modifier = Modifier.fillMaxWidth().padding(start = Seg.Side + 6.dp, end = Seg.Side, top = 10.dp),
    )
}

@Composable
private fun LaneLine(line: WhatsAppLaneLine, onAction: (WhatsAppLaneLine.Action) -> Unit) {
    val ios = LinkTheme.ios
    val warn = line.tone != Tone.NORMAL
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
            .padding(start = Seg.Side + 6.dp, end = Seg.Side - 4.dp, bottom = 4.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (line.action == WhatsAppLaneLine.Action.RESUME) Icons.Filled.Pause else Icons.Rounded.ChatBubble,
            contentDescription = null,
            tint = if (warn) LinkTheme.colors.onWarnContainer else LinkTheme.colors.whatsApp,
            modifier = Modifier.size(13.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            line.text,
            style = IosType.footnote,
            color = if (warn) LinkTheme.colors.onWarnContainer else ios.secondaryLabel,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        line.action?.let { a ->
            Text(
                a.label,
                style = IosType.subheadline,
                color = ios.tint,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClickLabel = if (a == WhatsAppLaneLine.Action.RESUME) "Resume WhatsApp on Link" else "Open WhatsApp on Link") { onAction(a) }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun LaneEmpty(empty: WhatsAppEmpty, onButton: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Seg.Side + 8.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(LinkTheme.colors.whatsAppContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.ChatBubble, contentDescription = null, tint = LinkTheme.colors.whatsApp, modifier = Modifier.size(28.dp))
        }
        Text(empty.title, style = IosType.headline, color = LinkTheme.ios.label, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
        Text(empty.body, style = IosType.subheadline, color = LinkTheme.ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
        empty.button?.let { PillButton(it, onButton, Modifier.padding(top = 14.dp), filled = true) }
    }
}

/** A WhatsApp chat in the lane: like a text's row, with ticks, a muted bell, media glyphs and someone typing in teal. */
@Composable
fun WhatsAppRowItem(row: WhatsAppChatRow, selected: Boolean, shape: androidx.compose.ui.graphics.Shape?, onClick: () -> Unit) {
    val ios = LinkTheme.ios
    val colors = MaterialTheme.colorScheme
    val unread = row.unread > 0
    val previewColor = when {
        row.typing -> LinkTheme.colors.whatsAppText
        row.previewTone == Tone.WARN -> LinkTheme.colors.onWarnContainer
        row.previewTone == Tone.ERROR -> ios.red
        unread -> ios.label
        else -> ios.secondaryLabel
    }
    Row(
        Modifier
            .clip(shape ?: RoundedCornerShape(0.dp))
            .background(
                when {
                    selected -> LinkTheme.colors.whatsAppContainer
                    shape != null -> cardColor()
                    else -> Color.Transparent
                },
            )
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clickable(onClickLabel = "Open WhatsApp chat", onClick = onClick)
            .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PersonAvatar(row.avatar, size = 44.dp, fontSize = 17.sp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    row.title,
                    style = IosType.body.copy(fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal),
                    color = ios.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (row.muted) Icon(Icons.Filled.NotificationsOff, contentDescription = "Muted", tint = ios.tertiaryLabel, modifier = Modifier.size(14.dp))
                Text(row.time, style = IosType.subheadline.tabular(), color = if (unread) colors.primary else ios.secondaryLabel, maxLines = 1)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = ios.tertiaryLabel, modifier = Modifier.size(18.dp))
            }
            Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!row.typing && row.tick != WhatsAppTick.NONE) TickIcon(row.tick, 16.dp)
                if (!row.typing && row.media != null) Icon(mediaIcon(row.media), contentDescription = null, tint = previewColor, modifier = Modifier.size(15.dp))
                Text(
                    row.preview,
                    style = IosType.subheadline.copy(fontWeight = if (unread) FontWeight.Medium else FontWeight.Normal),
                    color = previewColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (unread) {
                    Box(Modifier.padding(end = 4.dp).semantics { contentDescription = if (row.unread == 1) "1 unread message" else "${row.unread} unread messages" }) {
                        CountBadge(row.unread)
                    }
                }
            }
        }
    }
}

/** WhatsApp's ticks: one grey (sent), two grey (delivered), two in teal (read). */
@Composable
private fun TickIcon(tick: WhatsAppTick, size: Dp, onBubble: Boolean = false) {
    val ios = LinkTheme.ios
    val (icon, color, words) = when (tick) {
        WhatsAppTick.SENT -> Triple(Icons.Filled.Done, ios.secondaryLabel, "Sent")
        WhatsAppTick.DELIVERED -> Triple(Icons.Filled.DoneAll, ios.secondaryLabel, "Delivered")
        WhatsAppTick.READ -> Triple(Icons.Rounded.DoneAll, if (onBubble) LinkTheme.colors.whatsAppText else LinkTheme.colors.whatsApp, "Read")
        WhatsAppTick.NONE -> return
    }
    Icon(icon, contentDescription = words, tint = color, modifier = Modifier.size(size))
}

private fun mediaIcon(kind: WhatsAppMessageKind): ImageVector = when (kind) {
    WhatsAppMessageKind.PHOTO -> Icons.Filled.PhotoCamera
    WhatsAppMessageKind.VIDEO -> Icons.Filled.Videocam
    WhatsAppMessageKind.VOICE, WhatsAppMessageKind.AUDIO -> Icons.Filled.Mic
    WhatsAppMessageKind.DOCUMENT -> Icons.Filled.Description
    WhatsAppMessageKind.STICKER -> Icons.Rounded.EmojiEmotions
    WhatsAppMessageKind.LOCATION -> Icons.Filled.LocationOn
    WhatsAppMessageKind.CONTACT -> Icons.Filled.Person
    WhatsAppMessageKind.POLL -> Icons.Filled.Poll
    WhatsAppMessageKind.OTHER, WhatsAppMessageKind.TEXT -> Icons.Filled.Info
}

// ---- the lane switch in a chat ---------------------------------------------------------------

/**
 * The small switch under a person's name in a chat: their WhatsApp and their Texts, side by side
 * (only for a direct chat whose number Texts can take). A dot marks the other lane's unread
 * messages or draft. Switching keeps both drafts; nothing moves or sends by itself.
 */
@Composable
fun ChatLaneSwitch(lane: MessageLane, whatsAppDot: Boolean, textsDot: Boolean, onLane: (MessageLane) -> Unit, modifier: Modifier = Modifier) {
    val ios = LinkTheme.ios
    Row(modifier.clip(RoundedCornerShape(50)).background(ios.fill).padding(3.dp).selectableGroup()) {
        MiniLane("WhatsApp", if (lane == MessageLane.WHATSAPP) Icons.Rounded.ChatBubble else Icons.Outlined.ChatBubbleOutline, LinkTheme.colors.whatsAppText, lane == MessageLane.WHATSAPP, whatsAppDot) { onLane(MessageLane.WHATSAPP) }
        MiniLane("Texts", if (lane == MessageLane.TEXTS) Icons.Rounded.ChatBubble else Icons.Outlined.ChatBubbleOutline, ios.tint, lane == MessageLane.TEXTS, textsDot) { onLane(MessageLane.TEXTS) }
    }
}

@Composable
private fun MiniLane(label: String, icon: ImageVector, color: Color, on: Boolean, dot: Boolean, onClick: () -> Unit) {
    val ios = LinkTheme.ios
    TouchTarget(interactive = { Modifier.selectable(selected = on, interactionSource = it, indication = null, role = Role.Tab, onClick = onClick) }) { ripple ->
        Row(
            Modifier
                .heightIn(min = 30.dp)
                .then(if (on) Modifier.shadow(2.dp, RoundedCornerShape(50), spotColor = Color.Black.copy(alpha = 0.18f)) else Modifier)
                .clip(RoundedCornerShape(50))
                .background(if (on) (if (ios.dark) Color(0xFF636366) else Color.White) else Color.Transparent)
                .then(ripple)
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .semantics(mergeDescendants = true) { if (dot && !on) contentDescription = "$label, new" },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = if (on) color else ios.secondaryLabel, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            // On the dark grey chip a blue or teal word reads too faintly: the word is white there, the icon keeps the colour.
            Text(label, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = if (on) (if (ios.dark) ios.label else color) else ios.secondaryLabel, maxLines = 1)
            if (dot && !on) {
                Spacer(Modifier.width(5.dp))
                Box(Modifier.size(6.dp).clip(CircleShape).background(color))
            }
        }
    }
}

// ---- one chat --------------------------------------------------------------------------------

/** What the bar under the composer offers when the chat can't send now. */
@Immutable
data class WhatsAppOffline(
    val text: String,
    /** Resume (paused), or Link WhatsApp (not linked): opens or does the page's action. */
    val primary: String? = null,
    /** “Text Anna instead”: moves the draft to Texts on a tap, for a direct chat SMS takes. */
    val textInstead: String? = null,
    val warn: Boolean = true,
)

@Immutable
data class WhatsAppChatUi(
    val chatId: String,
    val title: String,
    val avatar: AvatarSpec,
    val items: List<WhatsAppItem>,
    /** The tag under the name when there is no Texts lane: “WhatsApp”, “WhatsApp group · 5”. */
    val tag: String,
    /** The person's Texts lane exists (a direct chat SMS takes): the switch shows instead of the tag. */
    val lanes: Boolean,
    val textsDot: Boolean = false,
    val callable: Boolean = false,
    val text: String = "",
    val check: WhatsAppTextCheck,
    val sendEnabled: Boolean = false,
    val canCompose: Boolean = true,
    /** OpenAI's replies to the newest inbound text (zero to three), only with Reply suggestions on: they fill the draft. */
    val suggestions: List<String> = emptyList(),
    /** Photos of the bubbles in [items], by [WhatsAppPhotoSlot.key]: in memory. */
    val photos: Map<String, WhatsAppPhotoLoad> = emptyMap(),
    /** Photos picked for the next send; the composer then edits [selected]'s caption. */
    val attachments: List<WhatsAppAttachment> = emptyList(),
    val selected: String? = null,
    /** The attach button shows: a chat that takes messages (photos go to an existing chat only). */
    val canAttach: Boolean = false,
    val offline: WhatsAppOffline? = null,
    /** The route line under the composer: “WhatsApp · linked to your primary phone”. */
    val route: String,
    val routeWarn: Boolean = false,
    /** Paused on Link: the route line's icon is a pause, else a cloud when it warns. */
    val routePaused: Boolean = false,
    val loadingOlder: Boolean = false,
    val olderCursor: String? = null,
    val retryOlder: Boolean = false,
    val needsFold: Boolean = false,
    val foldConnected: Boolean = false,
    val notice: String? = null,
)

/** What a chat's photos and attach button do; all no-ops by default (a first message has none). */
class WhatsAppPhotoActions(
    /** A received photo's bubble showed: read it into memory. */
    val needed: (String) -> Unit = {},
    val open: (WhatsAppPhotoSlot) -> Unit = {},
    val retry: (String) -> Unit = {},
    val camera: () -> Unit = {},
    val gallery: () -> Unit = {},
    val select: (String) -> Unit = {},
    val remove: (String) -> Unit = {},
)

/**
 * One WhatsApp chat: the avatar and name between Back and Call, the lane switch, bubbles (ours
 * in teal) with their photos, reply suggestions that only fill the draft, the offline bar with
 * its explicit move to Texts, the photos picked, the composer and its route line.
 */
@Composable
fun WhatsAppChatScreen(
    state: WhatsAppChatUi,
    onBack: (() -> Unit)?,
    onKeypad: (() -> Unit)?,
    onCall: () -> Unit,
    onLane: (MessageLane) -> Unit,
    onText: (String) -> Unit,
    onSend: () -> Unit,
    onAction: (WhatsAppItem.Bubble, WhatsAppAction) -> Unit,
    onOlder: () -> Unit,
    onPrimary: () -> Unit,
    onTextInstead: () -> Unit,
    onRoute: () -> Unit,
    modifier: Modifier = Modifier,
    photos: WhatsAppPhotoActions = WhatsAppPhotoActions(),
) {
    val items = state.items
    Column(modifier.fillMaxSize().imePadding()) {
        ChatTop(state, onBack, onKeypad, onCall, onLane)
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(LinkTheme.ios.separator))
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            items(items.asReversed(), key = { it.key }) { item ->
                when (item) {
                    is WhatsAppItem.Day -> WaDayHeader(item.label)
                    is WhatsAppItem.Start -> StartCard(item)
                    WhatsAppItem.More -> {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            when {
                                state.needsFold && !state.foldConnected ->
                                    Text("Older messages need a WhatsApp connection", Modifier.padding(12.dp), style = IosType.caption, color = LinkTheme.ios.secondaryLabel)
                                state.retryOlder && !state.loadingOlder ->
                                    Text(
                                        "Check for older messages",
                                        Modifier.clickable(role = Role.Button, onClick = onOlder).padding(14.dp),
                                        style = IosType.footnote, color = LinkTheme.colors.whatsAppText,
                                    )
                                else -> {
                                    LaunchedEffect(state.olderCursor, state.loadingOlder) { if (!state.loadingOlder) onOlder() }
                                    val label = if (state.needsFold) "Checking your primary phone for older messages" else "Loading older messages"
                                    CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp).semantics { contentDescription = label }, strokeWidth = 2.dp, color = LinkTheme.colors.whatsApp)
                                }
                            }
                        }
                    }
                    is WhatsAppItem.Bubble -> WaBubble(item, state.photos, photos) { a -> onAction(item, a) }
                    is WhatsAppItem.Typing -> TypingBubble(item)
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(LinkTheme.ios.separator))
        if (state.notice != null) {
            Text(
                state.notice,
                style = IosType.footnote,
                color = LinkTheme.ios.secondaryLabel,
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        SuggestionChips(state.suggestions, onText)
        state.offline?.let { OfflineBar(it, onPrimary, onTextInstead) }
        if (state.attachments.isNotEmpty()) AttachmentTray(state.attachments, state.selected, photos.select, photos.remove)
        WaComposer(state, onText, onSend, onRoute, photos)
    }
}

@Composable
private fun ChatTop(state: WhatsAppChatUi, onBack: (() -> Unit)?, onKeypad: (() -> Unit)?, onCall: () -> Unit, onLane: (MessageLane) -> Unit) {
    val ios = LinkTheme.ios
    Box(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)) {
        Box(Modifier.align(Alignment.TopStart).padding(top = 4.dp)) {
            if (onBack != null) BackButton(onBack) else if (onKeypad != null) GlassIconButton(Icons.Rounded.Dialpad, "Keypad", onKeypad)
        }
        Column(Modifier.align(Alignment.TopCenter).padding(horizontal = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.semantics(mergeDescendants = true) { heading() }, horizontalAlignment = Alignment.CenterHorizontally) {
                PersonAvatar(state.avatar, size = 44.dp, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    state.title,
                    style = IosType.headline,
                    color = ios.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (state.lanes) {
                ChatLaneSwitch(MessageLane.WHATSAPP, whatsAppDot = false, textsDot = state.textsDot, onLane = onLane, modifier = Modifier.padding(top = 6.dp))
            } else {
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.ChatBubble, contentDescription = null, tint = LinkTheme.colors.whatsApp, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(state.tag, style = IosType.caption.copy(fontWeight = FontWeight.SemiBold), color = LinkTheme.colors.whatsAppText)
                }
            }
        }
        if (state.callable) {
            GlassIconButton(Icons.Rounded.Call, "Call ${state.title}", onCall, Modifier.align(Alignment.TopEnd).padding(top = 4.dp))
        }
    }
}

@Composable
private fun WaDayHeader(label: String) {
    Text(
        label,
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp),
        style = IosType.caption.copy(fontWeight = FontWeight.SemiBold),
        color = LinkTheme.ios.secondaryLabel,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun StartCard(item: WhatsAppItem.Start) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(LinkTheme.colors.whatsAppContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.ChatBubble, contentDescription = null, tint = LinkTheme.colors.whatsApp, modifier = Modifier.size(18.dp))
        }
        Text(item.title, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = LinkTheme.ios.label, modifier = Modifier.padding(top = 6.dp))
        Text(item.body, style = IosType.caption, color = LinkTheme.ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun WaBubble(b: WhatsAppItem.Bubble, photos: Map<String, WhatsAppPhotoLoad>, actions: WhatsAppPhotoActions, onAction: (WhatsAppAction) -> Unit) {
    val ios = LinkTheme.ios
    val out = b.outgoing
    val metaColor = when (b.tone) {
        Tone.WARN -> LinkTheme.colors.onWarnContainer
        Tone.ERROR -> ios.red
        Tone.NORMAL -> ios.secondaryLabel
    }
    val textColor = if (out) Color.White else ios.label
    Box(Modifier.fillMaxWidth().padding(top = if (b.first) 6.dp else 1.dp, bottom = 1.dp), contentAlignment = if (out) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(Modifier.fillMaxWidth(0.82f), horizontalAlignment = if (out) Alignment.End else Alignment.Start) {
            if (b.sender != null) {
                Text(b.sender, style = IosType.caption.copy(fontWeight = FontWeight.SemiBold), color = LinkTheme.colors.whatsAppText, modifier = Modifier.padding(start = 12.dp, bottom = 2.dp))
            }
            Box(
                Modifier
                    .widthIn(max = 560.dp)
                    .clip(BubbleShape)
                    .background(if (out) LinkTheme.colors.whatsAppBubble else receivedBubbleColor())
                    // A photo sits close to the bubble's edge; its caption keeps a text's room.
                    .padding(horizontal = if (b.photo != null) 4.dp else 14.dp, vertical = if (b.photo != null) 4.dp else 9.dp),
            ) {
                Column {
                    b.photo?.let { slot ->
                        WaPhoto(slot, photos[slot.key], out, actions.needed, { actions.open(slot) }, actions.retry)
                    }
                    b.media?.let { m ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(mediaIcon(m.kind), contentDescription = null, tint = textColor, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(m.title, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = textColor)
                                Text(m.hint, style = IosType.caption, color = textColor.copy(alpha = 0.75f))
                            }
                        }
                    }
                    when {
                        b.revoked -> Text("This message was deleted", style = IosType.body.copy(fontStyle = androidx.compose.ui.text.font.FontStyle.Italic), color = textColor.copy(alpha = 0.7f))
                        b.text != null -> SelectionContainer {
                            Text(
                                messageText(b.text),
                                style = IosType.body,
                                color = textColor,
                                modifier = if (b.photo != null) {
                                    Modifier.padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 5.dp)
                                } else {
                                    Modifier.padding(top = if (b.media != null) 6.dp else 0.dp)
                                },
                            )
                        }
                    }
                }
            }
            if (b.meta != null) {
                Row(
                    Modifier.padding(top = 3.dp, start = 6.dp, end = 6.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (b.working) {
                        CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp, color = ios.secondaryLabel)
                        Spacer(Modifier.width(5.dp))
                    }
                    if (b.tone == Tone.WARN) {
                        Icon(Icons.Filled.Warning, contentDescription = null, tint = metaColor, modifier = Modifier.size(12.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        b.meta,
                        style = IosType.caption.copy(fontWeight = if (b.tone == Tone.NORMAL) FontWeight.Normal else FontWeight.SemiBold),
                        color = metaColor,
                        textAlign = if (out) TextAlign.End else TextAlign.Start,
                    )
                    if (b.tick != WhatsAppTick.NONE) {
                        Spacer(Modifier.width(4.dp))
                        TickIcon(b.tick, 14.dp)
                    }
                }
            }
            if (b.note != null) {
                Text(
                    b.note,
                    modifier = Modifier.padding(top = 2.dp, start = 6.dp, end = 6.dp),
                    style = IosType.footnote,
                    color = ios.secondaryLabel,
                    textAlign = if (out) TextAlign.End else TextAlign.Start,
                )
            }
            if (b.actions.isNotEmpty()) {
                FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, if (out) Alignment.End else Alignment.Start)) {
                    b.actions.forEach { a -> PillButton(a.label, { onAction(a) }, small = true) }
                }
            }
        }
    }
}

/** Someone typing: three dots in a grey bubble, with “Noor is typing…” above it in a group. */
@Composable
private fun TypingBubble(t: WhatsAppItem.Typing) {
    val transition = rememberInfiniteTransition(label = "typing")
    val phase by transition.animateFloat(0f, 3f, infiniteRepeatable(tween(1200), RepeatMode.Restart), label = "dots")
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).semantics(mergeDescendants = true) { contentDescription = t.label }) {
        if (t.group) Text(t.label, style = IosType.caption, color = LinkTheme.colors.whatsAppText, modifier = Modifier.padding(start = 12.dp, bottom = 2.dp))
        Row(
            Modifier.clip(BubbleShape).background(receivedBubbleColor()).padding(horizontal = 14.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(3) { i ->
                val on = phase.toInt() == i
                Box(Modifier.size(7.dp).alpha(if (on) 1f else 0.4f).clip(CircleShape).background(LinkTheme.ios.secondaryLabel))
            }
        }
    }
}

@Composable
private fun OfflineBar(o: WhatsAppOffline, onPrimary: () -> Unit, onTextInstead: () -> Unit) {
    val warn = o.warn
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (warn) LinkTheme.colors.warnContainer else LinkTheme.ios.fill)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Icon(
                if (o.primary == "Resume") Icons.Filled.Pause else Icons.Filled.CloudOff,
                contentDescription = null,
                tint = if (warn) LinkTheme.colors.onWarnContainer else LinkTheme.ios.secondaryLabel,
                modifier = Modifier.padding(top = 2.dp).size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(o.text, style = IosType.subheadline, color = if (warn) LinkTheme.colors.onWarnContainer else LinkTheme.ios.label)
        }
        if (o.primary != null || o.textInstead != null) {
            FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                o.primary?.let { PillButton(it, onPrimary, filled = true, small = true) }
                o.textInstead?.let { PillButton(it, onTextInstead, icon = Icons.Outlined.ChatBubbleOutline, small = true, onClickLabel = "Move the draft to Texts") }
            }
        }
    }
}

@Composable
private fun WaComposer(state: WhatsAppChatUi, onText: (String) -> Unit, onSend: () -> Unit, onRoute: () -> Unit, photos: WhatsAppPhotoActions) {
    val ios = LinkTheme.ios
    val teal = LinkTheme.colors.whatsAppBubble
    val refusal = state.check.message
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)) {
        if (state.canCompose) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(cardColor())
                    .border(if (refusal != null) 1.dp else 0.5.dp, if (refusal != null) ios.red else ios.separator, RoundedCornerShape(24.dp)),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (state.canAttach) AttachButton(state.attachments.size, photos)
                BasicTextField(
                    value = state.text,
                    onValueChange = onText,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { if (refusal != null) error(refusal) },
                    textStyle = IosType.body.copy(color = ios.label),
                    cursorBrush = SolidColor(teal),
                    maxLines = 6,
                    decorationBox = { field ->
                        Box(Modifier.padding(start = if (state.canAttach) 4.dp else 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), contentAlignment = Alignment.CenterStart) {
                            if (state.text.isEmpty()) Text(if (state.attachments.isEmpty()) "WhatsApp message" else "Add a caption", style = IosType.body, color = ios.tertiaryLabel)
                            field()
                        }
                    },
                )
                Box(
                    Modifier.size(48.dp).clip(CircleShape).clickable(enabled = state.sendEnabled, role = Role.Button, onClick = onSend),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(32.dp).clip(CircleShape).background(if (state.sendEnabled) teal else ios.fill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.ArrowUpward,
                            contentDescription = when (state.attachments.size) {
                                0 -> "Send on WhatsApp"
                                1 -> "Send the photo on WhatsApp"
                                else -> "Send ${state.attachments.size} photos on WhatsApp"
                            },
                            tint = if (state.sendEnabled) Color.White else ios.tertiaryLabel,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 10.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClickLabel = "Open WhatsApp on Link", onClick = onRoute)
                    .padding(vertical = 4.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val routeColor = if (state.routeWarn) LinkTheme.colors.onWarnContainer else LinkTheme.colors.whatsAppText
                Icon(
                    when {
                        state.routePaused -> Icons.Filled.Pause
                        state.routeWarn -> Icons.Filled.CloudOff
                        else -> Icons.Rounded.ChatBubble
                    },
                    contentDescription = null,
                    tint = routeColor,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(refusal ?: state.route, style = IosType.caption, color = if (refusal != null) ios.red else routeColor, maxLines = 2)
                if (refusal == null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = routeColor, modifier = Modifier.size(14.dp))
            }
            if (state.check.showCount) {
                Text(
                    "${state.check.count}/${state.check.max}",
                    style = IosType.caption.tabular(),
                    color = if (state.check.count > state.check.max) ios.red else ios.secondaryLabel,
                    modifier = Modifier.semantics { contentDescription = "${state.check.count} of ${state.check.max} characters" },
                )
            }
        }
    }
}

/** The composer's photo button: the camera, or photos from the phone's picker (several at once). */
@Composable
private fun AttachButton(picked: Int, photos: WhatsAppPhotoActions) {
    var open by remember { mutableStateOf(false) }
    val full = picked >= nl.digitalpals.link.domain.WhatsAppPhotoRules.MAX_PICK
    Box {
        Box(
            Modifier.size(48.dp).clip(CircleShape).clickable(enabled = !full, role = Role.Button, onClickLabel = "Add a photo") { open = true },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.AddPhotoAlternate,
                contentDescription = if (full) "No more photos at once" else "Add a photo",
                tint = if (full) LinkTheme.ios.tertiaryLabel else LinkTheme.colors.whatsAppText,
                modifier = Modifier.size(22.dp),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Take a photo") },
                leadingIcon = { Icon(Icons.Rounded.CameraAlt, contentDescription = null) },
                onClick = {
                    open = false
                    photos.camera()
                },
            )
            DropdownMenuItem(
                text = { Text("Choose photos") },
                leadingIcon = { Icon(Icons.Rounded.PhotoLibrary, contentDescription = null) },
                onClick = {
                    open = false
                    photos.gallery()
                },
            )
        }
    }
}

// ---- the WhatsApp page -------------------------------------------------------------------------

@Immutable
data class WhatsAppPageUi(
    val hero: WhatsAppView.Hero,
    val route: List<WhatsAppView.Node>,
    val linked: Boolean,
    val canLink: Boolean,
    val canUnlink: Boolean,
    val number: String? = null,
    val shownAs: String? = null,
    val linkedSince: String? = null,
    val historySince: String? = null,
    val readReceipts: Boolean = true,
    val paused: Boolean = false,
    /** On the home network without Tailscale: settings, link and unlink work. */
    val home: Boolean,
    val busy: Boolean = false,
    val error: String? = null,
    /** The QR code to draw, after an explicit request; never in saved state. */
    val code: InvitationQr.Code? = null,
    val linking: Boolean = false,
    val expired: Boolean = false,
    val removeOnPrimary: Boolean = false,
    val offline: Boolean = false,
    val known: Boolean = true,
    val outboxDamaged: Boolean = false,
) {
    /** Settings, link and unlink can be asked for: at home, nothing on its way, and the Link server answering. */
    val canChange: Boolean get() = home && !busy && !offline
}

class WhatsAppPageActions(
    val back: (() -> Unit)?,
    val keypad: (() -> Unit)?,
    val link: () -> Unit,
    val cancelLink: () -> Unit,
    val unlink: () -> Unit,
    val paused: (Boolean) -> Unit,
    val readReceipts: (Boolean) -> Unit,
    val dismissError: () -> Unit,
    val recoverOutbox: () -> Unit = {},
)

@Composable
internal fun WhatsAppPreferences(
    notify: Boolean,
    suggest: Boolean,
    onNotify: (Boolean) -> Unit,
    onSuggest: (Boolean) -> Unit,
    renew: Boolean = false,
) {
    GroupLabel("WhatsApp on this phone")
    SegGroup {
        row { s ->
            SegSwitch(
                "Notifications",
                notify,
                onNotify,
                s,
                subtitle = "The chat's name only, never the text",
                icon = Icons.Filled.Notifications,
            )
        }
        row { s ->
            SegSwitch(
                nl.digitalpals.link.domain.WhatsAppReplyRules.SETTING_TITLE,
                suggest,
                onSuggest,
                s,
                subtitle = if (renew && !suggest) {
                    nl.digitalpals.link.domain.WhatsAppReplyRules.RENEW_BODY
                } else {
                    nl.digitalpals.link.domain.WhatsAppReplyRules.SETTING_BODY
                },
                icon = Icons.Rounded.AutoAwesome,
            )
        }
    }
}

const val WHATSAPP_QR_TAG = "whatsapp-qr"

/** Settings › WhatsApp: the link's state and route, its account, sending and the link's controls. */
@Composable
fun WhatsAppPage(state: WhatsAppPageUi, actions: WhatsAppPageActions, modifier: Modifier = Modifier) {
    val ios = LinkTheme.ios
    // The QR code never reaches a screenshot, the app switcher or a screen recording.
    SecureWindow(state.code != null)
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = listEnd())) {
        item(key = "nav") {
            NavRow(onBack = actions.back, leading = if (actions.back == null && actions.keypad != null) ({ GlassIconButton(Icons.Rounded.Dialpad, "Keypad", actions.keypad) }) else null) {
                AllPhonesPill()
            }
            LargeTitle("WhatsApp", subtitle = "Linked through the Link server")
        }
        item(key = "hero") { Hero(state) }
        if (state.outboxDamaged) {
            item(key = "outbox") {
                Column(Modifier.fillMaxWidth().padding(horizontal = Seg.Side, vertical = 8.dp)) {
                    ToneCard(CardTone.WARN, padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                        BannerText(Icons.Filled.Info, "Can’t read earlier sends", "Some messages may have arrived. Check WhatsApp on your primary phone before sending again.")
                    }
                    Spacer(Modifier.height(8.dp))
                    BigButton("Recover sending", actions.recoverOutbox, enabled = !state.busy)
                }
            }
        }
        if (state.error != null) {
            item(key = "error") {
                ToneCard(CardTone.ERROR, Modifier.padding(horizontal = Seg.Side, vertical = 6.dp), padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                    Box(Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) { BannerText(Icons.Filled.Info, null, state.error) }
                }
            }
        }
        if (state.removeOnPrimary) {
            item(key = "remove") {
                ToneCard(CardTone.WARN, Modifier.padding(horizontal = Seg.Side, vertical = 6.dp), padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                    BannerText(Icons.Filled.LinkOff, "Remove Link on your primary phone too", "WhatsApp didn't confirm removal. In WhatsApp, go to Linked devices › Link server › Log out.")
                }
            }
        }
        if (!state.home) {
            item(key = "away") {
                ToneCard(CardTone.OUTLINE, Modifier.padding(horizontal = Seg.Side, vertical = 6.dp), padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                    BannerText(Icons.Filled.Info, null, WhatsAppView.AWAY)
                }
            }
        }
        if (state.code != null) {
            item(key = "qr") { LinkCode(state.code, actions.cancelLink) }
        } else if (state.canLink) {
            item(key = "link") {
                Column(Modifier.fillMaxWidth().padding(horizontal = Seg.Side, vertical = 8.dp)) {
                    if (state.expired) Text("The code expired before it was scanned.", style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(start = 6.dp, bottom = 8.dp))
                    BigButton(if (state.linking) "Getting a code…" else WhatsAppView.LINK_WHATSAPP, actions.link, enabled = state.canChange)
                    Text(
                        "Open WhatsApp on your primary phone and go to Linked devices to scan the code.",
                        style = IosType.footnote,
                        color = ios.secondaryLabel,
                        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp),
                    )
                }
            }
        }
        if (state.linked) {
            item(key = "link-h") { GroupLabel("This link") }
            item(key = "link-g") {
                SegGroup {
                    state.number?.let { n -> row { s -> SegItem("WhatsApp number", s, subtitle = n, icon = Icons.Rounded.ChatBubble, iconTint = LinkTheme.colors.whatsApp) } }
                    state.shownAs?.let { a -> row { s -> SegItem("Name in Linked devices", s, subtitle = a, icon = Icons.Rounded.Devices, iconTint = ios.gray) } }
                    state.linkedSince?.let { d -> row { s -> SegItem("Linked since", s, subtitle = d, icon = Icons.Rounded.TabletAndroid, iconTint = ios.tint) } }
                    state.historySince?.let { d -> row { s -> SegItem("Oldest message on Link", s, subtitle = "$d · Scroll up in a chat to load older messages", icon = Icons.Filled.Schedule, iconTint = ios.indigo) } }
                }
            }
            item(key = "send-h") { GroupLabel("Sending") }
            item(key = "send-g") {
                SegGroup {
                    row { s ->
                        SegSwitch(
                            "Read receipts",
                            state.readReceipts,
                            { actions.readReceipts(it) },
                            s,
                            subtitle = "Others see when you've read it in Link",
                            icon = Icons.Rounded.DoneAll,
                            enabled = state.canChange && !state.paused,
                            pending = state.busy,
                        )
                    }
                    row { s -> SegItem("If WhatsApp is offline", s, subtitle = "Your draft stays on this phone. Link never sends a text instead.", icon = Icons.Filled.CloudOff, iconTint = ios.orange) }
                }
            }
        }
        if (state.canUnlink) {
            item(key = "ctl-h") { GroupLabel("Link") }
            item(key = "ctl-g") {
                SegGroup {
                    // Pause is a linked session's: not for what is left of a link WhatsApp removed.
                    if (state.linked) {
                        row { s ->
                            SegSwitch(
                                "Pause on Link",
                                state.paused,
                                { actions.paused(it) },
                                s,
                                subtitle = "Nothing is sent or received on Link. WhatsApp still works on your primary phone.",
                                icon = Icons.Filled.PauseCircle,
                                enabled = state.canChange,
                                pending = state.busy,
                            )
                        }
                    }
                    row { s ->
                        SegItem(
                            "Unlink this device",
                            s,
                            icon = Icons.Filled.LinkOff,
                            iconTint = ios.red,
                            titleColor = if (state.canChange) ios.red else ios.tertiaryLabel,
                            onClick = if (state.canChange) actions.unlink else null,
                            onClickLabel = "Unlink WhatsApp from Link",
                        )
                    }
                }
            }
        }
        item(key = "footer") { GroupFooter(WhatsAppView.FOOTER, Modifier.padding(top = 4.dp)) }
    }
}

@Composable
private fun Hero(state: WhatsAppPageUi) {
    val ios = LinkTheme.ios
    val warn = state.hero.tone != Tone.NORMAL
    val bg = if (ios.dark) {
        Brush.verticalGradient(listOf(Color(0xFF10262B), Color(0xFF14181F)))
    } else {
        Brush.verticalGradient(listOf(Color(0xFFE4F4F7), Color(0xFFF3F7FD)))
    }
    Column(
        Modifier
            .padding(horizontal = Seg.Side, vertical = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(bg)
            .border(0.5.dp, ios.separator, RoundedCornerShape(22.dp))
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(if (warn) LinkTheme.colors.warnContainer else ios.tint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    when {
                        warn && state.offline -> Icons.Filled.CloudOff
                        warn && state.paused -> Icons.Filled.Pause
                        warn -> Icons.Filled.Warning
                        state.code != null -> Icons.Filled.QrCode2
                        state.linked -> Icons.Filled.Check
                        else -> Icons.Filled.LinkOff
                    },
                    contentDescription = null,
                    tint = if (warn) LinkTheme.colors.onWarnContainer else ios.onTint,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(state.hero.title, style = IosType.title2, color = ios.label)
                Text(state.hero.body, style = IosType.subheadline, color = ios.secondaryLabel)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.Top) {
            state.route.forEachIndexed { i, n ->
                if (i > 0) Box(Modifier.weight(0.5f).padding(top = 21.dp).height(1.5.dp).background(LinkTheme.colors.whatsApp.copy(alpha = 0.35f)))
                RouteNode(n, i, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RouteNode(n: WhatsAppView.Node, index: Int, modifier: Modifier) {
    val ios = LinkTheme.ios
    val icon = when (index) {
        0 -> Icons.Rounded.Smartphone
        1 -> Icons.Rounded.ChatBubble
        else -> Icons.Rounded.Dns
    }
    Column(modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(42.dp).clip(CircleShape).background(cardColor()).border(1.dp, if (n.warn) LinkTheme.colors.onWarnContainer.copy(alpha = 0.5f) else ios.tint.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = if (index == 1) LinkTheme.colors.whatsApp else ios.tint, modifier = Modifier.size(20.dp))
        }
        Text(n.name, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = ios.label, modifier = Modifier.padding(top = 6.dp), maxLines = 1)
        Text(n.word, style = IosType.caption, color = if (n.warn) LinkTheme.colors.onWarnContainer else ios.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The QR code to scan with WhatsApp on your primary phone: renewed before it expires, gone on Cancel or in the background. */
@Composable
private fun LinkCode(code: InvitationQr.Code, onCancel: () -> Unit) {
    val ios = LinkTheme.ios
    Column(
        Modifier.padding(horizontal = Seg.Side, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(cardColor()).padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Scan with your primary phone", style = IosType.headline, color = ios.label)
        Text(
            "WhatsApp › Linked devices › Link a device",
            style = IosType.footnote,
            color = ios.secondaryLabel,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
        )
        QrImage(code, WHATSAPP_QR_TAG, "QR code for WhatsApp on your primary phone")
        Text("The code renews by itself.", style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 10.dp))
        PillButton("Cancel", onCancel, Modifier.padding(top = 10.dp))
    }
}

// ---- dialogs -----------------------------------------------------------------------------------

@Composable
fun RecoverOutboxDialog(onCancel: () -> Unit, onConfirm: () -> Unit) {
    LinkDialog(
        title = "Set aside damaged outbox?",
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Set aside", onConfirm, emphasized = true)
        },
    ) {
        Text("This phone will keep the damaged file encrypted. Link can’t check unreadable sends. Nothing will be sent again.")
    }
}

@Composable
fun SuggestRepliesDialog(onCancel: () -> Unit, onConfirm: () -> Unit) {
    LinkDialog(
        title = nl.digitalpals.link.domain.WhatsAppReplyRules.CONFIRM_TITLE,
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Turn on", onConfirm, emphasized = true)
        },
    ) {
        Text(nl.digitalpals.link.domain.WhatsAppReplyRules.CONFIRM_BODY)
    }
}

@Composable
fun UnlinkWhatsAppDialog(onCancel: () -> Unit, onUnlink: () -> Unit) {
    LinkDialog(
        title = WhatsAppView.UNLINK_TITLE,
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Unlink", onUnlink, destructive = true, emphasized = true)
        },
    ) {
        Text(WhatsAppView.UNLINK_BODY)
    }
}

/** A call from a WhatsApp chat goes out on your mobile number through the Gateway, after this. */
@Composable
fun CallFromWhatsAppDialog(name: String, onCancel: () -> Unit, onCall: () -> Unit) {
    LinkDialog(
        title = "Call $name?",
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Call", onCall, emphasized = true)
        },
    ) {
        Text(WhatsAppView.CALL_BODY)
    }
}

// ---- new message -------------------------------------------------------------------------------

/** New message's lane: WhatsApp or Text, and where the message goes. */
@Composable
fun NewMessageLaneHeader(lane: MessageLane, caption: String, warn: Boolean, onLane: (MessageLane) -> Unit) {
    val ios = LinkTheme.ios
    Column(Modifier.fillMaxWidth().padding(start = Seg.Side, end = Seg.Side, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(ios.fill).padding(3.dp).selectableGroup()) {
            LaneSegment(Icons.Rounded.ChatBubble, "WhatsApp", 0, LinkTheme.colors.whatsApp, lane == MessageLane.WHATSAPP, Modifier.weight(1f)) { onLane(MessageLane.WHATSAPP) }
            LaneSegment(Icons.Outlined.ChatBubbleOutline, "Text", 0, ios.tint, lane == MessageLane.TEXTS, Modifier.weight(1f)) { onLane(MessageLane.TEXTS) }
        }
        Row(Modifier.padding(start = 6.dp, top = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
            val color = when {
                warn -> LinkTheme.colors.onWarnContainer
                lane == MessageLane.WHATSAPP -> LinkTheme.colors.whatsAppText
                else -> ios.tint
            }
            Icon(if (lane == MessageLane.WHATSAPP) Icons.Rounded.ChatBubble else Icons.Outlined.ChatBubbleOutline, contentDescription = null, tint = color, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(6.dp))
            Text(caption, style = IosType.footnote, color = color)
        }
    }
}

@Immutable
data class WhatsAppLookupUi(
    val canLook: Boolean,
    val busy: Boolean = false,
    val notOnWhatsApp: Boolean = false,
    val error: String? = null,
)

/**
 * The WhatsApp lane's foot in New message: Next looks the number up (only on this tap, 5 a
 * minute), then opens the chat or a first message to it. Nothing is sent from here.
 */
@Composable
fun WhatsAppLookupBar(state: WhatsAppLookupUi, onNext: () -> Unit, onText: () -> Unit) {
    val ios = LinkTheme.ios
    Column(Modifier.fillMaxWidth().padding(start = Seg.Side, end = Seg.Side, top = 8.dp, bottom = 12.dp)) {
        when {
            state.busy -> Row(Modifier.padding(bottom = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LinkTheme.colors.whatsApp)
                Spacer(Modifier.width(8.dp))
                Text("Checking WhatsApp…", style = IosType.subheadline, color = ios.secondaryLabel)
            }
            state.notOnWhatsApp -> Column(Modifier.padding(bottom = 8.dp)) {
                Text("This number isn't on WhatsApp.", style = IosType.subheadline, color = ios.label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                PillButton("Send a text instead", onText, Modifier.padding(top = 6.dp), icon = Icons.Outlined.ChatBubbleOutline, small = true)
            }
            state.error != null -> Text(state.error, style = IosType.subheadline, color = ios.red, modifier = Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
        BigButton("Next", onNext, enabled = state.canLook && !state.busy)
    }
}
