package nl.digitalpals.link.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBackIosNew
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.SpeakerNotesOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.domain.AssistantLiveRules
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.LiveCallUi
import nl.digitalpals.link.domain.LiveStage
import nl.digitalpals.link.domain.LiveTurn
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.ui.theme.IosType

/** The title of the live view for [stage]. */
fun liveTitle(stage: LiveStage): String = when (stage) {
    LiveStage.CONNECTING -> ReceptionistRules.LIVE_CONNECTING
    LiveStage.ASSISTANT -> ReceptionistRules.ANSWERING
    LiveStage.SCREENING -> ReceptionistRules.LIVE_SCREENING
    LiveStage.HERE -> ReceptionistRules.LIVE_HERE
    LiveStage.ELSEWHERE -> ReceptionistRules.LIVE_ELSEWHERE
    LiveStage.ENDED -> ReceptionistRules.LIVE_ENDED
}

/** The assistant's lines in the live transcript: a light blue name, as “You” on the board's call. */
private val AssistantName = Color(0xFF9FD0FF)

/**
 * The live view of a call the assistant has (contract 4.16), in design B's call style: the caller's
 * poster, who calls, where the call is, what the caller and the assistant say on a glass card (it
 * follows the newest line unless scrolled up; a line still being said shows unfinished) and green
 * Pick up. It follows the call: put through (the phones ring), taken on another phone, ended; this
 * phone's own call is the in-call screen. Unfolded the transcript has the right pane; half-folded
 * it sits beside who calls above the hinge, with Pick up below it.
 */
@Composable
fun AssistantCallScreen(
    state: LiveCallUi,
    onPickUp: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** This phone has the call (picked up): opens the in-call screen; null hides the button. */
    onReturnToCall: (() -> Unit)? = null,
    /** The phone is locked: what is said stays hidden until it is unlocked ([onUnlock]). */
    locked: Boolean = false,
    onUnlock: () -> Unit = {},
    /** Half-folded on a table: who, where the call is and what is said above this hinge, Pick up below it. */
    tabletop: Hinge? = null,
    /** Unfolded: where the fold runs, from the window's left; the view splits there. */
    crease: Dp? = null,
) {
    val spec = state.name?.takeIf { state.number != null }?.let(AvatarSpec::of)
    val transcript: @Composable (Modifier) -> Unit = { m -> LiveTranscriptCard(state, locked, onUnlock, m) }
    CallPoster(spec, modifier) {
        if (tabletop != null) {
            TabletopSplit(
                tabletop,
                bottomColor = TABLETOP_BOTTOM,
                top = {
                    Row(
                        Modifier
                            .fillMaxSize()
                            .padding(start = 16.dp, end = 32.dp, top = 4.dp, bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(28.dp),
                    ) {
                        // Back in the corner; who and the stage in the middle of what is left.
                        ScrollFill(Modifier.weight(1f).fillMaxHeight()) {
                            LiveBack(onBack)
                            Spacer(Modifier.weight(1f))
                            Column(Modifier.padding(start = 16.dp)) {
                                LiveWho(state, start = true)
                                LiveStageCard(state, Modifier.padding(top = 14.dp))
                            }
                            Spacer(Modifier.weight(1.4f))
                        }
                        if (state.showsTranscript(locked)) {
                            transcript(Modifier.weight(1.1f).fillMaxHeight().padding(top = 12.dp))
                        }
                    }
                },
                bottom = {
                    Box(Modifier.align(Alignment.Center).padding(top = 12.dp)) { LiveFooter(state, onPickUp, onReturnToCall) }
                },
            )
            return@CallPoster
        }
        CallPanes(
            crease,
            single = {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Column(
                        Modifier
                            .widthIn(max = 640.dp)
                            .fillMaxSize()
                            .systemBarsPadding(),
                    ) {
                        // Pick up stays at the bottom; with large text and a second card the rest
                        // scrolls above it, the transcript keeping a height of its own.
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                            val shows = state.showsTranscript(locked)
                            HeadThenFill(
                                viewport = maxHeight,
                                minFill = if (shows) LIVE_TRANSCRIPT_MIN else 0.dp,
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                head = {
                                    Column {
                                        LiveBack(onBack, Modifier.padding(start = 8.dp))
                                        LiveWho(state, Modifier.padding(horizontal = 24.dp))
                                        LiveStageCard(state, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp))
                                    }
                                },
                                fill = {
                                    if (shows) transcript(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, top = 12.dp))
                                },
                            )
                        }
                        LiveFooter(state, onPickUp, onReturnToCall)
                    }
                }
            },
            left = {
                Box(Modifier.fillMaxWidth()) { LiveBack(onBack, Modifier.padding(top = 8.dp)) }
                Spacer(Modifier.weight(1f))
                LiveWho(state)
                LiveStageCard(state, Modifier.padding(top = 20.dp))
                Spacer(Modifier.weight(1f))
                LiveFooter(state, onPickUp, onReturnToCall)
            },
            right = {
                if (state.showsTranscript(locked)) {
                    transcript(Modifier.weight(1f).padding(top = 24.dp, bottom = 24.dp))
                } else {
                    Spacer(Modifier.weight(1f))
                }
            },
        )
    }
}

/** The live transcript's least height on the cover when the page above Pick up has to scroll. */
private val LIVE_TRANSCRIPT_MIN = 200.dp

/**
 * [head] at its own height, then [fill] in what is left of [viewport], at least [minFill]: a
 * column's weight that still works inside a scroll ([modifier]), so a head too tall for the
 * screen (large text) scrolls instead of squeezing [fill] or what comes after it away.
 */
@Composable
private fun HeadThenFill(
    viewport: Dp,
    minFill: Dp,
    modifier: Modifier = Modifier,
    head: @Composable () -> Unit,
    fill: @Composable () -> Unit,
) {
    Layout(contents = listOf(head, fill), modifier = modifier) { (heads, fills), constraints ->
        val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val headPlaced = heads.map { it.measure(loose) }
        val headHeight = headPlaced.sumOf { it.height }
        val fillHeight = maxOf(viewport.roundToPx() - headHeight, minFill.roundToPx(), 0)
        val fillPlaced = fills.map { it.measure(loose.copy(minHeight = fillHeight, maxHeight = fillHeight)) }
        val width = (headPlaced + fillPlaced).maxOfOrNull { it.width }?.coerceIn(constraints.minWidth, constraints.maxWidth) ?: constraints.minWidth
        layout(width, headHeight + fillHeight) {
            var y = 0
            headPlaced.forEach {
                it.place(0, y)
                y += it.height
            }
            fillPlaced.forEach { it.place(0, y) }
        }
    }
}

/** Whether the glass transcript card shows: something said, why nothing is, or the lock. */
private fun LiveCallUi.showsTranscript(locked: Boolean): Boolean =
    locked || segments.isNotEmpty() || noLiveTranscript ||
        stage == LiveStage.ASSISTANT || stage == LiveStage.SCREENING || stage == LiveStage.CONNECTING

/** The round glass back button on the poster. */
@Composable
private fun LiveBack(onBack: () -> Unit, modifier: Modifier = Modifier) {
    GlassIconButton(Icons.Filled.ArrowBackIosNew, "Back", onBack, modifier.padding(vertical = 4.dp), iconSize = 18.dp, tone = GlassTone.Poster)
}

/** Who calls: the picture, the name (a heading) and the number under a contact's name. */
@Composable
private fun LiveWho(state: LiveCallUi, modifier: Modifier = Modifier, start: Boolean = false) {
    if (start) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            CallerMonogram(state.name, state.number, 76.dp)
            Column(Modifier.weight(1f)) { LiveNames(state, start = true) }
        }
        return
    }
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        CallerMonogram(state.name, state.number, 76.dp)
        Column(Modifier.padding(top = 12.dp)) { LiveNames(state, start = false) }
    }
}

@Composable
private fun LiveNames(state: LiveCallUi, start: Boolean) {
    CallerName(state.who, Modifier.semantics { heading() }, size = 30, start = start, live = false)
    state.numberLine?.let { SubLine(it, Modifier.padding(top = 2.dp).fillMaxWidth(), start = start, live = false, style = IosType.subheadline) }
    // The Pixel's label (contract 4.19), under who calls; it may come while the view shows.
    if (state.suspectedSpam) {
        Box(Modifier.fillMaxWidth().padding(top = 10.dp), contentAlignment = if (start) Alignment.CenterStart else Alignment.Center) {
            SuspectedSpamChip(Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/**
 * Where the call is, on glass: the assistant talks (the live orb), it puts the call through (with
 * who and why), it's taken here or elsewhere, or ended. A polite live region; when Link is out of
 * reach a second card says so.
 */
@Composable
private fun LiveStageCard(state: LiveCallUi, modifier: Modifier = Modifier) {
    val title = if (state.stage == LiveStage.ENDED && state.endReason == null && state.segments.isEmpty()) {
        ReceptionistRules.LIVE_GONE
    } else {
        liveTitle(state.stage)
    }
    val detail = when (state.stage) {
        LiveStage.SCREENING -> ReceptionistRules.screenedLine(state.screenedName, state.screenedReason)
            ?.let { "$it\n${ReceptionistRules.LIVE_SCREENING_LINE}" } ?: ReceptionistRules.LIVE_SCREENING_LINE
        LiveStage.ENDED -> ReceptionistRules.liveEnded(state.endReason, state.assistantAnswered)
        else -> null
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PosterCard(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                when (state.stage) {
                    LiveStage.CONNECTING -> Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = PosterText.primary, strokeWidth = 2.dp)
                    }
                    LiveStage.ASSISTANT, LiveStage.SCREENING -> LiveOrb(size = 32.dp)
                    else -> Icon(
                        when (state.stage) {
                            LiveStage.HERE -> Icons.Rounded.PhoneInTalk
                            LiveStage.ELSEWHERE -> Icons.Rounded.PhoneAndroid
                            else -> Icons.Rounded.CallEnd
                        },
                        contentDescription = null,
                        tint = PosterText.primary,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = IosType.headline, color = PosterText.primary)
                    detail?.let { Text(it, style = IosType.subheadline, color = PosterText.secondary, maxLines = 5, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        if (!state.reachable) {
            PosterCard { PosterNote(Icons.Rounded.CloudOff, ReceptionistRules.CANT_REACH, null) }
        }
    }
}

/** The live transcript on a glass card (the board's `.ltx`), or why it can't show. */
@Composable
private fun LiveTranscriptCard(state: LiveCallUi, locked: Boolean, onUnlock: () -> Unit, modifier: Modifier = Modifier) {
    GlassSurface(modifier.fillMaxWidth(), RoundedCornerShape(26.dp), GlassTone.Poster, contentAlignment = Alignment.TopStart) {
        if (locked) LiveLocked(onUnlock) else LiveTranscriptList(state)
    }
}

/** Over the lock screen: no word of what is said, only how to see it. */
@Composable
private fun LiveLocked(onUnlock: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Rounded.Lock, contentDescription = null, tint = PosterText.tertiary, modifier = Modifier.size(40.dp))
        Text(
            ReceptionistRules.LIVE_LOCKED,
            style = IosType.headline,
            color = PosterText.primary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp, bottom = 16.dp),
        )
        GlassPill(onClick = onUnlock, tone = GlassTone.Poster) {
            Text(ReceptionistRules.UNLOCK, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = PosterText.primary, modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

/**
 * The conversation, newest at the bottom. It follows the newest line while the end shows; once
 * scrolled up it stays put until scrolled back down.
 */
@Composable
private fun LiveTranscriptList(state: LiveCallUi) {
    val turns = remember(state.segments, state.who) { AssistantLiveRules.turns(state.segments, state.who) }
    if (turns.isEmpty()) {
        when {
            state.noLiveTranscript -> Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Rounded.SpeakerNotesOff, contentDescription = null, tint = PosterText.tertiary, modifier = Modifier.size(40.dp))
                Text(ReceptionistRules.NO_LIVE, style = IosType.headline, color = PosterText.primary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
            }
            state.stage == LiveStage.ASSISTANT || state.stage == LiveStage.SCREENING || state.stage == LiveStage.CONNECTING ->
                Text(
                    ReceptionistRules.NOTHING_SAID,
                    style = IosType.subheadline,
                    color = PosterText.secondary,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                )
        }
        return
    }
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        // Whoever scrolled: follow again only from the end.
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling -> if (!scrolling) follow = !listState.canScrollForward }
    }
    val last = turns.last()
    LaunchedEffect(turns.size, last.text.length, last.final) {
        if (follow) {
            listState.scrollToItem(turns.lastIndex)
            // A long last line: its end, not its start.
            listState.scrollBy(100_000f)
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 14.dp)) {
        itemsIndexed(turns, key = { _, t -> t.index }) { i, turn ->
            LiveTurnItem(turn, showName = i == 0 || turns[i - 1].who != turn.who)
        }
    }
}

/**
 * One line, as the board's live transcript: who and when on top (the assistant, speaking for the owner,
 * in light blue), what was said under it. A line still being said is italic and ends in “…”.
 */
@Composable
private fun LiveTurnItem(turn: LiveTurn, showName: Boolean) {
    val assistant = turn.who == TranscriptRules.Who.ASSISTANT
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = if (showName) 10.dp else 4.dp)
            .semantics(mergeDescendants = true) { if (!turn.final) stateDescription = "Still speaking" },
    ) {
        Text(
            if (showName) "${turn.name} · ${turn.time}" else turn.time,
            style = IosType.footnote.copy(fontWeight = if (showName) FontWeight.SemiBold else FontWeight.Normal),
            color = when {
                !showName -> PosterText.tertiary
                assistant -> AssistantName
                else -> PosterText.primary
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (turn.final) turn.text else "${turn.text} …",
            style = IosType.callout.copy(fontStyle = if (turn.final) FontStyle.Normal else FontStyle.Italic),
            color = if (turn.final) Color.White.copy(alpha = 0.9f) else PosterText.secondary,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/**
 * Under the transcript: why the last Pick up didn't work, then green Pick up while the assistant
 * talks (answering: the only green), or Return to call in blue once this phone has it.
 */
@Composable
private fun LiveFooter(state: LiveCallUi, onPickUp: () -> Unit, onReturnToCall: (() -> Unit)?) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        state.notice?.let {
            Text(
                it,
                style = IosType.subheadline.copy(fontWeight = FontWeight.Medium),
                color = PosterText.error,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(bottom = 12.dp)
                    .semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }
        when {
            state.stage == LiveStage.HERE && onReturnToCall != null ->
                // Blue: going back to a call already answered isn't answering one (green is for that).
                CallControl(ReceptionistRules.RETURN_TO_CALL, Icons.Rounded.PhoneInTalk, ReceptionistRules.RETURN_TO_CALL, fill = ControlFill.Blue, onClick = onReturnToCall)
            // An older Link has no Pick up (contract 4.16): no button.
            (state.stage == LiveStage.CONNECTING || state.stage == LiveStage.ASSISTANT) && state.pickUpOffered -> {
                val label = if (state.pickingUp) ReceptionistRules.LIVE_PICKING_UP else ReceptionistRules.PICK_UP
                CallControl(label, Icons.Rounded.Call, label, fill = ControlFill.Green, enabled = state.canPickUp, onClick = onPickUp)
            }
        }
    }
}
