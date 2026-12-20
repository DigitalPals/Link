package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.ConversationSearchRules
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.domain.ConversationRow
import nl.digitalpals.link.domain.PersonRow
import nl.digitalpals.link.domain.RecentRow
import nl.digitalpals.link.domain.StatusRules
import nl.digitalpals.link.store.StatusController
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/** The search bar's words on Calls, Messages and Contacts. */
const val SEARCH_ALL = "Search people, calls, texts"

/** Without contacts the search finds numbers, calls and texts. */
const val SEARCH_NUMBERS = "Search numbers, calls, texts"

/**
 * One search for the three lists (docs/design/android-redesign, “Calls”): people first (favourites,
 * contacts, then numbers from recents and messages, [nl.digitalpals.link.domain.People.search]),
 * then the calls and the conversations that match.
 */
@Immutable
data class SearchUiState(
    val active: Boolean = false,
    val query: String = "",
    val contactsAllowed: Boolean = true,
    val people: List<PersonRow> = emptyList(),
    val calls: List<RecentRow> = emptyList(),
    val texts: List<ConversationRow> = emptyList(),
    /** Calls whose transcript or summary has the words (POST /v1/history/search), newest first. */
    val conversations: List<RecentRow> = emptyList(),
    /** Each of [conversations]' summary line, by call id. */
    val conversationSummaries: Map<String, String> = emptyMap(),
    /** The section shows: Link has the search, and words were typed. */
    val conversationsShown: Boolean = false,
    val conversationsLoading: Boolean = false,
    /** Too long, or no answer: one line in the section ([conversationsRetry] adds Try again). */
    val conversationsNote: String? = null,
    val conversationsRetry: Boolean = false,
    val conversationsMore: Boolean = false,
    /** WhatsApp chats and messages that matched (POST /v1/whatsapp/search), when Link has WhatsApp. */
    val whatsApp: List<nl.digitalpals.link.domain.WhatsAppChatRow> = emptyList(),
    val whatsAppShown: Boolean = false,
    val whatsAppLoading: Boolean = false,
    val whatsAppNote: String? = null,
) {
    val placeholder: String get() = if (contactsAllowed) SEARCH_ALL else SEARCH_NUMBERS
}

/**
 * The top of Calls, Messages and Contacts (design B's nav row): the Pixel's signal at the start
 * ([signal]: a tap opens the Link tab), and round glass buttons for search and Settings
 * ([onSettings], marked while [settingsOpen]) at the end. While the search is open it is the
 * search field, with ✕ to close it. The tab's Large Title sits under it (HomeScreen).
 */
@Composable
fun LinkSearchBar(
    state: SearchUiState,
    onActivate: () -> Unit,
    onQuery: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    signal: (@Composable () -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    settingsOpen: Boolean = false,
    /** On Messages: the round glass New message button in the nav row (design B, no floating button). */
    onNewMessage: (() -> Unit)? = null,
) {
    if (state.active) {
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = Seg.Side, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SearchPill(
                query = state.query,
                active = true,
                placeholder = state.placeholder,
                onActivate = onActivate,
                onQuery = onQuery,
                onClose = onClose,
                showBack = false,
                modifier = Modifier.weight(1f),
            )
            GlassIconButton(Icons.Rounded.Close, "Close search", onClose)
        }
    } else {
        NavRow(
            modifier.padding(top = 4.dp),
            leading = signal?.let { s -> { Box(Modifier.padding(start = 8.dp)) { s() } } },
            actions = {
                GlassIconButton(Icons.Rounded.Search, state.placeholder, onActivate, onClickLabel = state.placeholder)
                onNewMessage?.let { GlassIconButton(Icons.Rounded.Edit, NEW_MESSAGE, it, onClickLabel = NEW_MESSAGE) }
                onSettings?.let { SettingsButton(it, selected = settingsOpen) }
            },
        )
    }
}

/** The Pixel's bars as a small glass capsule at the top of a tab; a tap opens the Link tab. */
@Composable
fun SignalChip(bars: StatusRules.Bars, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .clickable(
                interactionSource = null,
                indication = null,
                onClickLabel = "Open Link",
                role = Role.Button,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) { contentDescription = bars.description },
        contentAlignment = Alignment.Center,
    ) {
        GlassPill(compact = true) {
            SignalBars(bars, height = 14.dp)
        }
    }
}

/** The chip kept current; nothing when no Gateway is paired. */
@Composable
fun SignalChipEntry(controller: StatusController, onOpen: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    state.bars(System.currentTimeMillis())?.let { SignalChip(it, onOpen) }
}

/** What the search found, in place of the list. */
@Composable
fun SearchResults(
    state: SearchUiState,
    onOpen: (PersonRow) -> Unit,
    onCall: (PersonRow) -> Unit,
    modifier: Modifier = Modifier,
    /** A call that matched: its person page, or a withheld call's detail. */
    onOpenCall: (RecentRow) -> Unit = {},
    onOpenText: (ConversationRow) -> Unit = {},
    /** A call found by what was said: its detail. */
    onOpenConversation: (RecentRow) -> Unit = {},
    onMoreConversations: () -> Unit = {},
    onRetryConversations: () -> Unit = {},
    /** A WhatsApp chat or message that matched: its chat, in the WhatsApp lane. */
    onOpenWhatsApp: (nl.digitalpals.link.domain.WhatsAppChatRow) -> Unit = {},
) {
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp + LocalTabBarInset.current)) {
        if (state.query.isNotBlank() && state.people.isEmpty() && state.calls.isEmpty() && state.texts.isEmpty() && !state.conversationsShown && !state.whatsAppShown) {
            item(key = "none") { EmptyState(Icons.Filled.SearchOff, "No matches", body = "Search by a name, or by digits of a number.") }
        }
        var last: PersonRow.Kind? = null
        // Each kind is a rounded group (design B): a row's place in its group gives its shape.
        val counts = state.people.groupingBy { it.kind }.eachCount()
        var inGroup = 0
        // Keyed by what the row is, not where it is: a row keeps its key as typing narrows the results.
        val used = HashSet<String>()
        state.people.forEachIndexed { i, row ->
            if (row.kind != last) {
                val label = when (row.kind) {
                    PersonRow.Kind.FAVOURITE -> "Favourites"
                    PersonRow.Kind.CONTACT -> "Contacts"
                    PersonRow.Kind.NUMBER -> "Recents and Messages"
                }
                item(key = "h:" + row.kind) { GroupLabel(label) }
                last = row.kind
                inGroup = 0
            }
            val shape = segShape(inGroup++, counts[row.kind] ?: 1)
            val key = "r:${row.kind}:${row.number}"
            // Each number shows once; should one ever show twice, its place keeps the key unique.
            item(key = if (used.add(key)) key else "$key:$i") {
                Box(Modifier.groupRow(shape)) {
                    PersonRowItem(row, onClick = { onOpen(row) }, onCall = { onCall(row) }, onClickLabel = "Open page")
                }
            }
        }
        if (state.calls.isNotEmpty()) {
            item(key = "h:calls") { GroupLabel("Calls") }
            state.calls.forEachIndexed { i, row ->
                item(key = "call:" + row.callId) {
                    Box(Modifier.groupRow(segShape(i, state.calls.size))) { SearchCallRow(row) { onOpenCall(row) } }
                }
            }
        }
        if (state.texts.isNotEmpty()) {
            item(key = "h:texts") { GroupLabel("Texts") }
            state.texts.forEachIndexed { i, row ->
                item(key = "text:" + row.peer) {
                    val shape = segShape(i, state.texts.size)
                    Box(Modifier.padding(horizontal = Seg.Side).rowSeparator(shape, LinkTheme.ios.separator, inset = CONVERSATION_TEXT_START)) {
                        ConversationRowItem(row, selected = false, onClick = { onOpenText(row) }, onLongPress = null, shape = shape)
                    }
                }
            }
        }
        if (state.whatsAppShown) {
            item(key = "h:whatsapp") { GroupLabel("WhatsApp") }
            state.whatsApp.forEachIndexed { i, row ->
                item(key = "wa:$i:" + row.chatId) {
                    val shape = segShape(i, state.whatsApp.size)
                    Box(Modifier.padding(horizontal = Seg.Side).rowSeparator(shape, LinkTheme.ios.separator, inset = CONVERSATION_TEXT_START)) {
                        WhatsAppRowItem(row, selected = false, shape = shape) { onOpenWhatsApp(row) }
                    }
                }
            }
            val note = when {
                state.whatsAppLoading && state.whatsApp.isEmpty() -> "Searching WhatsApp…"
                state.whatsAppNote != null -> state.whatsAppNote
                !state.whatsAppLoading && state.whatsApp.isEmpty() -> "No WhatsApp messages match."
                else -> null
            }
            if (note != null) {
                item(key = "wa:foot") {
                    Text(
                        note,
                        style = IosType.subheadline,
                        color = LinkTheme.ios.secondaryLabel,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Kit.TextSide, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
        if (state.conversationsShown) {
            item(key = "h:conversations") { GroupLabel(ConversationSearchRules.SECTION) }
            state.conversations.forEachIndexed { i, row ->
                item(key = "said:" + row.callId) {
                    Box(Modifier.groupRow(segShape(i, state.conversations.size))) {
                        SearchCallRow(row, summary = state.conversationSummaries[row.callId], onClickLabel = TranscriptRules.OPEN) { onOpenConversation(row) }
                    }
                }
            }
            item(key = "said:foot") {
                ConversationsFoot(state, onMoreConversations, onRetryConversations)
            }
        }
    }
}

/** Under the calls found by what was said: searching, more, why there's nothing, or Try again. */
@Composable
private fun ConversationsFoot(state: SearchUiState, onMore: () -> Unit, onRetry: () -> Unit) {
    val ios = LinkTheme.ios
    Column(Modifier.fillMaxWidth().padding(horizontal = Kit.TextSide, vertical = 6.dp)) {
        when {
            state.conversationsLoading -> Row(
                Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(ConversationSearchRules.SEARCHING, style = IosType.subheadline, color = ios.secondaryLabel)
            }
            state.conversationsNote != null -> {
                Text(state.conversationsNote, style = IosType.subheadline, color = ios.secondaryLabel)
                if (state.conversationsRetry) TintLink(TranscriptRules.TRY_AGAIN, onRetry, icon = Icons.Rounded.Refresh)
            }
            state.conversationsMore -> TintLink(ConversationSearchRules.MORE, onMore, icon = Icons.Rounded.ExpandMore)
            state.conversations.isEmpty() -> Text(ConversationSearchRules.NONE, style = IosType.subheadline, color = ios.secondaryLabel)
        }
    }
}

/** A call that matched the search: who, and what happened. */
@Composable
private fun SearchCallRow(row: RecentRow, summary: String? = null, onClickLabel: String = "Open", onClick: () -> Unit) {
    val ios = LinkTheme.ios
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(onClickLabel = onClickLabel, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PersonAvatar(remember(row.contact, row.title) { if (row.contact) AvatarSpec.of(row.title) else AvatarSpec.NUMBER })
        Column(Modifier.weight(1f).widthIn(min = 0.dp)) {
            Text(recentTitle(row), style = IosType.body, color = if (row.missed) ios.red else ios.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(row.icon.vector(), contentDescription = null, tint = if (row.missed) ios.red else ios.secondaryLabel, modifier = Modifier.size(15.dp))
                Text(
                    "${row.dayLabel} · ${row.subtitle}",
                    style = IosType.subheadline,
                    color = ios.secondaryLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (row.suspectedSpam) SuspectedSpamMark()
            }
            summary?.let { SparkLine(it, Modifier.padding(top = 3.dp)) }
        }
    }
}
