package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Spellcheck
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.ZoneId
import kotlin.math.roundToInt
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.api.TranscriptsPatch
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.LinkHealth
import nl.digitalpals.link.domain.RecentRow
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.StatusRules
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.domain.VocabularyRules
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.store.StatusState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/*
 * The Link tab's pages for what the server shares between both phones (docs/design/android-redesign):
 * the Link server, the assistant and transcripts. Quiet hours, the Gateway and Phones have their own files.
 */

/**
 * A page (design B): round glass buttons on top (back, [actions]) and a scrolling body that starts
 * with its Large Title, or with [header] (a centred icon and name) in its place. Without [onBack]
 * (unfolded, the right pane's first page) the [actions] sit at the title's end.
 */
@Composable
internal fun Page(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    actions: (@Composable () -> Unit)? = null,
    header: (@Composable () -> Unit)? = null,
    /** Under the Large Title (“Shared · changes reach both phones”). */
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxSize()) {
        if (onBack != null) NavRow(onBack = onBack, actions = { actions?.invoke() })
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(top = if (onBack == null) 12.dp else 0.dp, bottom = 24.dp),
        ) {
            when {
                header != null -> {
                    if (onBack == null && actions != null) Row(Modifier.fillMaxWidth().padding(end = 8.dp), horizontalArrangement = Arrangement.End) { actions() }
                    header()
                }
                onBack == null && actions != null -> LargeTitle(title, subtitle = subtitle, trailing = { actions() })
                else -> LargeTitle(title, subtitle = subtitle)
            }
            content()
        }
    }
}

/**
 * A page's centred header (the board's `.dh`): a big icon ([icon]), the [title] and up to two
 * lines under it; [status] is the first line with a coloured dot (“● Running · Link 0.1.0”).
 */
@Composable
internal fun CentredHeader(
    title: String,
    icon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    status: Pair<String, androidx.compose.ui.graphics.Color>? = null,
    line: String? = null,
    line2: String? = null,
) {
    val ios = LinkTheme.ios
    Column(
        modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        icon()
        Text(
            title,
            style = IosType.title2.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp).semantics { heading() },
        )
        status?.let { (text, dot) ->
            Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                Text(text, style = IosType.footnote, color = ios.label, textAlign = TextAlign.Center)
            }
        }
        line?.let { Text(it, style = IosType.footnote, color = ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 2.dp)) }
        line2?.let { Text(it, style = IosType.footnote, color = ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 1.dp)) }
    }
}

/** The big app-icon square of a [CentredHeader] (68 dp, the board's `.appi`). */
@Composable
internal fun AppIcon(icon: ImageVector, color: androidx.compose.ui.graphics.Color, size: androidx.compose.ui.unit.Dp = 68.dp) {
    IconSquare(
        icon,
        modifier = Modifier.shadow(10.dp, RoundedCornerShape(size * 0.27f), ambientColor = androidx.compose.ui.graphics.Color.Transparent, spotColor = color),
        size = size,
        container = color,
    )
}

/** Keep the scope visible at the point where a change is made. */
@Composable
internal fun ScopePill(label: String, icon: ImageVector) {
    val tint = MaterialTheme.colorScheme.primary
    GlassPill(Modifier.padding(end = 4.dp), compact = true) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
        Text(label, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = tint, modifier = Modifier.padding(start = 6.dp))
    }
}

@Composable
internal fun AllPhonesPill() = ScopePill("All phones", Icons.Filled.Devices)

// ---- the Link server ------------------------------------------------------------------------------

/**
 * Settings › Link server: health, management and maintenance. The App
 * releases, Backups and Event log rows and the Maintenance group each draw nothing while null.
 */
@Composable
fun ServerPage(
    status: StatusState,
    nowMs: Long,
    zone: ZoneId,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    appReleases: (@Composable (Shape) -> Unit)? = null,
    backups: (@Composable (Shape) -> Unit)? = null,
    eventLog: (@Composable (Shape) -> Unit)? = null,
    maintenance: (@Composable () -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    val s = status.status
    Page(
        "Link server",
        onBack,
        modifier,
        actions = { ScopePill("Server", Icons.Filled.Dns) },
        header = {
            val serverNow = status.serverNow(nowMs)
            CentredHeader(
                "Link server",
                icon = { AppIcon(Icons.Filled.Dns, ios.indigo) },
                modifier = Modifier.alpha(if (s != null && status.stale(nowMs)) 0.6f else 1f),
                status = s?.let { toneLine(LinkHealth.serverCaption(it.server, it.line), "Link ${it.server.version}", StatusRules.serverTone(it.server, it.line)) },
                line = s?.let { StatusRules.upSince(it.server, serverNow, zone) },
            )
        },
    ) {
        when {
            s == null && status.notFound -> EmptyState(Icons.Filled.Info, "Status needs a newer Link server", body = "Update the call service on the server to see it here.")
            s == null && (status.unreachable || status.paused) -> EmptyState(
                Icons.Filled.CloudOff,
                if (status.paused) "This phone is paused" else "Can't reach Link",
                body = if (status.paused) "The checks show again when the server turns this phone back on." else "The checks show when Link answers. This phone may be away from home without Tailscale.",
            )
            s == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            else -> {
                GroupLabel("Health")
                HealthGrid(
                    listOf(
                        Triple(StatusRules.asterisk(s.server), Icons.Filled.Link, ios.indigo),
                        Triple(StatusRules.line(s.line), Icons.Filled.Call, MaterialTheme.colorScheme.primary),
                        Triple(StatusRules.texts(s.line), Icons.Filled.Sms, MaterialTheme.colorScheme.primary),
                        Triple(StatusRules.storage(s.server), Icons.Filled.Save, ios.gray),
                        Triple(StatusRules.Row("Calls now", s.server.activeCalls.toString()), Icons.Filled.History, ios.orange),
                    ),
                    Modifier.alpha(if (status.stale(nowMs)) 0.6f else 1f),
                )
                StatusRules.issues(s.line).forEach { text ->
                    ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
                        BannerText(Icons.Filled.Warning, null, text)
                    }
                }
            }
        }
        if (appReleases != null || backups != null || eventLog != null) {
            GroupLabel("Manage")
            SegGroup {
                appReleases?.let { row(it) }
                backups?.let { row(it) }
                eventLog?.let { row(it) }
            }
        }
        maintenance?.invoke()
    }
}

/** A header's status line: the caption and what follows, with the tone's dot. */
@Composable
internal fun toneLine(caption: String, rest: String?, tone: Tone): Pair<String, androidx.compose.ui.graphics.Color> =
    (if (rest != null) "$caption · $rest" else caption) to toneTint(tone)

/** The answer-after slider's name for TalkBack. */
const val ANSWER_AFTER_SLIDER = "Change when the assistant answers"

/**
 * The Link server's health (the board's `.hgrid`): two checks a row in one white group, each a
 * small coloured square, its name, and a blue check, an orange or a red mark; a check that isn't
 * fine says why under its name. TalkBack reads the name, the value and OK, Check or Problem.
 */
@Composable
private fun HealthGrid(checks: List<Triple<StatusRules.Row, ImageVector, androidx.compose.ui.graphics.Color>>, modifier: Modifier = Modifier) {
    GroupCard(modifier, padding = 5.dp) {
        checks.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                pair.forEach { (row, icon, color) -> HealthCell(row, icon, color, Modifier.weight(1f).fillMaxHeight()) }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun HealthCell(row: StatusRules.Row, icon: ImageVector, square: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    val ios = LinkTheme.ios
    val (mark, what) = when (row.tone) {
        Tone.GOOD -> Icons.Filled.CheckCircle to "OK"
        Tone.WARN -> Icons.Filled.Warning to "Check"
        Tone.BAD -> Icons.Filled.Error to "Problem"
        Tone.NONE -> null to null
    }
    val problem = row.tone == Tone.WARN || row.tone == Tone.BAD
    Row(
        modifier
            .heightIn(min = 44.dp)
            .padding(start = 9.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${row.title}: ${row.value}"
                if (what != null) stateDescription = what
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        IconSquare(icon, size = 26.dp, container = square)
        Column(Modifier.weight(1f)) {
            Text(row.title, style = IosType.subheadline.copy(fontWeight = FontWeight.Medium), color = ios.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (problem) Text(row.value, style = IosType.caption, color = toneTint(row.tone), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        when {
            mark != null -> Icon(mark, contentDescription = null, tint = toneTint(row.tone), modifier = Modifier.size(20.dp))
            else -> Text(row.value, style = IosType.footnote.tabular(), color = ios.secondaryLabel, maxLines = 1)
        }
    }
}

// ---- the assistant ----------------------------------------------------------------------------------

/**
 * The assistant's controls (contract 4.16): its switch, then “When it answers”: the delay as an
 * iOS slider over [ReceptionistRules.MIN_ANSWER_AFTER_S]–[ReceptionistRules.MAX_ANSWER_AFTER_S]
 * and whether it answers during quiet hours; then whether suspected spam goes to it (4.19). One
 * change at a time; nothing when Link sends no group (an older Link).
 */
@Composable
fun ReceptionistSection(state: SettingsState, onChange: (ReceptionistPatch) -> Unit) {
    val r = state.shownReceptionist ?: return
    val ios = LinkTheme.ios
    val enabled = state.canChangeReceptionist
    val sending = state.sendingReceptionist
    SegGroup {
        row { shape ->
            SegSwitch(
                title = ReceptionistRules.SWITCH,
                checked = r.enabled,
                onChange = { onChange(ReceptionistPatch(enabled = it)) },
                shape = shape,
                subtitle = ReceptionistRules.switchLine(r),
                icon = Icons.Outlined.SupportAgent,
                iconTint = ios.purple,
                enabled = enabled,
                pending = sending?.enabled != null,
                dimWhenOff = sending == null,
                assistant = true,
            )
        }
    }
    // The delay and the quiet-hours choice are kept while it's off; they change only while it's on.
    val more = enabled && r.enabled
    GroupLabel("When it answers")
    SegGroup {
        row { shape -> AnswerAfterRow(r.answerAfterS, more, r.enabled, sending?.answerAfterS != null, shape, onChange) }
        row { shape ->
            SegSwitch(
                title = ReceptionistRules.QUIET_HOURS,
                checked = r.duringQuietHours,
                onChange = { onChange(ReceptionistPatch(duringQuietHours = it)) },
                shape = shape,
                subtitle = ReceptionistRules.quietHoursLine(r),
                icon = Icons.Outlined.Bedtime,
                iconTint = ios.indigo,
                enabled = more,
                pending = sending?.duringQuietHours != null,
                assistant = true,
            )
        }
    }
    GroupFooter(ReceptionistRules.WHEN_FOOTER)
    // Suspected spam (contract 4.19): on its own, also while the assistant is off; only from a Link
    // that sends it. Its square is the needs-attention orange of the spam label.
    if (ReceptionistRules.spamSwitchShown(r)) {
        SegGroup(Modifier.padding(top = 20.dp)) {
            row { shape ->
                SegSwitch(
                    title = ReceptionistRules.SPAM_TO_ASSISTANT,
                    checked = r.spamToAssistant == true,
                    onChange = { onChange(ReceptionistPatch(spamToAssistant = it)) },
                    shape = shape,
                    subtitle = ReceptionistRules.SPAM_TO_ASSISTANT_LINE,
                    icon = Icons.Outlined.Report,
                    iconTint = ios.orange,
                    enabled = enabled,
                    pending = sending?.spamToAssistant != null,
                    assistant = true,
                )
            }
        }
        GroupFooter(ReceptionistRules.SPAM_FOOTER)
    }
    val error = state.receptionistError
    if (error != null) {
        ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Error, null, error)
        }
    }
}

/** “Answer after 12 s” over the iOS slider (the board's `.slr`), with 10 s, 15 s and 20 s under it. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun AnswerAfterRow(seconds: Int, enabled: Boolean, on: Boolean, sending: Boolean, shape: Shape, onChange: (ReceptionistPatch) -> Unit) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    val min = ReceptionistRules.MIN_ANSWER_AFTER_S
    val max = ReceptionistRules.MAX_ANSWER_AFTER_S
    var dragged by remember(seconds) { mutableFloatStateOf(seconds.toFloat()) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(cardColor())
            .alpha(if (on) 1f else 0.38f)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ReceptionistRules.ANSWER_AFTER_TITLE, style = IosType.body, color = ios.label)
            Text(
                ReceptionistRules.seconds(dragged.roundToInt()),
                style = IosType.body.copy(fontWeight = FontWeight.SemiBold).tabular(),
                color = ios.label,
                modifier = Modifier.padding(start = 5.dp).weight(1f),
            )
            if (sending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        Slider(
            value = dragged,
            onValueChange = { dragged = it },
            onValueChangeFinished = {
                val s = dragged.roundToInt().coerceIn(min, max)
                if (s != seconds) onChange(ReceptionistPatch(answerAfterS = s))
            },
            valueRange = min.toFloat()..max.toFloat(),
            steps = max - min - 1,
            enabled = enabled,
            thumb = {
                Box(
                    Modifier
                        .size(26.dp)
                        .shadow(3.dp, CircleShape)
                        .background(androidx.compose.ui.graphics.Color.White, CircleShape)
                        .border(0.5.dp, androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.1f), CircleShape),
                )
            },
            track = {
                val fraction = ((dragged - min) / (max - min)).coerceIn(0f, 1f)
                val fill = if (enabled) tint else ios.tertiaryLabel
                val rest = ios.switchOff
                androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                    val r = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
                    drawRoundRect(rest, cornerRadius = r)
                    drawRoundRect(fill, size = androidx.compose.ui.geometry.Size(size.width * fraction, size.height), cornerRadius = r)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = ANSWER_AFTER_SLIDER
                    stateDescription = ReceptionistRules.seconds(dragged.roundToInt())
                },
        )
        Row(Modifier.fillMaxWidth()) {
            Text(ReceptionistRules.seconds(min), style = IosType.caption2, color = ios.secondaryLabel)
            Spacer(Modifier.weight(1f))
            Text(ReceptionistRules.seconds((min + max) / 2), style = IosType.caption2, color = ios.secondaryLabel)
            Spacer(Modifier.weight(1f))
            Text(ReceptionistRules.seconds(max), style = IosType.caption2, color = ios.secondaryLabel)
        }
    }
}

/**
 * The Assistant page (“Settings › Assistant”): the controls, the voice, the messages it took (from
 * the shared recents) and how it works.
 */
@Composable
fun AssistantPage(
    state: SettingsState,
    onChange: (ReceptionistPatch) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Recent calls the assistant took a message on, newest first. */
    messages: List<RecentRow> = emptyList(),
    onMessage: (RecentRow) -> Unit = {},
    /** The assistant's voice, with a sample; nothing when null. */
    voice: (@Composable (Shape) -> Unit)? = null,
) {
    Page(ReceptionistRules.SECTION, onBack, modifier, actions = { AllPhonesPill() }, subtitle = SHARED_CHIP) {
        if (state.shownReceptionist == null) {
            NotOffered(state, "The assistant needs a newer Link server")
        } else {
            ReceptionistSection(state, onChange)
        }
        voice?.let { v ->
            GroupLabel("Voice")
            SegGroup { row(v) }
        }
        if (messages.isNotEmpty()) {
            GroupLabel("Messages it took")
            SegGroup {
                messages.forEach { m ->
                    row { shape ->
                        SegItem(
                            title = recentTitle(m),
                            shape = shape,
                            subtitle = m.assistantReason ?: m.subtitle,
                            onClick = { onMessage(m) },
                            onClickLabel = ReceptionistRules.OPEN_MESSAGE,
                            leading = { PersonAvatar(remember(m.contact, m.title) { if (m.contact) AvatarSpec.of(m.title) else AvatarSpec.NUMBER }) },
                            trailing = { Text(m.dayLabel, style = IosType.footnote, color = LinkTheme.ios.secondaryLabel) },
                        )
                    }
                }
            }
        }
        HowItWorks(ReceptionistRules.HOW)
    }
}

/** “How it works”, folded until tapped. */
@Composable
private fun HowItWorks(text: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    SegGroup(Modifier.padding(top = 16.dp)) {
        row { shape ->
            SegItem(
                title = "How it works",
                shape = shape,
                icon = Icons.Filled.Info,
                onClick = { open = !open },
                onClickLabel = if (open) "Hide" else "Show",
                iconTint = MaterialTheme.colorScheme.primary,
                below = if (open) {
                    {
                        Text(text, style = IosType.subheadline, color = LinkTheme.ios.secondaryLabel, modifier = Modifier.padding(top = 6.dp))
                    }
                } else {
                    null
                },
                trailing = { Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = null, tint = LinkTheme.ios.tertiaryLabel) },
            )
        }
    }
}

/** A shared page whose group Link doesn't send: why, while loading or on an older Link. */
@Composable
internal fun NotOffered(state: SettingsState, older: String) {
    when {
        state.notFound || state.settings != null -> EmptyState(Icons.Filled.Info, older, body = "Update the call service on the server to change it here.")
        state.unreachable -> EmptyState(Icons.Filled.CloudOff, "Can't reach Link", body = "It shows when Link answers. This phone may be away from home without Tailscale.")
        else -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
        }
    }
}

// ---- transcripts -------------------------------------------------------------------------------------

/** The Transcripts switch (contract 4.14), with what it does; nothing when Link sends no group. */
@Composable
fun TranscriptsSection(state: SettingsState, onChange: (TranscriptsPatch) -> Unit) {
    val t = state.shownTranscripts ?: return
    SegGroup {
        row { shape ->
            SegSwitch(
                title = TranscriptRules.SWITCH,
                checked = t.enabled,
                onChange = { onChange(TranscriptsPatch(enabled = it)) },
                shape = shape,
                subtitle = TranscriptRules.switchLine(t),
                icon = Icons.AutoMirrored.Outlined.Notes,
                iconTint = LinkTheme.ios.teal,
                enabled = state.canChangeTranscripts,
                pending = state.sendingTranscripts != null,
            )
        }
    }
    val error = state.transcriptsError
    if (error != null) {
        ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Error, null, error)
        }
    }
    GroupFooter(TranscriptRules.HOW)
}

/** The Transcripts page (“Settings › Transcripts”): the switch, what it does, and recent transcribed calls. */
@Composable
fun TranscriptsPage(
    state: SettingsState,
    onChange: (TranscriptsPatch) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Recent calls with a transcript, newest first. */
    calls: List<RecentRow> = emptyList(),
    onCall: (RecentRow) -> Unit = {},
    /** The Vocabulary row (docs/transcripts.md, “Vocabulary”); null hides it. */
    onVocabulary: (() -> Unit)? = null,
) {
    Page(TranscriptRules.SWITCH, onBack, modifier, actions = { AllPhonesPill() }, subtitle = SHARED_CHIP) {
        if (state.shownTranscripts == null) NotOffered(state, "Transcripts need a newer Link server") else TranscriptsSection(state, onChange)
        if (onVocabulary != null && state.shownTranscripts != null) {
            SegGroup(Modifier.padding(top = 16.dp)) {
                row { shape ->
                    SegItem(
                        title = VocabularyRules.ROW,
                        shape = shape,
                        subtitle = VocabularyRules.ROW_LINE,
                        icon = Icons.Rounded.Spellcheck,
                        iconTint = LinkTheme.ios.teal,
                        onClick = onVocabulary,
                        trailing = { Chevron() },
                    )
                }
            }
        }
        if (calls.isNotEmpty()) {
            GroupLabel("Transcribed calls")
            SegGroup {
                calls.forEach { c ->
                    row { shape ->
                        SegItem(
                            title = recentTitle(c),
                            shape = shape,
                            subtitle = "${c.dayLabel} · ${c.subtitle}",
                            onClick = { onCall(c) },
                            onClickLabel = TranscriptRules.OPEN,
                            leading = { PersonAvatar(remember(c.contact, c.title) { if (c.contact) AvatarSpec.of(c.title) else AvatarSpec.NUMBER }) },
                            trailing = { c.transcript?.let { TranscriptMarkIcon(it) } },
                        )
                    }
                }
            }
        }
    }
}
