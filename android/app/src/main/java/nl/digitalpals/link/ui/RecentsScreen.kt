package nl.digitalpals.link.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallMissedOutgoing
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.NumberRules
import nl.digitalpals.link.domain.RecentRow
import nl.digitalpals.link.domain.RecentsSection
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.RowIcon
import nl.digitalpals.link.domain.TranscriptMark
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

@Immutable
data class RecentsUiState(
    val sections: List<RecentsSection> = emptyList(),
    val missedOnly: Boolean = false,
    /** Unseen missed calls, shown in red on the Missed segment (“Missed 2”). */
    val unseenMissed: Int = 0,
    /** Nothing cached yet and the first fetch is running: the skeleton. */
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val offline: Boolean = false,
    /** “21:10”: when the shown list was saved, for the offline note. */
    val savedAt: String? = null,
    val expandedId: String? = null,
    /** Unfolded: the row whose person is open on the right. */
    val selectedId: String? = null,
    /** The line isn't ready: the banner over the list (null when it is). */
    val line: LineStatus? = null,
    /**
     * A call's summary line under its row, by call id (the transcript's summary); empty until
     * the server sends summaries with the history. The assistant's message shows without it.
     */
    val summaries: Map<String, String> = emptyMap(),
)

/**
 * The Calls tab (design B, docs/design/android-design-b “Calls”): the All / Missed filter as a
 * segmented control, [header] (the assistant's live card and the favourites), then the shared
 * recents under “Recents”, by day in rounded groups, with names, avatars, folded rows, each
 * call's summary under its sparkle and the time at the end. Unfolded the filter sits beside the
 * Large Title instead ([showFilter] false, [CallsFilter] in HomeScreen's title row).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentsScreen(
    state: RecentsUiState,
    onFilter: (missedOnly: Boolean) -> Unit,
    onRowClick: (RecentRow) -> Unit,
    onCallBack: (RecentRow) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    /** The opened row's Message button. */
    onMessage: (RecentRow) -> Unit = {},
    /** The opened row's Open button: the person page. */
    onOpen: (RecentRow) -> Unit = {},
    /** A long press: the sheet with Add to favourites and Copy number. */
    onLongPress: (RecentRow) -> Unit = {},
    onLineBanner: () -> Unit = {},
    /** A row swiped away: delete every call it folds (null: rows don't swipe). */
    onDelete: ((RecentRow) -> Unit)? = null,
    /** An opened row's Transcript: the call's detail, by call id. */
    onTranscript: (String) -> Unit = {},
    /** Under the filter: the assistant's live card and the favourites. */
    header: (@Composable () -> Unit)? = null,
    /** The filter on top of the list (the cover screen); unfolded it sits by the title. */
    showFilter: Boolean = true,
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
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp + LocalTabBarInset.current)) {
                if (showFilter) {
                    item(key = "chips") { CallsFilter(state, onFilter, onRefresh, Modifier.padding(start = Seg.Side, end = 8.dp, top = 2.dp, bottom = 2.dp)) }
                }
                if (header != null) item(key = "header") { header() }
                if (state.offline) {
                    item(key = "offline") {
                        ToneCard(CardTone.HIGH, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 12.dp), padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                            BannerText(
                                Icons.Filled.CloudOff,
                                null,
                                if (state.savedAt != null) {
                                    "Can't reach the Link server. Showing recents saved at ${state.savedAt}."
                                } else {
                                    "Can't reach the Link server. Showing recents saved on this phone."
                                },
                            )
                        }
                    }
                }
                when {
                    state.loading -> {
                        item(key = "h:recents") { GroupLabel(RECENTS, big = true) }
                        items(6, key = { "skeleton$it" }) { SkeletonRow(it, segShape(it, 6)) }
                    }
                    state.sections.isEmpty() -> item(key = "empty") {
                        if (state.missedOnly) EmptyState(Icons.Filled.History, "No missed calls") else EmptyState(Icons.Filled.History, "No calls yet")
                    }
                    else -> {
                        item(key = "h:recents") { GroupLabel(RECENTS, big = true, modifier = Modifier.padding(bottom = 0.dp)) }
                        state.sections.forEachIndexed { si, section ->
                            item(key = "h:" + section.label) {
                                GroupLabel(section.label, modifier = if (si == 0) Modifier.offset(y = (-6).dp) else Modifier)
                            }
                            val count = section.rows.size
                            itemsIndexed(section.rows, key = { _, row -> row.callId }) { i, row ->
                                val shape = segShape(i, count)
                                val item = @Composable {
                                    RecentRowItem(
                                        row = row,
                                        shape = shape,
                                        expanded = row.callId == state.expandedId,
                                        selected = row.callId == state.selectedId,
                                        summary = state.summaries[row.callId],
                                        onClick = { onRowClick(row) },
                                        onLongPress = { onLongPress(row) },
                                        onCallBack = { onCallBack(row) },
                                        onMessage = { onMessage(row) },
                                        onOpen = { onOpen(row) },
                                        onTranscript = onTranscript,
                                    )
                                }
                                Box(Modifier.padding(start = Seg.Side, end = Seg.Side, top = if (i == 0) 0.dp else Seg.Gap)) {
                                    if (onDelete != null) {
                                        SwipeToDelete(onDelete = { onDelete(row) }, shape = shape, color = cardColor(), separatorInset = ROW_TEXT_START) { item() }
                                    } else {
                                        Box(Modifier.rowSeparator(shape, LinkTheme.ios.separator, inset = ROW_TEXT_START)) { item() }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The big header over the calls (the board's “Recents”). */
const val RECENTS = "Recents"

/** Where a call row's text starts (and its hairline): the side, the 40 dp avatar and the gap. */
private val ROW_TEXT_START = 68.dp

/**
 * All and Missed as an iOS segmented control (the board's `.seg`), Missed with the unseen
 * count in red (“Missed 2”); while Link can't be reached, Refresh beside it.
 */
@Composable
fun CallsFilter(state: RecentsUiState, onFilter: (Boolean) -> Unit, onRefresh: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SegmentedControl(
            segments = listOf(Segment("All"), Segment("Missed", badge = state.unseenMissed.takeIf { it > 0 }?.toString())),
            selected = if (state.missedOnly) 1 else 0,
            onSelect = { onFilter(it == 1) },
            fill = false,
        )
        if (state.offline) {
            IconButton(onClick = onRefresh) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = MaterialTheme.colorScheme.primary) }
        }
    }
}

/** The row's title: the name or number, with the count of a folded row (“Anna de Vries (2)”). */
fun recentTitle(row: RecentRow): String = if (row.count > 1) "${row.title} (${row.count})" else row.title

/** When the row's (newest) call started, “21:04”: the time at the row's end. */
fun recentTime(row: RecentRow): String? = row.calls.firstOrNull()?.substringBefore(" · ")?.takeIf { it.isNotBlank() }

/** The row's line under the name without its time, which sits at the row's end: “This phone · 12 min”. */
fun recentLine(row: RecentRow): String {
    val time = recentTime(row) ?: return row.subtitle
    return row.subtitle.split(" · ").filterNot { it == time }.joinToString(" · ")
}

@Composable
private fun RecentRowItem(
    row: RecentRow,
    shape: Shape,
    expanded: Boolean,
    selected: Boolean,
    summary: String?,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onCallBack: () -> Unit,
    onMessage: () -> Unit,
    onOpen: () -> Unit,
    onTranscript: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val ios = LinkTheme.ios
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) colors.secondaryContainer else cardColor())
            .then(if (expanded && !selected) Modifier.background(ios.fill.copy(alpha = ios.fill.alpha * 0.6f)) else Modifier),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .pressable(
                    onClick = onClick,
                    onLongClick = if (row.callBack != null) onLongPress else null,
                    onClickLabel = if (expanded) "Hide details" else "Show details",
                    onLongClickLabel = "More for this number",
                )
                .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RowAvatar(row, Modifier.padding(top = 2.dp))
            Column(Modifier.weight(1f)) {
                // The name with the time at its end (the board's `.tr.tm`).
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        recentTitle(row),
                        style = IosType.body.copy(fontWeight = FontWeight.Medium),
                        color = if (row.missed) ios.red else ios.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    recentTime(row)?.let {
                        Text(it, style = IosType.footnote.tabular(), color = ios.secondaryLabel, maxLines = 1)
                    }
                }
                Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(
                        row.icon.vector(),
                        contentDescription = null,
                        tint = when {
                            row.missed -> ios.red
                            row.icon == RowIcon.ASSISTANT -> sparkleColor()
                            else -> ios.secondaryLabel
                        },
                        modifier = Modifier.padding(top = 3.dp).size(15.dp),
                    )
                    Text(
                        recentLine(row),
                        style = IosType.subheadline,
                        color = ios.secondaryLabel,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (row.urgent) UrgentMark(Modifier.padding(top = 1.dp))
                    // The Pixel's label (contract 4.19): any call of a folded row has it.
                    if (row.suspectedSpam) SuspectedSpamMark(Modifier.padding(top = 1.dp))
                    row.transcript?.let { Box(Modifier.padding(top = 2.dp)) { TranscriptMarkIcon(it) } }
                }
                // What the caller told the assistant, else the call's summary: under the sparkle.
                (row.assistantReason ?: summary)?.let { SparkLine(it, Modifier.padding(top = 5.dp)) }
            }
            if (row.callBack != null) {
                // Lines up with the name.
                IconButton(onClick = onCallBack, modifier = Modifier.offset(y = (-10).dp)) {
                    Icon(Icons.Rounded.Call, contentDescription = "Call back ${row.title}", tint = colors.primary, modifier = Modifier.size(22.dp))
                }
            } else {
                // No call button (a withheld number): the time stays in line with the others.
                Spacer(Modifier.width(48.dp))
            }
        }
        if (expanded) {
            Column(Modifier.padding(start = ROW_TEXT_START, end = 16.dp, bottom = 14.dp)) {
                row.numberLine?.let {
                    Text(it, style = IosType.subheadline, color = ios.label, modifier = Modifier.padding(bottom = 2.dp))
                }
                if (row.count > 1) {
                    row.calls.forEach { Text(it, style = IosType.subheadline, color = ios.secondaryLabel) }
                } else {
                    Text(row.detail.replaceFirstChar { it.uppercase() }, style = IosType.subheadline, color = ios.secondaryLabel)
                }
                TranscriptLinks(row, onTranscript)
                if (row.callBack != null) {
                    FlowRow(
                        Modifier.padding(top = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PillButton("Call back", onCallBack, icon = Icons.Rounded.Call, filled = true)
                        if (row.callBack != NumberRules.VOICEMAIL) {
                            PillButton("Message", onMessage, icon = Icons.AutoMirrored.Rounded.Chat)
                        }
                        PillButton("Open", onOpen, onClickLabel = "Open the person's page")
                    }
                }
            }
        }
    }
}

/** After the subtitle of a row whose call left an urgent message with the assistant. */
@Composable
fun UrgentMark(modifier: Modifier = Modifier) {
    Text(
        ReceptionistRules.URGENT,
        modifier = modifier,
        style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
        color = LinkTheme.ios.red,
        maxLines = 1,
    )
}

/** The quiet mark after a row's subtitle: a transcript is ready, or being made. */
@Composable
fun TranscriptMarkIcon(mark: TranscriptMark) {
    Icon(
        if (mark == TranscriptMark.READY) Icons.AutoMirrored.Outlined.Notes else Icons.Outlined.HourglassTop,
        contentDescription = if (mark == TranscriptMark.READY) TranscriptRules.MARK_READY else TranscriptRules.MARK_PENDING,
        tint = LinkTheme.ios.secondaryLabel,
        modifier = Modifier.size(15.dp),
    )
}

/**
 * An opened row's way to its calls' transcripts: “Transcript” (or “Transcribing…”) for one
 * call, “Transcript · 21:04” for each call of a folded row that has one. A failed one opens
 * too: the detail says why there is none.
 */
@Composable
private fun TranscriptLinks(row: RecentRow, onTranscript: (String) -> Unit) {
    row.callIds.forEachIndexed { i, id ->
        val outcome = row.assistant.getOrNull(i)
        val state = row.transcripts.getOrNull(i)
        if (state == null && outcome == null) return@forEachIndexed
        // A call the assistant answered opens on its message (or what came of it), then the transcript.
        val word = when {
            outcome == AssistantOutcome.MESSAGE -> ReceptionistRules.OPEN_MESSAGE
            outcome != null -> ReceptionistRules.OPEN
            state == TranscriptState.PENDING -> TranscriptRules.MARK_PENDING
            else -> TranscriptRules.OPEN
        }
        val label = if (row.count > 1) "$word · ${row.calls.getOrNull(i)?.substringBefore(" · ").orEmpty()}" else word
        TintLink(
            label,
            onClick = { onTranscript(id) },
            icon = when {
                outcome != null -> Icons.Rounded.AutoAwesome
                state == TranscriptState.PENDING -> Icons.Outlined.HourglassTop
                else -> Icons.AutoMirrored.Outlined.Notes
            },
        )
    }
}

@Composable
private fun RowAvatar(row: RecentRow, modifier: Modifier = Modifier) {
    Box(modifier) {
        PersonAvatar(remember(row.contact, row.title) { if (row.contact) AvatarSpec.of(row.title) else AvatarSpec.NUMBER })
        if (row.unseen) {
            UnseenDot(
                Modifier
                    .align(Alignment.TopEnd)
                    .semantics { contentDescription = "Not seen yet" },
            )
        }
    }
}

internal fun RowIcon.vector() = when (this) {
    RowIcon.IN -> Icons.AutoMirrored.Filled.CallReceived
    RowIcon.OUT -> Icons.AutoMirrored.Filled.CallMade
    RowIcon.MISSED -> Icons.AutoMirrored.Filled.CallMissed
    RowIcon.OUT_MISSED -> Icons.AutoMirrored.Filled.CallMissedOutgoing
    RowIcon.DECLINED -> Icons.Filled.Block
    RowIcon.ASSISTANT -> Icons.Outlined.SupportAgent
}

@Composable
private fun SkeletonRow(index: Int, shape: Shape) {
    Row(
        Modifier
            .padding(horizontal = Seg.Side)
            .fillMaxWidth()
            .clip(shape)
            .background(cardColor())
            .rowSeparator(shape, LinkTheme.ios.separator, inset = ROW_TEXT_START)
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics { if (index == 0) contentDescription = "Loading recents" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(LinkTheme.ios.fill),
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SkeletonBar(width = if (index % 2 == 0) 140.dp else 118.dp, height = 14.dp)
            SkeletonBar(width = if (index % 3 == 0) 180.dp else 150.dp, height = 12.dp)
        }
    }
}
