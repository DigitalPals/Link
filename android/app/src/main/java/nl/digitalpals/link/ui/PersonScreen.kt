package nl.digitalpals.link.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallMissedOutgoing
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.NumberRefusal
import nl.digitalpals.link.domain.TimelineIcon
import nl.digitalpals.link.domain.TimelineItem
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/** One number on a contact's page. */
@Immutable
data class PersonNumberRow(
    /** What the buttons use: E.164 (or 1233) when Link may call it, else the number as saved. */
    val number: String,
    /** “06 1234 5678”. */
    val display: String,
    val label: String?,
    val favourite: Boolean,
    val callable: Boolean,
)

@Immutable
data class PersonUiState(
    /** The contact's name, or the formatted number. */
    val title: String,
    /** Under a number that isn't a contact: “Mobile”. */
    val subtitle: String? = null,
    val avatar: AvatarSpec,
    /** A contact from the address book (else one page per number). */
    val contact: Boolean,
    /** A contact's numbers (empty for a number that isn't a contact). */
    val numbers: List<PersonNumberRow> = emptyList(),
    /** Call, Message and the star act on this number. */
    val number: String,
    val callable: Boolean,
    val favourite: Boolean,
    /** Favourites can be changed now (the Link server is reachable). */
    val canStar: Boolean = true,
    /** Why Link can't call [number], with “Use phone app”. */
    val refusal: NumberRefusal? = null,
    val timeline: List<TimelineItem> = emptyList(),
    /** More than [timeline] shows: “Show all”. */
    val hasMore: Boolean = false,
    /** Unfolded: a smaller avatar and name. */
    val compact: Boolean = false,
    /** The address-book contact, for its photo. */
    val contactId: Long? = null,
)

/**
 * One page per person, or per number that isn't a contact (design B, the board's person page):
 * the star in the nav row, the big round avatar with the name and number centred, three tiles
 * (Call in blue, Message, More), the newest call's summary under the sparkle, each number with
 * its own buttons, and their calls and texts from both phones in a rounded group.
 */
@Composable
fun PersonScreen(
    state: PersonUiState,
    onCall: (String) -> Unit,
    onMessage: (String) -> Unit,
    onFavourite: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** Cover: the back arrow. */
    onBack: (() -> Unit)? = null,
    /** Unfolded: the keypad button that brings the keypad back. */
    onKeypad: (() -> Unit)? = null,
    onCreateContact: () -> Unit = {},
    onAddToExisting: () -> Unit = {},
    onEditContact: () -> Unit = {},
    onCopyNumber: () -> Unit = {},
    onUsePhoneApp: () -> Unit = {},
    onShowAll: () -> Unit = {},
    /** A call with a transcript: its detail, by call id. */
    onTranscript: (String) -> Unit = {},
) {
    // The newest call with a summary: the card under the actions (the board's `.sumc`).
    val featured = remember(state.timeline) { state.timeline.firstOrNull { it.summary != null } }
    Column(modifier.fillMaxSize()) {
        NavRow(
            onBack = onBack,
            leading = if (onBack == null && onKeypad != null) ({ GlassIconButton(Icons.Rounded.Dialpad, "Keypad", onKeypad) }) else null,
            actions = {
                GlassIconButton(
                    if (state.favourite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                    if (state.favourite) "Remove from favourites" else "Add to favourites",
                    { onFavourite(state.number) },
                    enabled = state.callable && state.canStar,
                )
            },
        )
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 28.dp)) {
            item(key = "head") { Head(state) }
            item(key = "actions") { ActionTiles(state, onCall, onMessage, onEditContact, onCopyNumber) }
            featured?.let { f ->
                item(key = "summary") {
                    SummaryCard(
                        title = f.title,
                        time = f.subtitle.substringBefore(" · "),
                        text = f.summary,
                        onClick = f.transcriptCallId?.let { id -> { onTranscript(id) } },
                        onClickLabel = "Open the transcript",
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
            }
            if (state.contact && state.numbers.isNotEmpty()) {
                item(key = "numbers") { NumbersCard(state, onCall, onMessage, onFavourite) }
            }
            if (!state.contact) {
                item(key = "add") { NotAContactCard(onCreateContact, onAddToExisting) }
            }
            if (state.refusal != null) {
                item(key = "refusal") { RefusalCard(state.refusal, state.numbers.firstOrNull { it.number == state.number }?.display ?: state.title, onUsePhoneApp) }
            }
            item(key = "calls") { GroupLabel("Calls and texts") }
            if (state.timeline.isEmpty()) {
                item(key = "none") {
                    Text(
                        "None on your mobile number.",
                        style = IosType.subheadline,
                        color = LinkTheme.ios.secondaryLabel,
                        modifier = Modifier
                            .padding(horizontal = Seg.Side)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Kit.GroupCorner))
                            .background(cardColor())
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                }
            }
            itemsIndexed(state.timeline, key = { _, it -> it.key }) { i, item ->
                TimelineRow(item, segShape(i, state.timeline.size), showSummary = item.key != featured?.key, onTranscript)
            }
            if (state.hasMore) {
                item(key = "more") { TintLink("Show all", onShowAll, Modifier.padding(start = Kit.TextSide - 4.dp, top = 6.dp)) }
            }
        }
    }
}

/** The number under the name: a number's kind (“Mobile”), or a contact's default number with its label. */
private fun headLine(state: PersonUiState): String? =
    state.subtitle ?: state.numbers.firstOrNull { it.number == state.number }?.let { n -> listOfNotNull(n.label, n.display).joinToString(" · ") }

@Composable
private fun Head(state: PersonUiState) {
    val ios = LinkTheme.ios
    Column(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        PersonAvatar(
            state.avatar,
            size = if (state.compact) 80.dp else 96.dp,
            fontSize = if (state.compact) 30.sp else 36.sp,
            fontWeight = FontWeight.SemiBold,
            contactId = state.contactId,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            state.title,
            style = (if (state.compact) IosType.title2 else IosType.title1).copy(fontWeight = FontWeight.Bold),
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
        )
        headLine(state)?.let {
            Text(it, style = IosType.subheadline, color = ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 3.dp, start = 24.dp, end = 24.dp))
        }
    }
}

/** The board's `.cacts`: three white tiles with a blue glyph and its word. More holds Edit in Contacts and Copy number. */
@Composable
private fun ActionTiles(state: PersonUiState, onCall: (String) -> Unit, onMessage: (String) -> Unit, onEdit: () -> Unit, onCopy: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 18.dp)
            .fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ActionTile("Call", Icons.Rounded.Call, state.callable, Modifier.weight(1f)) { onCall(state.number) }
        ActionTile("Message", Icons.Rounded.ChatBubble, state.callable, Modifier.weight(1f)) { onMessage(state.number) }
        Box(Modifier.weight(1f)) {
            ActionTile("More", Icons.Rounded.MoreHoriz, true, Modifier.fillMaxWidth(), description = "More options") { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = RoundedCornerShape(14.dp)) {
                if (state.contact) {
                    DropdownMenuItem(
                        text = { Text("Edit in Contacts") },
                        leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                        onClick = { menu = false; onEdit() },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Copy number") },
                    leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                    onClick = { menu = false; onCopy() },
                )
            }
        }
    }
}

@Composable
private fun ActionTile(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    description: String? = null,
    onClick: () -> Unit,
) {
    val tint = MaterialTheme.colorScheme.primary
    Column(
        modifier
            .heightIn(min = 62.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(cardColor())
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = description ?: label, onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .alpha(if (enabled) 1f else 0.4f)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        Text(label, style = IosType.caption.copy(fontWeight = FontWeight.Medium), color = tint, maxLines = 1)
    }
}

/** A contact's numbers (iOS's contact card): the label over the number in blue, with its star, Message and Call. */
@Composable
private fun NumbersCard(state: PersonUiState, onCall: (String) -> Unit, onMessage: (String) -> Unit, onFavourite: (String) -> Unit) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    Column(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 16.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(Kit.GroupCorner))
            .background(cardColor()),
    ) {
        state.numbers.forEachIndexed { i, n ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .rowSeparator(i > 0, ios.separator, inset = 16.dp)
                    .heightIn(min = 60.dp)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    val line = listOfNotNull(n.label, if (n.favourite) "Favourite" else null).joinToString(" · ")
                    if (line.isNotEmpty()) Text(line, style = IosType.footnote, color = ios.secondaryLabel)
                    Text(n.display, style = IosType.body, color = if (n.callable) tint else ios.label)
                }
                if (n.callable) {
                    IconButton(onClick = { onFavourite(n.number) }, enabled = state.canStar) {
                        Icon(
                            if (n.favourite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                            contentDescription = if (n.favourite) "Remove ${n.display} from favourites" else "Add ${n.display} to favourites",
                            tint = if (n.favourite) tint else ios.tertiaryLabel,
                        )
                    }
                    IconButton(onClick = { onMessage(n.number) }) { Icon(Icons.Rounded.ChatBubble, contentDescription = "Message ${n.display}", tint = tint, modifier = Modifier.size(21.dp)) }
                    IconButton(onClick = { onCall(n.number) }) { Icon(Icons.Rounded.Call, contentDescription = "Call ${n.display}", tint = tint) }
                }
            }
        }
    }
}

@Composable
private fun NotAContactCard(onCreate: () -> Unit, onAdd: () -> Unit) {
    Column(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 16.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(Kit.GroupCorner))
            .background(cardColor())
            .padding(16.dp),
    ) {
        Text("Not in your contacts", style = IosType.headline, color = LinkTheme.ios.label)
        FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Create contact", onCreate, icon = Icons.Rounded.PersonAdd, filled = true)
            PillButton("Add to existing", onAdd)
        }
    }
}

@Composable
private fun RefusalCard(refusal: NumberRefusal, display: String, onUsePhoneApp: () -> Unit) {
    ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 16.dp)) {
        BannerText(
            Icons.Filled.Block,
            refusal.message,
            if (refusal == NumberRefusal.EMERGENCY) {
                "Use the phone's own dialer for $display; it calls over the mobile network directly."
            } else {
                "The phone's own dialer can call this number on your SIM."
            },
        )
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
            PillButton("Use phone app", onUsePhoneApp, icon = Icons.AutoMirrored.Rounded.OpenInNew, filled = true)
        }
    }
}

/** Where a timeline row's text (and its hairline) starts: past the 30 dp icon square. */
private val TIMELINE_TEXT_START = 58.dp

/**
 * A call or text in the person's group (the board's “Earlier”): its icon square (blue, red when
 * missed, purple for the assistant), what and when, and its summary under the sparkle.
 */
@Composable
private fun TimelineRow(item: TimelineItem, shape: Shape, showSummary: Boolean, onTranscript: (String) -> Unit) {
    val ios = LinkTheme.ios
    val callId = item.transcriptCallId
    val open = callId?.let { { onTranscript(it) } }
    Row(
        Modifier
            .groupRow(shape, inset = TIMELINE_TEXT_START)
            .then(if (open != null) Modifier.clickable(onClickLabel = "Open the transcript", onClick = open) else Modifier)
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .padding(start = 16.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconSquare(
            item.icon.vector(),
            container = when {
                item.missed -> ios.red
                item.icon == TimelineIcon.ASSISTANT -> ios.purple
                item.icon == TimelineIcon.TEXT -> ios.indigo
                item.icon == TimelineIcon.DECLINED -> ios.gray
                else -> MaterialTheme.colorScheme.primary
            },
        )
        Column(Modifier.weight(1f)) {
            Text(item.title, style = IosType.body, color = if (item.missed) ios.red else ios.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(item.subtitle, style = IosType.subheadline, color = ios.secondaryLabel)
            if (showSummary) item.summary?.let { SparkLine(it, Modifier.padding(top = 4.dp)) }
        }
        item.transcript?.let { TranscriptMarkIcon(it) }
    }
}

fun TimelineIcon.vector(): ImageVector = when (this) {
    TimelineIcon.IN -> Icons.AutoMirrored.Filled.CallReceived
    TimelineIcon.OUT -> Icons.AutoMirrored.Filled.CallMade
    TimelineIcon.MISSED -> Icons.AutoMirrored.Filled.CallMissed
    TimelineIcon.OUT_MISSED -> Icons.AutoMirrored.Filled.CallMissedOutgoing
    TimelineIcon.DECLINED -> Icons.Filled.Block
    TimelineIcon.TEXT -> Icons.Filled.Sms
    TimelineIcon.ASSISTANT -> Icons.Outlined.SupportAgent
}
