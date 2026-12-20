package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.BodyCheck
import nl.digitalpals.link.domain.BubbleAction
import nl.digitalpals.link.domain.ConversationRow
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.PersonRow
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.domain.ThreadItem
import nl.digitalpals.link.domain.Tone
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

@Immutable
data class MessagesUiState(
    val rows: List<ConversationRow> = emptyList(),
    /** The status banner (docs/sms.md 5.1), or null. */
    val banner: String? = null,
    val offline: Boolean = false,
    /** Nothing loaded yet. */
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    /** Unfolded: the conversation open on the right. */
    val selectedPeer: String? = null,
    /** The line isn't ready: the banner over the list (null when it is). */
    val line: LineStatus? = null,
)

/** The composer under a conversation or a new message. */
@Immutable
data class ComposerState(
    val text: String = "",
    val check: BodyCheck,
    /** Shown instead of the composer: SMS off on the server, or a sender that can't be answered. */
    val blocked: String? = null,
    /** Other reasons Send is off (no recipient yet). */
    val canSend: Boolean = true,
    /** The route under the pill when the person also has WhatsApp: “Text from the Gateway”. */
    val route: String? = null,
) {
    val sendEnabled: Boolean get() = blocked == null && canSend && check.ok
}

@Immutable
data class ConversationUiState(
    val title: String,
    val subtitle: String? = null,
    val items: List<ThreadItem> = emptyList(),
    /** Show the call button. */
    val callable: Boolean = false,
    val banner: String? = null,
    val composer: ComposerState,
    /** The round avatar over the name at the top (null: from the title). */
    val avatar: AvatarSpec? = null,
)

@Immutable
data class NewMessageUiState(
    val to: String = "",
    val toError: String? = null,
    /** The contact for the typed number, from this phone's address book. */
    val toName: String? = null,
    val banner: String? = null,
    val composer: ComposerState,
    /** Contacts matching what's typed in To, one row per number. */
    val suggestions: List<PersonRow> = emptyList(),
)

// ---- the inbox ---------------------------------------------------------------------------------

/** The nav row's round glass button that starts a text (design B; no floating button). */
const val NEW_MESSAGE = "New message"

/**
 * The shared inbox (design B): one row per conversation, newest first, with names and avatars,
 * in one rounded group with inset hairlines under the Large Title. New message is the glass
 * button in the nav row ([LinkSearchBar]'s `onNewMessage`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagesScreen(
    state: MessagesUiState,
    onOpen: (ConversationRow) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    /** A long press on a number's conversation: Add to favourites, Copy number. */
    onLongPress: (ConversationRow) -> Unit = {},
    onLineBanner: () -> Unit = {},
    /** A conversation swiped away: delete all of it (null: rows don't swipe). */
    onDelete: ((ConversationRow) -> Unit)? = null,
    /** The line under the list: which lane this is, when Messages has two. */
    footer: String? = null,
    /** The line over the list when Messages has two lanes: how texts reach the line ([TEXTS_LANE_HEADER]). */
    header: String? = null,
) {
    Column(modifier.fillMaxSize()) {
        state.line?.let { LineBanner(it, onLineBanner, Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 8.dp)) }
        PullToRefreshBox(
            isRefreshing = state.refreshing && !state.loading,
            onRefresh = onRefresh,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            // With its line on top, the list starts where WhatsApp's lane starts beside it.
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = if (header != null) 0.dp else 4.dp, bottom = listEnd())) {
                if (header != null) item(key = "header") { TextsLaneLine(header) }
                if (state.banner != null) {
                    item(key = "banner") { MessagesBanner(state.banner, state.offline, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 4.dp, bottom = 12.dp)) }
                }
                when {
                    state.loading -> items(5, key = { "skeleton$it" }) { ConversationSkeleton(it, segShape(it, 5)) }
                    state.rows.isEmpty() -> item(key = "empty") {
                        EmptyState(
                            Icons.AutoMirrored.Filled.Chat,
                            "No messages yet",
                            body = "Texts to and from your mobile number show here, on every phone with Link.",
                        )
                    }
                    else -> itemsIndexed(state.rows, key = { _, row -> row.peer }) { i, row ->
                        val shape = segShape(i, state.rows.size)
                        val item = @Composable {
                            ConversationRowItem(
                                row,
                                selected = row.peer == state.selectedPeer,
                                onClick = { onOpen(row) },
                                onLongPress = if (SmsRules.isNumber(row.peer)) ({ onLongPress(row) }) else null,
                                shape = shape,
                            )
                        }
                        Box(Modifier.padding(start = Seg.Side, end = Seg.Side, top = if (i == 0) 0.dp else Seg.Gap)) {
                            if (onDelete != null) {
                                SwipeToDelete(onDelete = { onDelete(row) }, shape = shape, color = cardColor(), separatorInset = CONVERSATION_TEXT_START) { item() }
                            } else {
                                Box(Modifier.rowSeparator(shape, LinkTheme.ios.separator, inset = CONVERSATION_TEXT_START)) { item() }
                            }
                        }
                    }
                }
                if (footer != null) item(key = "footer") { LaneFooter(footer) }
            }
        }
    }
}

/** Where a conversation row's text (and its hairline) starts: past the 44 dp avatar. */
internal val CONVERSATION_TEXT_START = 72.dp

/** A contact's initials on their tint, a person glyph for a number, a sender's first letter (“O” for Odido). */
fun conversationAvatar(peer: String, title: String): AvatarSpec = when {
    !SmsRules.isNumber(peer) -> AvatarSpec(title.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString(), -1)
    title != SmsRules.title(peer) -> AvatarSpec.of(title)
    else -> AvatarSpec.NUMBER
}

@Composable
private fun MessagesBanner(text: String, offline: Boolean, modifier: Modifier = Modifier) {
    ToneCard(if (offline) CardTone.HIGH else CardTone.WARN, modifier, padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            BannerText(if (offline) Icons.Filled.CloudOff else Icons.Filled.Info, null, text)
        }
    }
}

/**
 * A conversation in a list (iOS Messages): the avatar, the name with the time and a chevron at
 * the end, two lines of the latest text, and the unread count in blue.
 */
@Composable
internal fun ConversationRowItem(
    row: ConversationRow,
    selected: Boolean,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)?,
    /** In a rounded group (the inbox, search); null for a plain row. */
    shape: Shape? = null,
) {
    val colors = MaterialTheme.colorScheme
    val ios = LinkTheme.ios
    val unread = row.unread > 0
    val previewColor = when (row.previewTone) {
        Tone.WARN -> LinkTheme.colors.onWarnContainer
        Tone.ERROR -> ios.red
        Tone.NORMAL -> if (unread) ios.label else ios.secondaryLabel
    }
    Row(
        Modifier
            .clip(shape ?: RoundedCornerShape(0.dp))
            .background(
                when {
                    selected -> colors.secondaryContainer
                    shape != null -> cardColor()
                    else -> Color.Transparent
                },
            )
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .pressable(onClick = onClick, onLongClick = onLongPress, onClickLabel = "Open conversation", onLongClickLabel = "More for this number")
            .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Worked out once per row, not at every recomposition (it formats the number to compare).
        PersonAvatar(remember(row.peer, row.title) { conversationAvatar(row.peer, row.title) }, size = 44.dp, fontSize = 17.sp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    row.title,
                    style = IosType.body.copy(fontWeight = FontWeight.SemiBold),
                    color = ios.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    row.time,
                    style = IosType.subheadline.tabular(),
                    color = if (unread) colors.primary else ios.secondaryLabel,
                    maxLines = 1,
                )
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = ios.tertiaryLabel, modifier = Modifier.size(18.dp))
            }
            Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    row.preview,
                    style = IosType.subheadline.copy(fontWeight = if (unread) FontWeight.Medium else FontWeight.Normal),
                    color = previewColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (unread) {
                    Box(
                        Modifier
                            .padding(top = 1.dp, end = 4.dp)
                            .heightIn(min = 20.dp)
                            .clip(CircleShape)
                            .background(colors.primary)
                            .padding(horizontal = 7.dp, vertical = 1.dp)
                            .semantics { contentDescription = if (row.unread == 1) "1 unread message" else "${row.unread} unread messages" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(row.unread.toString(), style = IosType.caption.copy(fontWeight = FontWeight.SemiBold), color = LinkTheme.ios.onTint)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConversationSkeleton(index: Int, shape: Shape) {
    Row(
        Modifier
            .groupRow(shape, inset = CONVERSATION_TEXT_START)
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics { if (index == 0) contentDescription = "Loading messages" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(LinkTheme.ios.fill),
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SkeletonBar(width = if (index % 2 == 0) 130.dp else 110.dp, height = 14.dp)
            SkeletonBar(width = if (index % 3 == 0) 200.dp else 170.dp, height = 12.dp)
        }
    }
}

// ---- one conversation --------------------------------------------------------------------------

/**
 * One conversation (iMessage): the round avatar and name centred at the top between the glass
 * Back and Call buttons, bubbles oldest first with the newest at the bottom (sent in blue with
 * white text on the right, received in grey on the left), and the composer's pill under them.
 */
@Composable
fun ConversationScreen(
    state: ConversationUiState,
    onBack: (() -> Unit)?,
    onCall: () -> Unit,
    onText: (String) -> Unit,
    onSend: () -> Unit,
    onAction: (ThreadItem.Bubble, BubbleAction) -> Unit,
    modifier: Modifier = Modifier,
    /** The title: opens the person page (numbers only); null for a sender's name. */
    onTitle: (() -> Unit)? = null,
    /** Unfolded, in place of the back arrow: closes the conversation and shows the keypad. */
    onKeypad: (() -> Unit)? = null,
    /** Long-press › Delete on a message the server holds (null: a long press selects text, as before). */
    onDeleteBubble: ((ThreadItem.Bubble) -> Unit)? = null,
    /** The person's WhatsApp and Texts switch, under the name in place of the number. */
    lanes: (@Composable () -> Unit)? = null,
) {
    // Read out of the state once: the list's content doesn't capture the state, so a
    // character typed (only the composer changes) leaves the bubbles alone.
    val items = state.items
    Column(
        modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        ConversationTopBar(state.title, if (lanes != null) null else state.subtitle, state.avatar, onBack, if (state.callable) onCall else null, onTitle, onKeypad, lanes)
        if (state.banner != null) MessagesBanner(state.banner, offline = false, Modifier.padding(horizontal = Seg.Side, vertical = 4.dp))
        // Reversed, so the newest bubble sits just above the composer and the list stays anchored there.
        LazyColumn(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            items(items.asReversed(), key = { it.key }) { item ->
                when (item) {
                    is ThreadItem.Day -> DayHeader(item.label)
                    is ThreadItem.Bubble -> BubbleItem(
                        item,
                        onAction = { action -> onAction(item, action) },
                        // A message the server holds; one still being sent has its own Delete when refused.
                        onDelete = onDeleteBubble?.takeIf { item.messageId != null }?.let { { it(item) } },
                    )
                }
            }
        }
        Composer(state.composer, onText, onSend)
    }
}

@Composable
private fun ConversationTopBar(
    title: String,
    subtitle: String?,
    avatar: AvatarSpec?,
    onBack: (() -> Unit)?,
    onCall: (() -> Unit)?,
    onTitle: (() -> Unit)?,
    onKeypad: (() -> Unit)?,
    lanes: (@Composable () -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 6.dp),
    ) {
        Box(Modifier.align(Alignment.TopStart).padding(top = 4.dp)) {
            if (onBack != null) {
                BackButton(onBack)
            } else if (onKeypad != null) {
                GlassIconButton(Icons.Rounded.Dialpad, "Keypad", onKeypad)
            }
        }
        Column(Modifier.align(Alignment.TopCenter).padding(horizontal = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .then(if (onTitle != null) Modifier.clickable(onClickLabel = "Open $title's page", onClick = onTitle) else Modifier)
                    .padding(horizontal = 10.dp, vertical = 2.dp)
                    .semantics(mergeDescendants = true) {},
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PersonAvatar(avatar ?: remember(title) { AvatarSpec.of(title) }, size = 52.dp, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Row(Modifier.padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = ios.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (onTitle != null) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = ios.tertiaryLabel, modifier = Modifier.size(16.dp))
                    }
                }
                if (subtitle != null) {
                    Text(subtitle, style = IosType.caption, color = ios.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            // The person's WhatsApp and Texts: apart from the title, so each lane is its own tab.
            if (lanes != null) Box(Modifier.padding(top = 4.dp)) { lanes() }
        }
        if (onCall != null) {
            GlassIconButton(Icons.Rounded.Call, "Call $title", onCall, Modifier.align(Alignment.TopEnd).padding(top = 4.dp))
        }
    }
}

@Composable
private fun DayHeader(label: String) {
    Text(
        label,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp, bottom = 8.dp),
        style = IosType.caption.copy(fontWeight = FontWeight.SemiBold),
        color = LinkTheme.ios.secondaryLabel,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun BubbleItem(bubble: ThreadItem.Bubble, onAction: (BubbleAction) -> Unit, onDelete: (() -> Unit)? = null) {
    val ios = LinkTheme.ios
    val out = bubble.outgoing
    val statusColor = when (bubble.tone) {
        Tone.WARN -> LinkTheme.colors.onWarnContainer
        Tone.ERROR -> ios.red
        Tone.NORMAL -> ios.secondaryLabel
    }
    Box(Modifier.fillMaxWidth().padding(vertical = 3.dp), contentAlignment = if (out) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(Modifier.fillMaxWidth(0.8f), horizontalAlignment = if (out) Alignment.End else Alignment.Start) {
            if (onDelete == null) {
                // Long-press selects and copies, as in other messaging apps.
                ChatBubble(out) {
                    SelectionContainer {
                        Text(messageText(bubble.body), style = IosType.body, color = bubbleTextColor(out))
                    }
                }
            } else {
                BubbleWithMenu(bubble.body, out, onDelete)
            }
            Text(
                bubble.status,
                modifier = Modifier
                    .padding(top = 3.dp, start = 6.dp, end = 6.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = IosType.caption.copy(fontWeight = if (bubble.tone == Tone.NORMAL) FontWeight.Normal else FontWeight.SemiBold),
                color = statusColor,
                textAlign = if (out) TextAlign.End else TextAlign.Start,
            )
            if (bubble.note != null) {
                Text(
                    bubble.note,
                    modifier = Modifier.padding(top = 2.dp, start = 6.dp, end = 6.dp),
                    style = IosType.footnote,
                    color = ios.secondaryLabel,
                    textAlign = if (out) TextAlign.End else TextAlign.Start,
                )
            }
            if (bubble.actions.isNotEmpty()) {
                FlowRow(
                    Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, if (out) Alignment.End else Alignment.Start),
                ) {
                    bubble.actions.forEach { action -> PillButton(action.label, { onAction(action) }) }
                }
            }
        }
    }
}

/** A bubble whose long press opens Copy and Delete. */
@Composable
private fun BubbleWithMenu(body: String, out: Boolean, onDelete: () -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    Box {
        ChatBubble(
            out,
            Modifier.pressable(onClick = {}, onLongClick = { menu = true }, onLongClickLabel = "Copy or delete"),
        ) {
            Text(messageText(body), style = IosType.body, color = bubbleTextColor(out))
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = RoundedCornerShape(14.dp)) {
            DropdownMenuItem(
                text = { Text("Copy") },
                leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null) },
                onClick = {
                    menu = false
                    SystemAccess.copy(context, "Message", body)
                },
            )
            DropdownMenuItem(
                text = { Text("Delete", color = LinkTheme.ios.red) },
                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null, tint = LinkTheme.ios.red) },
                onClick = {
                    menu = false
                    onDelete()
                },
            )
        }
    }
}

/**
 * The composer (iMessage): a rounded pill with “Text message” and the round blue send button
 * at its end (grey while the text can't go), the refusal and the character count under it.
 */
@Composable
private fun Composer(state: ComposerState, onText: (String) -> Unit, onSend: () -> Unit) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    if (state.blocked != null) {
        ToneCard(CardTone.OUTLINE, Modifier.padding(16.dp), padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            BannerText(Icons.Filled.Info, null, state.blocked)
        }
        return
    }
    val refusal = state.check.message
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(cardColor())
                .border(if (refusal != null) 1.dp else 0.5.dp, if (refusal != null) ios.red else ios.separator, RoundedCornerShape(24.dp)),
            verticalAlignment = Alignment.Bottom,
        ) {
            // The padding is inside the field (its decoration), so a tap anywhere on the pill but
            // Send focuses it; TalkBack hears the refusal as the field's error, as on main.
            BasicTextField(
                value = state.text,
                onValueChange = onText,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .semantics { if (refusal != null) error(refusal) },
                textStyle = IosType.body.copy(color = ios.label),
                cursorBrush = SolidColor(tint),
                maxLines = 5,
                decorationBox = { field ->
                    Box(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), contentAlignment = Alignment.CenterStart) {
                        if (state.text.isEmpty()) Text("Text message", style = IosType.body, color = ios.tertiaryLabel)
                        field()
                    }
                },
            )
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(enabled = state.sendEnabled, role = Role.Button, onClick = onSend),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(if (state.sendEnabled) tint else ios.fill),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = "Send",
                        tint = if (state.sendEnabled) ios.onTint else ios.tertiaryLabel,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            val route = state.route
            if (state.check.message == null && route != null) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null, tint = tint, modifier = Modifier.size(12.dp))
                    Text(route, style = IosType.caption, color = tint, modifier = Modifier.padding(start = 5.dp))
                }
            } else {
                Text(
                    state.check.message ?: "",
                    modifier = Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    style = IosType.footnote,
                    color = ios.red,
                )
            }
            Text(
                "${state.check.count}/${state.check.max}",
                modifier = Modifier.semantics { contentDescription = "${state.check.count} of ${state.check.max} characters" },
                style = IosType.caption.tabular(),
                color = if (state.check.count > state.check.max) ios.red else ios.secondaryLabel,
            )
        }
    }
}

// ---- new message -------------------------------------------------------------------------------

/**
 * A new message: the recipient, then the composer. Typing in To suggests contacts
 * by name or number (board 5), one row per number; picking one fills its number in.
 * After a send it becomes that conversation.
 */
@Composable
fun NewMessageScreen(
    state: NewMessageUiState,
    onBack: (() -> Unit)?,
    onTo: (String) -> Unit,
    onText: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the system's contact picker; null hides the button. */
    onPickContact: (() -> Unit)? = null,
    /** A suggestion: its number goes into To. */
    onPick: (PersonRow) -> Unit = {},
    /** Under the title: the WhatsApp and Text switch with where the message goes. */
    header: (@Composable () -> Unit)? = null,
    /** In place of the composer (the WhatsApp lane's lookup). */
    bottom: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        NavRow(onBack = onBack, title = NEW_MESSAGE)
        header?.invoke()
        OutlinedTextField(
            value = state.to,
            onValueChange = onTo,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Seg.Side),
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = LinkTheme.ios.separator),
            label = { Text("To") },
            placeholder = { Text("Name or number") },
            singleLine = true,
            isError = state.toError != null,
            // A refusal, or the contact and what kind of number it is (“Mobile”), as the iPhone shows it.
            supportingText = (state.toError ?: listOfNotNull(state.toName, PhoneFormat.kindLabel(state.to)).joinToString(" · ").ifEmpty { null })
                ?.let { { Text(it) } },
            trailingIcon = onPickContact?.let {
                {
                    IconButton(onClick = it) { Icon(Icons.Filled.Contacts, contentDescription = "Pick a contact") }
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
        )
        if (state.banner != null) MessagesBanner(state.banner, offline = false, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        if (state.suggestions.isNotEmpty()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
                item(key = "h") { GroupLabel("Contacts") }
                itemsIndexed(state.suggestions, key = { _, row -> row.number }) { i, row ->
                    Box(Modifier.groupRow(segShape(i, state.suggestions.size))) {
                        PersonRowItem(row = row, onClick = { onPick(row) }, onClickLabel = "Send to ${row.title}", minHeight = 64.dp)
                    }
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (bottom != null) bottom() else Composer(state.composer, onText, onSend)
    }
}
