package nl.digitalpals.link.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.call.CallNotifications
import nl.digitalpals.link.domain.AudioButton
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.CallerText
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.RouteRules
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.ui.theme.InterDisplay
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.TABULAR
import nl.digitalpals.link.ui.theme.tabular

/*
 * The call screens in design B (docs/design/android-design-b, “Incoming call”, “In a call”,
 * “Half-folded”): the caller's colour fills the screen as a poster, the name large on top, round
 * glass buttons where the thumbs are. Dark posters in both themes. On the cover one column;
 * unfolded two panes that meet at the fold; half-folded on a table, what you read above the hinge
 * and what you press below it. Nothing crosses the fold.
 */

/** Which call screen a [CallUi] needs: ringing and unanswered endings use board 4, the rest board 5. */
fun CallUi.showsIncomingScreen(): Boolean =
    phase == CallPhase.RINGING || (phase == CallPhase.ENDED && isIncoming && connectedAtMs == null)

/** Call screens are dark posters in both themes: Material's colours under them are design B's dark ones. */
@Composable
fun CallTheme(content: @Composable () -> Unit) = LinkTheme(darkTheme = true, content = content)

/**
 * A call screen's poster in [spec]'s colour (Link blue for a number that isn't a contact), with
 * glass over it, dimmed by [POSTER_DIM] so white text keeps its contrast on the brightest glow.
 */
@Composable
internal fun CallPoster(spec: AvatarSpec?, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    CallTheme {
        PosterBackground(spec, modifier, rememberGlass(), dim = POSTER_DIM, content = content)
    }
}

/** How much a call poster is dimmed: enough for white text on the lightest avatar colour. */
private const val POSTER_DIM = 0.34f

/** The poster's colour: the contact's avatar colour, blue for a number that isn't one. */
private fun CallUi.avatar(): AvatarSpec? = name?.takeIf { number != null }?.let(AvatarSpec::of)

/** Whether a window this size splits at the fold: unfolded (or any wide window), not the cover. */
internal fun isWideCall(width: Dp, height: Dp): Boolean = width >= 600.dp && width >= height * 0.7f

/**
 * A call screen that is one column on the cover ([single]) and two panes unfolded: [left] and
 * [right] meet at [crease] (the fold, from the window's left; half the width without one) and
 * keep clear of it. Each pane scrolls when it doesn't fit (very large text).
 */
@Composable
internal fun CallPanes(
    crease: Dp?,
    single: @Composable () -> Unit,
    left: @Composable ColumnScope.() -> Unit,
    right: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (!isWideCall(maxWidth, maxHeight)) {
            single()
            return@BoxWithConstraints
        }
        val width = maxWidth
        val at = (crease ?: (width / 2)).coerceIn(width * 0.3f, width * 0.7f)
        Row(Modifier.fillMaxSize()) {
            CallPane(at, WindowInsetsSides.Start, left)
            CallPane(width - at, WindowInsetsSides.End, right)
        }
    }
}

/** One of [CallPanes]' panes: [width] wide, clear of the system bars on its [side], 32 dp from the fold. */
@Composable
private fun CallPane(width: Dp, side: WindowInsetsSides, content: @Composable ColumnScope.() -> Unit) {
    ScrollFill(
        Modifier
            .width(width)
            .fillMaxHeight()
            .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Vertical + side))
            .padding(horizontal = 32.dp),
        maxContentWidth = 520.dp,
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

/**
 * The cover's column: centred, at most 480 dp wide, clear of the system bars, scrolling when it
 * doesn't fit; [content] knows how tall the window is (short: the Fold's cover with large text).
 */
@Composable
private fun CoverColumn(content: @Composable ColumnScope.(short: Boolean) -> Unit) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .systemBarsPadding(),
    ) {
        val short = maxHeight < 680.dp
        ScrollFill(Modifier.fillMaxSize(), maxContentWidth = 480.dp, horizontalAlignment = Alignment.CenterHorizontally) { content(short) }
    }
}

// ---- who calls -----------------------------------------------------------------------------------

/** The small line above the name (the board's `.cline`): how the call came, with a lock over the lock screen. */
@Composable
private fun Kicker(text: String, locked: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(if (locked) Icons.Rounded.Lock else Icons.Rounded.CellTower, contentDescription = null, tint = PosterText.secondary, modifier = Modifier.size(15.dp))
        Text(text, style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold), color = PosterText.secondary)
    }
}

/** The caller's name (or number), large: 34 sp semibold, smaller when it is long. */
@Composable
internal fun CallerName(text: String, modifier: Modifier = Modifier, size: Int = 34, start: Boolean = false, live: Boolean = true) {
    BasicText(
        text,
        style = TextStyle(
            fontFamily = InterDisplay,
            fontWeight = FontWeight.SemiBold,
            fontSize = size.sp,
            lineHeight = (size * 1.15f).sp,
            letterSpacing = (-0.4).sp,
            textAlign = if (start) TextAlign.Start else TextAlign.Center,
            color = PosterText.primary,
        ),
        maxLines = 2,
        autoSize = TextAutoSize.StepBased(minFontSize = 22.sp, maxFontSize = size.sp, stepSize = 2.sp),
        modifier = modifier
            .fillMaxWidth()
            .then(if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
    )
}

/** A line under the name: the number and its kind, the call's time. */
@Composable
internal fun SubLine(text: String, modifier: Modifier = Modifier, start: Boolean = false, live: Boolean = true, style: TextStyle = IosType.callout) {
    Text(
        text,
        style = style,
        color = PosterText.secondary,
        textAlign = if (start) TextAlign.Start else TextAlign.Center,
        modifier = modifier.then(if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
    )
}

/**
 * The caller's big round picture (the board's `.mono`): the contact's photo when the address book
 * has one, else their initials on glass, or a person for a number that isn't a contact.
 */
@Composable
internal fun CallerMonogram(name: String?, number: String?, size: Dp, modifier: Modifier = Modifier) {
    val photo = rememberNumberPhoto(number?.takeIf { name != null })
    if (photo != null) {
        Image(photo, contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.size(size).clip(CircleShape))
        return
    }
    val initials = name?.takeIf { number != null }?.let(AvatarSpec::initials)
    GlassSurface(modifier.size(size), CircleShape, GlassTone.Poster) {
        if (initials != null) {
            Text(
                initials,
                style = TextStyle(fontFamily = InterDisplay, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.36f).sp, letterSpacing = (-0.3).sp),
                color = PosterText.primary,
            )
        } else {
            Icon(Icons.Rounded.Person, contentDescription = null, tint = PosterText.primary, modifier = Modifier.size(size * 0.46f))
        }
    }
}

@Composable
private fun CallerMonogram(call: CallUi, size: Dp, modifier: Modifier = Modifier) = CallerMonogram(call.name, call.number, size, modifier)

/** A glass card on the poster (the board's `.ltx`): who the assistant screened, Link out of reach. */
@Composable
internal fun PosterCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    GlassSurface(modifier.fillMaxWidth(), RoundedCornerShape(24.dp), GlassTone.Poster, contentAlignment = Alignment.TopStart) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), content = content)
    }
}

/** An icon and a message on a [PosterCard]: a semibold [title], then [body]. */
@Composable
internal fun PosterNote(icon: ImageVector, title: String, body: String?) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, contentDescription = null, tint = PosterText.primary, modifier = Modifier.padding(top = 1.dp).size(18.dp))
        Column {
            Text(title, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = PosterText.primary)
            if (body != null) Text(body, style = IosType.subheadline, color = PosterText.secondary, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/** A change Link didn't take, under the Transcribe pill or control: what Link does instead. */
@Composable
private fun TranscribeRefused(call: CallUi, modifier: Modifier = Modifier, start: Boolean = false) {
    val on = call.transcribe ?: return
    if (!call.transcribeFailed || call.phase == CallPhase.ENDED) return
    Text(
        TranscriptRules.callNotChanged(on),
        style = IosType.footnote.copy(fontWeight = FontWeight.Medium),
        color = PosterText.error,
        textAlign = if (start) TextAlign.Start else TextAlign.Center,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Assertive },
    )
}

// ---- Incoming call (board 4) -------------------------------------------------------------------

/**
 * Board 4: ringing, server out of reach (Decline reads “Silence”), and the
 * endings that close by themselves (answered on another phone, missed).
 * Never names other phones: the contract doesn't say which phone won (README 2.1).
 */
@Composable
fun IncomingCallScreen(
    call: CallUi,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    /** Shown over the lock screen: the kicker gets a lock. */
    locked: Boolean = false,
    /** “21:04”: when the ringing ended, for the ended states. */
    endedAt: String? = null,
    /** Assistant: the first ring goes to the assistant (contract 4.16); shown while [CallUi.canSendToAssistant]. */
    onSendToAssistant: () -> Unit = {},
    /** The per-call Transcribe pill (contract 4.14); shown while the call view carries `transcribe`. */
    onTranscribe: (Boolean) -> Unit = {},
    /** Half-folded on a table: the caller above this hinge, Transcribe and the buttons below it. */
    tabletop: Hinge? = null,
    /** Message: this phone stops ringing and the conversation with the caller opens; null hides it. */
    onMessage: (() -> Unit)? = null,
    /** Texts can be sent ([nl.digitalpals.link.store.MessagesState.canCompose]); false hides Message. */
    canText: Boolean = true,
    /** Unfolded: where the fold runs, from the window's left; the screen splits there. */
    crease: Dp? = null,
) {
    val ended = call.phase == CallPhase.ENDED
    val buttons = RingButtons(call, onAnswer, onDecline, onSendToAssistant, onMessage, canText)
    CallPoster(call.avatar(), modifier) {
        if (tabletop != null) {
            TabletopSplit(
                tabletop,
                bottomColor = TABLETOP_BOTTOM,
                top = {
                    TabletopTop {
                        if (ended) IncomingEndedWho(call, locked, endedAt, beside = true) else IncomingWho(call, locked, beside = true)
                    }
                },
                bottom = {
                    Column(
                        Modifier
                            .align(Alignment.Center)
                            .verticalScroll(rememberScrollState())
                            .padding(top = 20.dp, bottom = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (ended) {
                            ClosesByItself()
                        } else {
                            RingTranscribe(call, onTranscribe, Modifier.padding(bottom = 18.dp))
                            RingButtonsRow(buttons)
                        }
                    }
                },
            )
            return@CallPoster
        }
        CallPanes(
            crease,
            single = {
                CoverColumn { short ->
                    if (ended) IncomingEndedWho(call, locked, endedAt, beside = false) else IncomingWho(call, locked, beside = false)
                    Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
                    if (ended) EndedFace(call, if (short) 96.dp else 132.dp) else CallerMonogram(call, if (short) 104.dp else 148.dp)
                    if (!ended) IncomingNotes(call, Modifier.padding(start = 28.dp, end = 28.dp, top = 22.dp))
                    if (!ended) RingTranscribe(call, onTranscribe, Modifier.padding(top = 14.dp))
                    Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
                    if (ended) {
                        ClosesByItself(Modifier.padding(bottom = 48.dp, top = 16.dp))
                    } else {
                        RingButtonsCover(buttons, Modifier.padding(bottom = 32.dp, top = 8.dp))
                    }
                }
            },
            left = {
                Spacer(Modifier.weight(1f))
                if (ended) IncomingEndedWho(call, locked, endedAt, beside = false) else IncomingWho(call, locked, beside = false)
                if (ended) EndedFace(call, 148.dp, Modifier.padding(top = 36.dp)) else CallerMonogram(call, 168.dp, Modifier.padding(top = 36.dp))
                if (!ended) IncomingNotes(call, Modifier.padding(top = 24.dp))
                Spacer(Modifier.weight(1f))
            },
            right = {
                Spacer(Modifier.weight(1f))
                if (ended) {
                    ClosesByItself(Modifier.padding(bottom = 48.dp))
                } else {
                    RingTranscribe(call, onTranscribe, Modifier.padding(bottom = 28.dp))
                    RingButtonsCover(buttons, Modifier.padding(bottom = 48.dp))
                }
            },
        )
    }
}

/** Above the name while it rings: how the call came, “Screened by the assistant” for a put-through. */
private fun CallUi.via(): String = if (screened) "${ReceptionistRules.SCREENED} · Link" else "Incoming call · Link"

/**
 * Who calls: the kicker, the name and the number (or its kind, or that it hasn't loaded).
 * [beside]: half-folded, the picture stands beside the words and the notes sit under them.
 */
@Composable
private fun IncomingWho(call: CallUi, locked: Boolean, beside: Boolean) {
    val number = call.number
    val what = when {
        number != null -> CallerText.numberLine(call) ?: PhoneFormat.kindLabel(number)
        !call.numberLoaded && !call.serverReachable -> "Number not loaded yet"
        else -> null
    }
    val who = CallNotifications.callerTitle(call)
    if (beside) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            CallerMonogram(call, 132.dp)
            Column(Modifier.widthIn(max = 560.dp)) {
                Kicker(call.via(), locked)
                CallerName(who, Modifier.padding(top = 8.dp), start = true)
                if (what != null) SubLine(what, Modifier.padding(top = 4.dp), start = true)
                if (call.suspectedSpam) SuspectedSpamChip(Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
                IncomingNotes(call, Modifier.padding(top = 16.dp))
            }
        }
        return
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Kicker(call.via(), locked)
        CallerName(who, Modifier.padding(top = 10.dp))
        if (what != null) SubLine(what, Modifier.padding(top = 4.dp))
        // The Pixel's label (contract 4.19) under who calls; it may come while it rings.
        if (call.suspectedSpam) SuspectedSpamChip(Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/**
 * Why it rings this way, under the picture (the board's reason line): who the assistant screened
 * and why (contract 4.16), and when Link is out of reach.
 */
@Composable
private fun IncomingNotes(call: CallUi, modifier: Modifier = Modifier) {
    if (!call.screened && call.serverReachable) return
    Column(modifier.widthIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (call.screened) ScreenedCard(call)
        if (!call.serverReachable) {
            PosterCard {
                PosterNote(Icons.Rounded.CloudOff, "Can't reach the Link server.", "Answering needs Wi-Fi at home or Tailscale. Trying again…")
            }
        }
    }
}

/**
 * A call the assistant put through (contract 4.16): who the caller said they are and why they
 * call, from the call view; until it arrives, only that the assistant screened it.
 */
@Composable
private fun ScreenedCard(call: CallUi) {
    PosterCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.SupportAgent, contentDescription = null, tint = PosterText.primary, modifier = Modifier.size(18.dp))
            Text(ReceptionistRules.SCREENED, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = PosterText.primary)
        }
        call.screenedName?.let {
            Text(it, style = IosType.headline, color = PosterText.primary, modifier = Modifier.padding(top = 8.dp))
        }
        call.screenedReason?.let {
            Text(
                it,
                style = IosType.subheadline,
                color = PosterText.secondary,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = if (call.screenedName != null) 2.dp else 8.dp),
            )
        }
    }
}

/** The ring's Transcribe pill (contract 4.14) and, when Link didn't take a change, what it does. */
@Composable
private fun RingTranscribe(call: CallUi, onTranscribe: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val on = call.transcribe ?: return
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        TranscribePill(on, locked = call.transcribeLocked, onChange = onTranscribe, enabled = !call.sendingToAssistant)
        TranscribeRefused(call, Modifier.padding(top = 4.dp, start = 24.dp, end = 24.dp))
    }
}

/** What TalkBack says for Message on the ring. */
const val MESSAGE_INSTEAD = "Decline and send a message"

/** The ring's buttons: which there are and what each does. */
private class RingButtons(
    val call: CallUi,
    val onAnswer: () -> Unit,
    val onDecline: () -> Unit,
    val onSendToAssistant: () -> Unit,
    onMessage: (() -> Unit)?,
    canText: Boolean,
) {
    val assistant = call.canSendToAssistant || call.sendingToAssistant

    /**
     * Message only while it rings, while texts can be sent, and for a number the composer would
     * answer (the conversation's rule: [SmsRules.replyBlock]); not for a withheld or foreign one.
     */
    val onMessage: (() -> Unit)? = onMessage?.takeIf {
        val number = call.number
        call.phase == CallPhase.RINGING && canText && number != null && !call.withheld && SmsRules.replyBlock(number) == null
    }
}

@Composable
private fun DeclineButton(b: RingButtons, size: Dp) {
    val label = if (b.call.serverReachable) "Decline" else "Silence"
    CallControl(label, Icons.Rounded.CallEnd, label, size = size, fill = ControlFill.Red, enabled = !b.call.sendingToAssistant, onClick = b.onDecline)
}

@Composable
private fun AnswerButton(b: RingButtons, size: Dp) {
    CallControl(
        "Answer",
        Icons.Rounded.Call,
        "Answer",
        size = size,
        fill = ControlFill.Green,
        enabled = b.call.serverReachable && !b.call.sendingToAssistant,
        onClick = b.onAnswer,
    )
}

@Composable
private fun MessageButton(b: RingButtons, size: Dp) {
    val onMessage = b.onMessage ?: return
    // It declines this phone's ring and opens the conversation: TalkBack says both. Texts go through
    // the server, so it waits for the server like Answer.
    CallControl(
        "Message",
        Icons.Rounded.ChatBubble,
        MESSAGE_INSTEAD,
        size = size,
        enabled = b.call.serverReachable && !b.call.sendingToAssistant,
        onClick = onMessage,
    )
}

@Composable
private fun AssistantButton(b: RingButtons, size: Dp) {
    if (!b.assistant) return
    CallControl(
        ReceptionistRules.SEND,
        Icons.Rounded.SupportAgent,
        "Send to the assistant",
        size = size,
        fill = ControlFill.Assistant,
        enabled = b.call.canSendToAssistant,
        onClick = b.onSendToAssistant,
    )
}

/**
 * The cover's ring buttons: Message and Assistant as small glass buttons (the board's `.isml`),
 * then red Decline and green Answer where the thumbs are, each small one above its big one.
 */
@Composable
private fun RingButtonsCover(b: RingButtons, modifier: Modifier = Modifier) {
    val big = 76.dp
    val small = 58.dp
    val side = 36.dp
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (b.assistant || b.onMessage != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = side + (big - small) / 2),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Box(Modifier.widthIn(min = small)) { MessageButton(b, small) }
                Box(Modifier.widthIn(min = small)) { AssistantButton(b, small) }
            }
            Spacer(Modifier.height(24.dp))
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = side),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            DeclineButton(b, big)
            AnswerButton(b, big)
        }
    }
}

/** Half-folded: one row of big buttons below the hinge, Decline first and Answer last. */
@Composable
private fun RingButtonsRow(b: RingButtons) {
    Row(horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.Top) {
        DeclineButton(b, 78.dp)
        MessageButton(b, 78.dp)
        AssistantButton(b, 78.dp)
        AnswerButton(b, 78.dp)
    }
}

/** A ring that ended by itself: what happened (never which phone), the caller and when. */
@Composable
private fun IncomingEndedWho(call: CallUi, locked: Boolean, endedAt: String?, beside: Boolean) {
    val end = call.end
    // Without a number: “Withheld number” or “Unknown number” as in the title elsewhere; nothing while it loads.
    val numberText = call.number?.let { PhoneFormat.format(PhoneFormat.toNational(it)) }
        ?: CallerText.title(call).takeIf { call.withheld || call.numberLoaded }
    val what = listOfNotNull(call.name?.takeIf { numberText != null }, numberText, endedAt).joinToString(" · ").ifEmpty { null }
    val detail = end?.detail?.replaceFirstChar { it.uppercase() }
    val words: @Composable (Boolean) -> Unit = { start ->
        Kicker("Link", locked)
        CallerName(end?.title ?: "Call ended", Modifier.padding(top = 10.dp), size = 28, start = start)
        if (what != null) SubLine(what, Modifier.padding(top = 4.dp), start = start)
        if (detail != null) SubLine(detail, Modifier.padding(top = 4.dp), start = start, live = false, style = IosType.subheadline)
        if (call.suspectedSpam) SuspectedSpamChip(Modifier.padding(top = 12.dp))
    }
    if (beside) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            EndedFace(call, 120.dp)
            Column(Modifier.widthIn(max = 560.dp)) { words(true) }
        }
        return
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { words(false) }
}

/** How a ring ended, as a big round face: another phone, the assistant (purple), missed, or ended. */
@Composable
private fun EndedFace(call: CallUi, size: Dp, modifier: Modifier = Modifier) {
    val end = call.end
    val assistant = end != null && CallRules.forAssistant(end)
    val icon = when {
        end == CallRules.ANSWERED_ELSEWHERE -> Icons.Rounded.PhoneAndroid
        assistant -> Icons.Rounded.SupportAgent
        end?.missed == true -> Icons.AutoMirrored.Rounded.CallMissed
        else -> Icons.Rounded.CallEnd
    }
    if (assistant) {
        Box(
            modifier
                .size(size)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0x8CAF52DE), Color(0x805856D6)))),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, contentDescription = null, tint = PosterText.primary, modifier = Modifier.size(size * 0.42f)) }
    } else {
        GlassSurface(modifier.size(size), CircleShape, GlassTone.Poster) {
            Icon(icon, contentDescription = null, tint = PosterText.primary, modifier = Modifier.size(size * 0.42f))
        }
    }
}

@Composable
private fun ClosesByItself(modifier: Modifier = Modifier) {
    Text(
        "This closes by itself.",
        style = IosType.subheadline,
        color = PosterText.secondary,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

// ---- In call (board 5) -------------------------------------------------------------------------

/** The label and icon of an audio route, as the in-call screen and the audio sheet show it. */
fun AudioRoute.label(): String = when (type) {
    RouteType.EARPIECE -> "Phone"
    RouteType.SPEAKER -> "Speaker"
    RouteType.WIRED -> "Wired headset"
    RouteType.BLUETOOTH -> name
}

private fun RouteType.icon(): ImageVector = when (this) {
    RouteType.EARPIECE -> Icons.Rounded.Smartphone
    RouteType.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    RouteType.BLUETOOTH -> Icons.Rounded.Bluetooth
    RouteType.WIRED -> Icons.Rounded.Headset
}

/** “03:12”, “Calling…”, or “Call ended · 12:31”; “Connecting…” or “Calling…” while Link waits for the Pixel's audio. */
fun callStatusLine(call: CallUi, nowMs: Long): String = when (call.shownPhase) {
    CallPhase.RINGING -> "Incoming call"
    CallPhase.ANSWERING -> "Connecting…"
    CallPhase.CALLING -> "Calling…"
    CallPhase.CONNECTED -> call.connectedAtMs?.let { CallRules.timer(nowMs - it) } ?: "Connected"
    CallPhase.ENDED -> CallNotifications.endLine(call) ?: "Call ended"
}

/**
 * Board 5: calling, connected (timer, codec chip, Transcribe, mute, keypad, audio
 * output), the tone pad, the audio output sheet and the end state. Louder is on the volume
 * keys only (CallActivity, [handleCallVolume]): design B has no button for it.
 */
@Composable
fun InCallScreen(
    call: CallUi,
    nowMs: Long,
    keypadOpen: Boolean,
    audioSheetOpen: Boolean,
    onMute: (Boolean) -> Unit,
    onToggleKeypad: () -> Unit,
    onDtmf: (Char) -> Unit,
    onAudio: () -> Unit,
    onSelectRoute: (String) -> Unit,
    onDismissAudio: () -> Unit,
    onHangup: () -> Unit,
    modifier: Modifier = Modifier,
    /** The audio button when the only outputs are the earpiece and the speaker. */
    onToggleSpeaker: () -> Unit = {},
    /** The per-call Transcribe pill (contract 4.14): on at any time, locked once connected and on. */
    onTranscribe: (Boolean) -> Unit = {},
    /** Half-folded on a table: who and how long above this hinge, the controls below it. */
    tabletop: Hinge? = null,
    /** Unfolded: where the fold runs, from the window's left; the screen splits there. */
    crease: Dp? = null,
) {
    val connected = call.phase == CallPhase.CONNECTED
    val actions = InCallActions(onMute, onToggleKeypad, onAudio, onToggleSpeaker, onHangup, onTranscribe)
    CallPoster(call.avatar(), modifier) {
        OverlayHost(
            overlay = if (audioSheetOpen && call.audioLive()) {
                { AudioSheet(call, onSelectRoute) }
            } else {
                null
            },
            onDismiss = onDismissAudio,
        ) {
            when {
                tabletop != null && keypadOpen && connected -> TabletopTonePad(tabletop, call, nowMs, onDtmf, onToggleKeypad, onHangup)
                tabletop != null -> TabletopInCall(tabletop, call, nowMs, actions)
                keypadOpen && connected -> CallPanes(
                    crease,
                    single = { ToneColumn { viewport -> TonePad(viewport, call, nowMs, onDtmf, onToggleKeypad, onHangup) } },
                    left = {
                        Spacer(Modifier.weight(1f))
                        ToneHeader(call, nowMs, short = false)
                        ToneDigits(call, Modifier.padding(top = 24.dp).fillMaxWidth())
                        Spacer(Modifier.weight(1f))
                    },
                    right = {
                        Spacer(Modifier.weight(1f))
                        PosterDialPad(onDtmf, Modifier.fillMaxWidth().height(DialPadMetrics.height(DialPadMetrics.MAX_KEY)))
                        ToneFooter(onToggleKeypad, onHangup, short = false)
                        Spacer(Modifier.weight(1f))
                    },
                )
                else -> CallPanes(
                    crease,
                    single = { MainCallView(call, nowMs, actions) },
                    left = {
                        Spacer(Modifier.weight(1f))
                        InCallWho(call, nowMs, actions)
                        CallerMonogram(call, 168.dp, Modifier.padding(top = 40.dp))
                        Spacer(Modifier.weight(1f))
                    },
                    right = {
                        Spacer(Modifier.weight(1f))
                        InCallButtons(call, actions)
                        Spacer(Modifier.weight(1f))
                    },
                )
            }
        }
    }
}

/** What the in-call controls do: [InCallScreen]'s callbacks, passed on together. */
private class InCallActions(
    val onMute: (Boolean) -> Unit,
    val onToggleKeypad: () -> Unit,
    val onAudio: () -> Unit,
    val onToggleSpeaker: () -> Unit,
    val onHangup: () -> Unit,
    val onTranscribe: (Boolean) -> Unit,
)

/**
 * The output can change from the moment Link's leg exists: while calling, answering
 * and connected (Linphone keeps the choice for the call's audio; Telecom takes it for
 * a call it knows), as soon as the outputs are known.
 */
private fun CallUi.audioLive(): Boolean =
    (phase == CallPhase.CALLING || phase == CallPhase.ANSWERING || phase == CallPhase.CONNECTED) && routes.isNotEmpty()

/** The cover's call: who and how long on top, the picture, then Mute, Keypad and Speaker, and End alone below. */
@Composable
private fun MainCallView(call: CallUi, nowMs: Long, actions: InCallActions) {
    CoverColumn { short ->
        InCallWho(call, nowMs, actions, Modifier.padding(top = if (short) 20.dp else 30.dp))
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        CallerMonogram(call, if (short) 88.dp else 124.dp)
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        InCallButtons(call, actions, Modifier.padding(top = 8.dp, bottom = 28.dp))
    }
}

/**
 * Who and how long (the board's in-call top): the name, the number, the timer in even figures,
 * then the codec chip and Transcribe as a pill under it, and what Link refused.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InCallWho(call: CallUi, nowMs: Long, actions: InCallActions, modifier: Modifier = Modifier) {
    val connected = call.phase == CallPhase.CONNECTED
    val ended = call.phase == CallPhase.ENDED
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CallerName(CallNotifications.callerTitle(call))
        CallerText.numberLine(call)?.let { SubLine(it, Modifier.padding(top = 4.dp), live = false, style = IosType.subheadline) }
        SubLine(
            callStatusLine(call, nowMs),
            Modifier.padding(top = 4.dp),
            live = call.shownPhase != CallPhase.CONNECTED,
            style = IosType.callout.tabular(),
        )
        if (call.suspectedSpam) SuspectedSpamChip(Modifier.padding(top = 12.dp))
        val codec = call.codec?.takeIf { connected }
        val transcribe = call.transcribe?.takeIf { !ended }
        if (codec != null || transcribe != null) {
            FlowRow(
                Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (codec != null) CodecChip(codec)
                if (transcribe != null) {
                    TranscribePill(transcribe, locked = call.transcribeLocked, onChange = actions.onTranscribe, connected = connected)
                }
            }
        }
        TranscribeRefused(call, Modifier.padding(top = 4.dp))
    }
}

/** The codec as a glass chip: “HD voice · G.722” with a wave, or the plain codec. */
@Composable
private fun CodecChip(label: String, modifier: Modifier = Modifier) {
    CallChip(if (label.startsWith("HD voice")) Icons.Rounded.GraphicEq else null, label, modifier)
}

/** Mute, Keypad and Speaker in a row of round glass buttons, then End alone, centred (the board's `.cgrid`). */
@Composable
private fun InCallButtons(call: CallUi, actions: InCallActions, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier
                .widthIn(max = 400.dp)
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.Top,
        ) {
            InCallControls(call, actions, size = 76.dp, cell = Modifier.weight(1f))
        }
        EndCallButton(onClick = actions.onHangup, enabled = call.phase != CallPhase.ENDED, modifier = Modifier.padding(top = 20.dp))
    }
}

/**
 * Mute, Keypad and the audio output (a one-tap Speaker with only earpiece and speaker, else the
 * picker); with [transcribe], also Transcribe as a control (the half-folded screen; elsewhere it
 * is the pill under the timer).
 */
@Composable
private fun InCallControls(call: CallUi, actions: InCallActions, size: Dp, cell: Modifier = Modifier, transcribe: Boolean = false) {
    val connected = call.phase == CallPhase.CONNECTED
    val ended = call.phase == CallPhase.ENDED
    CallControl(
        label = if (call.muted) "Muted" else "Mute",
        icon = Icons.Rounded.MicOff,
        on = call.muted,
        enabled = !ended,
        description = "Mute",
        size = size,
        toggle = { actions.onMute(!call.muted) },
        modifier = cell,
    )
    CallControl(
        label = "Keypad",
        icon = Icons.Rounded.Dialpad,
        enabled = connected,
        description = "Keypad",
        size = size,
        onClick = actions.onToggleKeypad,
        modifier = cell,
    )
    val route = call.route
    val routeLabel = route?.label() ?: "Phone"
    when (val button = RouteRules.button(call.routes, route)) {
        // Earpiece and speaker only: one tap switches (with a headset, the picker).
        is AudioButton.Speaker -> CallControl(
            label = "Speaker",
            icon = Icons.AutoMirrored.Rounded.VolumeUp,
            on = button.on,
            enabled = call.audioLive(),
            description = "Speaker",
            size = size,
            toggle = actions.onToggleSpeaker,
            modifier = cell,
        )
        // The picker: white while the sound goes anywhere but the earpiece, as iOS's audio button.
        else -> CallControl(
            label = routeLabel,
            icon = (route?.type ?: RouteType.EARPIECE).icon(),
            on = route != null && route.type != RouteType.EARPIECE,
            enabled = call.audioLive(),
            description = "Audio output: $routeLabel",
            size = size,
            onClick = actions.onAudio,
            modifier = cell,
        )
    }
    if (transcribe) {
        call.transcribe?.let { on ->
            CallControl(
                label = if (on && connected) TRANSCRIBING else TranscriptRules.CALL_SWITCH,
                icon = Icons.AutoMirrored.Rounded.Subject,
                on = on,
                enabled = !ended,
                description = TranscriptRules.CALL_SWITCH,
                size = size,
                locked = call.transcribeLocked,
                lockedState = TranscriptRules.CALL_LOCKED,
                toggle = { actions.onTranscribe(!on) },
                modifier = cell,
            )
        }
    }
}

// ---- half-folded -------------------------------------------------------------------------------

/** The bottom half of a half-folded call: the poster a shade deeper (the board's `.poster-warm2`). */
internal val TABLETOP_BOTTOM = Color.Black.copy(alpha = 0.3f)

/** A half-folded screen's top half: [content] in its middle, clear of the hinge, scrolling when it doesn't fit. */
@Composable
private fun BoxScope.TabletopTop(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .align(Alignment.Center)
            .verticalScroll(rememberScrollState())
            .padding(start = 48.dp, end = 48.dp, top = 10.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

/**
 * Half-folded on a table (the board's “Half-folded”): above the hinge the picture, the name, the
 * timer and chips (the codec, the speaker the fold turned on); below it one row of big glass
 * buttons (Mute, Keypad, Speaker, Transcribe) and a wide red End.
 */
@Composable
private fun TabletopInCall(hinge: Hinge, call: CallUi, nowMs: Long, actions: InCallActions) {
    val connected = call.phase == CallPhase.CONNECTED
    val ended = call.phase == CallPhase.ENDED
    TabletopSplit(
        hinge,
        bottomColor = TABLETOP_BOTTOM,
        top = {
            TabletopTop {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                    CallerMonogram(call, 120.dp)
                    Column(Modifier.widthIn(max = 560.dp)) {
                        CallerName(CallNotifications.callerTitle(call), start = true)
                        CallerText.numberLine(call)?.let { SubLine(it, Modifier.padding(top = 2.dp), start = true, live = false, style = IosType.subheadline) }
                        SubLine(
                            callStatusLine(call, nowMs),
                            Modifier.padding(top = 4.dp),
                            start = true,
                            live = call.shownPhase != CallPhase.CONNECTED,
                            style = IosType.title3.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = TABULAR),
                        )
                        if (call.suspectedSpam) SuspectedSpamChip(Modifier.padding(top = 14.dp))
                        TabletopChips(call, Modifier.padding(top = 14.dp))
                        TranscribeRefused(call, Modifier.padding(top = 10.dp), start = true)
                    }
                }
            }
        },
        bottom = {
            Row(
                Modifier
                    .align(Alignment.Center)
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 40.dp, end = 40.dp, top = 20.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(26.dp),
                verticalAlignment = Alignment.Top,
            ) {
                InCallControls(call, actions, size = 78.dp, transcribe = !ended)
                EndCallButton(onClick = actions.onHangup, enabled = !ended, size = 78.dp, width = 132.dp)
            }
        },
    )
}

/** Under the half-folded call's timer: the codec and the speaker the fold turned on. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TabletopChips(call: CallUi, modifier: Modifier = Modifier) {
    val codec = call.codec?.takeIf { call.phase == CallPhase.CONNECTED }
    val speaker = call.speakerByFold && call.route?.type == RouteType.SPEAKER && call.phase != CallPhase.ENDED
    if (codec == null && !speaker) return
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (codec != null) CodecChip(codec)
        if (speaker) CallChip(Icons.AutoMirrored.Rounded.VolumeUp, SPEAKER_HALF_FOLDED)
    }
}

/** The half-folded call's speaker chip. */
private const val SPEAKER_HALF_FOLDED = "Speaker on · half-folded"

/** Half-folded with the tone pad open: who and the tones sent above the hinge, the pad, End and Hide below it. */
@Composable
private fun TabletopTonePad(
    hinge: Hinge,
    call: CallUi,
    nowMs: Long,
    onDtmf: (Char) -> Unit,
    onHide: () -> Unit,
    onHangup: () -> Unit,
) {
    TabletopSplit(
        hinge,
        bottomColor = TABLETOP_BOTTOM,
        top = {
            TabletopTop {
                ToneHeader(call, nowMs, short = false)
                ToneDigits(call, Modifier.padding(top = 16.dp).widthIn(max = 560.dp))
            }
        },
        bottom = {
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 40.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(36.dp, Alignment.CenterHorizontally),
            ) {
                PosterDialPad(onDtmf, Modifier.widthIn(max = 420.dp).weight(1f, fill = false).fillMaxHeight())
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    EndCallButton(onClick = onHangup, size = 78.dp, width = 132.dp)
                    HideButton(onHide)
                }
            }
        },
    )
}

// ---- the tone pad ------------------------------------------------------------------------------

/** The tone pad's column: like the cover's column, with the height it has to fill. */
@Composable
private fun ToneColumn(content: @Composable (Dp) -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(
            Modifier
                .widthIn(max = 480.dp)
                .fillMaxHeight()
                .systemBarsPadding(),
        ) {
            val viewport = maxHeight
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { content(viewport) }
        }
    }
}

@Composable
private fun TonePad(
    viewport: Dp,
    call: CallUi,
    nowMs: Long,
    onDtmf: (Char) -> Unit,
    onHide: () -> Unit,
    onHangup: () -> Unit,
) {
    val short = viewport < 640.dp
    // As the keypad: the keys follow the height, so End stays on a short (cover) screen.
    PadLayout(
        viewport = viewport,
        modifier = Modifier.fillMaxWidth(),
        topGap = 56.dp,
        minPadGap = if (short) 8.dp else 16.dp,
        header = { ToneHeader(call, nowMs, short) },
        body = { ToneDigits(call, Modifier.padding(horizontal = 24.dp).fillMaxWidth()) },
        pad = { PosterDialPad(onDtmf, Modifier.fillMaxWidth()) },
        footer = { ToneFooter(onHide, onHangup, short) },
    )
}

/** Under the tone pad: Hide, and End in the middle. */
@Composable
private fun ToneFooter(onHide: () -> Unit, onHangup: () -> Unit, short: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 32.dp, end = 32.dp, top = if (short) 10.dp else 20.dp, bottom = if (short) 14.dp else 30.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { HideButton(onHide) }
        EndCallButton(onClick = onHangup, size = 72.dp, label = null)
        Spacer(Modifier.weight(1f))
    }
}

/** Hide the tone pad: plain white text, as iOS's. */
@Composable
private fun HideButton(onHide: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onHide)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("Hide", style = IosType.headline, color = PosterText.primary)
    }
}

/**
 * The dial pad on the poster: the keypad's own pad ([FittedDialPad]) in the poster's colours,
 * its keys white glass and the digits white. No '+' on a held 0: it sends tones, and '+' isn't one.
 */
@Composable
private fun PosterDialPad(onDtmf: (Char) -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    MaterialTheme(
        colorScheme = scheme.copy(
            surfaceContainerHigh = Color.White.copy(alpha = 0.16f),
            onSurface = PosterText.primary,
            onSurfaceVariant = PosterText.secondary,
        ),
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
    ) {
        FittedDialPad(onKey = onDtmf, flat = false, allowPlus = false, modifier = modifier)
    }
}

/** The tone pad's header: who, and the call's time and codec. */
@Composable
private fun ToneHeader(call: CallUi, nowMs: Long, short: Boolean) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            CallNotifications.callerTitle(call),
            style = IosType.title3,
            color = PosterText.primary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = if (short) 14.dp else 22.dp, start = 24.dp, end = 24.dp),
        )
        val codec = call.codec?.let { if (it.startsWith("HD voice")) "HD voice" else it }
        Text(
            listOfNotNull(callStatusLine(call, nowMs), codec).joinToString(" · "),
            style = IosType.subheadline.tabular(),
            color = PosterText.secondary,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** The tones sent in this call, large. */
@Composable
private fun ToneDigits(call: CallUi, modifier: Modifier = Modifier) {
    BasicText(
        call.dtmf.toList().joinToString(" "),
        style = TextStyle(
            fontFamily = InterDisplay,
            fontSize = 40.sp,
            lineHeight = 48.sp,
            letterSpacing = 0.12.em,
            textAlign = TextAlign.Center,
            color = PosterText.primary,
        ),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = 20.sp, maxFontSize = 40.sp, stepSize = 2.sp),
        modifier = modifier
            .heightIn(min = 48.dp)
            .semantics {
                contentDescription = if (call.dtmf.isEmpty()) "No tones sent" else "Tones sent: " + call.dtmf.toList().joinToString(" ")
            },
    )
}

// ---- the audio output sheet --------------------------------------------------------------------

@Composable
private fun AudioSheet(call: CallUi, onSelectRoute: (String) -> Unit) {
    LinkSheet("Audio output") {
        GroupCard(Modifier.padding(bottom = 8.dp)) {
            call.routes.forEachIndexed { i, route ->
                if (i > 0) GroupSeparator(inset = 56.dp)
                RouteRow(
                    icon = route.type.icon(),
                    title = route.label(),
                    subtitle = if (route.type == RouteType.BLUETOOTH) "Bluetooth · connected" else null,
                    selected = route.id == call.route?.id,
                    enabled = true,
                    onClick = { onSelectRoute(route.id) },
                )
            }
            if (call.routes.none { it.type == RouteType.WIRED }) {
                if (call.routes.isNotEmpty()) GroupSeparator(inset = 56.dp)
                RouteRow(Icons.Rounded.Headset, "Wired headset", "Not plugged in", selected = false, enabled = false, onClick = {})
            }
        }
    }
}

/** One output in the sheet (iOS's route list): its icon, its name, and a blue check on the one in use. */
@Composable
private fun RouteRow(icon: ImageVector, title: String, subtitle: String?, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val ios = LinkTheme.ios
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { if (!enabled) stateDescription = "Not available" }
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = when {
                selected -> ios.tint
                enabled -> ios.secondaryLabel
                else -> ios.tertiaryLabel
            },
            modifier = Modifier.size(26.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(title, style = IosType.body, color = if (enabled) ios.label else ios.tertiaryLabel)
            if (subtitle != null) Text(subtitle, style = IosType.footnote, color = ios.secondaryLabel)
        }
        if (selected) Icon(Icons.Rounded.Check, contentDescription = null, tint = ios.tint, modifier = Modifier.size(22.dp))
    }
}
