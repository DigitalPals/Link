package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.RemoveCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.LocalTime
import java.time.ZonedDateTime
import nl.digitalpals.link.api.AiRule
import nl.digitalpals.link.api.AiSettings
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.domain.AiRules
import nl.digitalpals.link.domain.AppointmentRules
import nl.digitalpals.link.domain.CallbackRules
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.SummaryActionRules
import nl.digitalpals.link.store.AiStatusState
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/*
 * Link AI (docs/android-app.md, “Link AI”): the page with this month's OpenAI use and its
 * warnings, who gets the assistant, the known numbers, how long notes are kept and the budget;
 * and the summary's confirmations (call back, a reminder, a calendar event).
 */

/**
 * Settings › Link AI. [onRetention] asks first when the change shortens the time notes are kept
 * (HomeRoute shows [RetentionDialog]); every other change goes at once.
 */
@Composable
fun AiPage(
    state: SettingsState,
    status: AiStatusState,
    onChange: (AiSettingsPatch) -> Unit,
    onRetention: (Int) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val ai = state.shownAi
    Page(AiRules.PAGE, onBack, modifier, actions = { AllPhonesPill() }, subtitle = SHARED_CHIP) {
        AiStatusCard(status, ai)
        if (ai == null) {
            NotOffered(state, AiRules.NOT_OFFERED)
            return@Page
        }
        val enabled = state.canChangeAi
        val sending = state.sendingAi
        GroupLabel(AiRules.WHO)
        SegGroup {
            row { shape -> RuleRow(AiRules.FAVOURITES, Icons.Outlined.Star, LinkTheme.ios.yellow, ai.favouritesRule, enabled, sending?.favouritesRule != null, shape) { onChange(AiSettingsPatch(favouritesRule = it)) } }
            row { shape -> RuleRow(AiRules.KNOWN, Icons.Outlined.Contacts, MaterialTheme.colorScheme.primary, ai.knownRule, enabled, sending?.knownRule != null, shape) { onChange(AiSettingsPatch(knownRule = it)) } }
            row { shape -> RuleRow(AiRules.UNKNOWN, Icons.Outlined.PersonOutline, LinkTheme.ios.gray, ai.unknownRule, enabled, sending?.unknownRule != null, shape) { onChange(AiSettingsPatch(unknownRule = it)) } }
            row { shape ->
                SegSwitch(
                    title = AiRules.BREAK_QUIET,
                    checked = ai.favouritesBreakQuiet,
                    onChange = { onChange(AiSettingsPatch(favouritesBreakQuiet = it)) },
                    shape = shape,
                    subtitle = AiRules.breakQuietLine(ai.favouritesBreakQuiet),
                    icon = Icons.Outlined.Bedtime,
                    iconTint = LinkTheme.ios.indigo,
                    enabled = enabled,
                    pending = sending?.favouritesBreakQuiet != null,
                )
            }
        }
        GroupFooter(AiRules.WHO_FOOTER)
        AiError(state.aiError)
        KnownNumbers(ai, enabled, sending?.knownNumbers != null, onChange)
        GroupLabel(AiRules.RETENTION)
        SegGroup {
            row { shape ->
                Column(Modifier.fillMaxWidth().clip(shape).background(cardColor()).padding(12.dp)) {
                    SegmentedControl(
                        segments = AiRules.RETENTION_DAYS.map { Segment(AiRules.retentionLabel(it)) },
                        selected = AiRules.RETENTION_DAYS.indexOf(ai.retentionDays),
                        onSelect = { i -> if (enabled) onRetention(AiRules.RETENTION_DAYS[i]) },
                        modifier = Modifier.semantics { contentDescription = AiRules.RETENTION },
                    )
                }
            }
        }
        GroupFooter(AiRules.RETENTION_FOOTER)
        Budget(ai, enabled, sending, onChange)
    }
}

/**
 * This month: the estimate and the minutes, then each warning; nothing from an older Link.
 * Without a rate only the minutes: “Cost unknown”, no amount and no budget warning.
 */
@Composable
private fun AiStatusCard(status: AiStatusState, ai: AiSettings?) {
    val s = status.status
    val ios = LinkTheme.ios
    if (status.notFound) {
        GroupFooter(AiRules.STATUS_NOT_OFFERED, Modifier.padding(top = 4.dp))
        return
    }
    if (s == null) {
        if (status.unreachable) GroupFooter("Can't reach Link: this month's use shows when it answers.", Modifier.padding(top = 4.dp))
        return
    }
    GroupLabel(AiRules.STATUS, aside = AiRules.monthLabel(s.month))
    SegGroup {
        row { shape ->
            SegItem(
                AiRules.COST,
                shape,
                subtitle = AiRules.usageLine(s, ai),
                icon = Icons.Outlined.Payments,
                iconTint = when {
                    AiRules.budgetAlert(s, ai) -> ios.orange
                    AiRules.unpriced(ai) -> ios.gray
                    else -> ios.green
                },
                trailing = AiRules.costText(s, ai)?.let { cost ->
                    @Composable { Text(cost, style = IosType.body.copy(fontWeight = FontWeight.SemiBold).tabular(), color = ios.label) }
                },
            )
        }
    }
    AiRules.warnings(s, ai).forEach { text ->
        ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Warning, null, text)
        }
    }
}

/** A rule's row: its name and what the choice does, then Usual, Ring and Assistant. */
@Composable
private fun RuleRow(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: androidx.compose.ui.graphics.Color,
    rule: String,
    enabled: Boolean,
    pending: Boolean,
    shape: Shape,
    onPick: (String) -> Unit,
) {
    // The choice spans the row's whole width under it, so “Assistant” fits on the cover screen.
    Column(Modifier.fillMaxWidth().clip(shape).background(cardColor())) {
        SegItem(
            title,
            shape,
            subtitle = AiRules.ruleLine(rule),
            icon = icon,
            iconTint = tint,
            trailing = if (pending) ({ CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }) else null,
        )
        SegmentedControl(
            segments = AiRule.ALL.map { Segment(AiRules.ruleLabel(it)) },
            selected = AiRule.ALL.indexOf(rule),
            onSelect = { i -> if (enabled && AiRule.ALL[i] != rule) onPick(AiRule.ALL[i]) },
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp).semantics { contentDescription = title },
        )
    }
}

/** The numbers the owner added, each with Remove, and a field to add one. */
@Composable
private fun KnownNumbers(ai: AiSettings, enabled: Boolean, sending: Boolean, onChange: (AiSettingsPatch) -> Unit) {
    val ios = LinkTheme.ios
    var typed by rememberSaveable { mutableStateOf("") }
    var why by remember { mutableStateOf<String?>(null) }
    fun add() {
        when (val r = AiRules.add(ai.knownNumbers, typed)) {
            is AiRules.Add.Ok -> {
                onChange(AiSettingsPatch(knownNumbers = r.numbers))
                typed = ""
                why = null
            }
            is AiRules.Add.Refused -> why = r.why
        }
    }
    GroupLabel(AiRules.KNOWN, aside = AiRules.knownLine(ai.knownNumbers.size))
    SegGroup {
        ai.knownNumbers.forEach { n ->
            row { shape ->
                SegItem(
                    PhoneFormat.display(n),
                    shape,
                    trailing = {
                        IconButton(onClick = { onChange(AiSettingsPatch(knownNumbers = AiRules.remove(ai.knownNumbers, n))) }, enabled = enabled) {
                            Icon(Icons.Rounded.RemoveCircle, contentDescription = "Remove ${PhoneFormat.display(n)}", tint = if (enabled) ios.red else ios.tertiaryLabel)
                        }
                    },
                )
            }
        }
        row { shape ->
            Row(
                Modifier.fillMaxWidth().clip(shape).background(cardColor()).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = typed,
                    onValueChange = {
                        typed = it
                        why = null
                    },
                    label = { Text(AiRules.ADD_FIELD) },
                    singleLine = true,
                    enabled = enabled,
                    isError = why != null,
                    supportingText = why?.let { w -> { Text(w) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                    modifier = Modifier.weight(1f),
                )
                if (sending) {
                    CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp), strokeWidth = 2.dp)
                } else {
                    IconButton(onClick = ::add, enabled = enabled && typed.isNotBlank()) {
                        Icon(Icons.Rounded.Add, contentDescription = AiRules.ADD_NUMBER, tint = if (enabled && typed.isNotBlank()) MaterialTheme.colorScheme.primary else ios.tertiaryLabel)
                    }
                }
            }
        }
    }
    GroupFooter(AiRules.KNOWN_FOOTER)
}

/**
 * The monthly budget and the blended rate, both typed in US dollars (a month, a minute), each
 * saved on its own as whole cents. A budget without a rate can't be tracked: the page warns, and
 * so does the budget's field while a positive amount is typed.
 */
@Composable
private fun Budget(ai: AiSettings, enabled: Boolean, sending: AiSettingsPatch?, onChange: (AiSettingsPatch) -> Unit) {
    GroupLabel(AiRules.COST)
    SegGroup {
        row { shape ->
            AmountRow(
                AiRules.BUDGET, AiRules.budgetLine(ai.budgetCents), AiRules.BUDGET_FIELD, ai.budgetCents, AiRules.MAX_BUDGET_CENTS, enabled, sending?.budgetCents != null, shape,
                hint = { typed -> AiRules.NO_RATE.takeIf { AiRules.budgetWithoutRate(typed, ai.rateCentsPerMinute) } },
            ) {
                onChange(AiSettingsPatch(budgetCents = it))
            }
        }
        row { shape ->
            AmountRow(AiRules.RATE, AiRules.rateLine(ai.rateCentsPerMinute), AiRules.RATE_FIELD, ai.rateCentsPerMinute, AiRules.MAX_RATE_CENTS, enabled, sending?.rateCentsPerMinute != null, shape) {
                onChange(AiSettingsPatch(rateCentsPerMinute = it))
            }
        }
    }
    if (AiRules.budgetWithoutRate(ai.budgetCents, ai.rateCentsPerMinute)) {
        ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Warning, null, AiRules.NO_RATE)
        }
    }
    GroupFooter(AiRules.COST_FOOTER)
}

@Composable
private fun AmountRow(
    title: String,
    line: String,
    field: String,
    cents: Long,
    max: Long,
    enabled: Boolean,
    pending: Boolean,
    shape: Shape,
    /** A warning for a valid typed amount, under the field. */
    hint: (Long) -> String? = { null },
    onSave: (Long) -> Unit,
) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    var text by rememberSaveable(title, cents) { mutableStateOf(AiRules.amountText(cents)) }
    val parsed = AiRules.parseUsd(text, max)
    val problem = AiRules.amountProblem(text, max)
    val note = problem ?: parsed?.let(hint)
    SegItem(
        title,
        shape,
        subtitle = line,
        onClick = if (enabled) ({ open = !open }) else null,
        onClickLabel = if (open) "Close" else "Change",
        trailing = {
            if (pending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Chevron()
        },
        below = if (!open) {
            null
        } else {
            {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(field) },
                        prefix = { Text("$") },
                        singleLine = true,
                        isError = parsed == null,
                        supportingText = note?.let { n ->
                            {
                                Text(
                                    n,
                                    color = if (problem != null) MaterialTheme.colorScheme.error else LinkTheme.colors.onWarnContainer,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (parsed != null) {
                                open = false
                                if (parsed != cents) onSave(parsed)
                            }
                        }),
                        modifier = Modifier.weight(1f),
                    )
                    // Off, to the eye and to TalkBack, while the amount isn't one.
                    TintLink(AiRules.SAVE, {
                        if (parsed != null) {
                            open = false
                            if (parsed != cents) onSave(parsed)
                        }
                    }, Modifier.padding(start = 8.dp), enabled = parsed != null)
                }
            }
        },
    )
}

@Composable
private fun AiError(error: String?) {
    if (error == null) return
    ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
        BannerText(Icons.Filled.Error, null, error)
    }
}

/** Shortening how long notes are kept deletes older ones on both phones: asked first. */
@Composable
fun RetentionDialog(days: Int, onCancel: () -> Unit, onConfirm: () -> Unit) {
    LinkDialog(
        title = AiRules.shortenTitle(days),
        actions = {
            AlertButton(AiRules.CANCEL, onCancel)
            AlertButton(AiRules.SHORTEN_CONFIRM, onConfirm, destructive = true, emphasized = true)
        },
    ) {
        Text(AiRules.shortenBody(days))
    }
}

// ---- the summary's actions ----------------------------------------------------------------------

/** The summary card's actions: Call back (when the number is known), Reminder and Calendar. */
@Composable
fun SummaryActions(canCallBack: Boolean, onCallBack: () -> Unit, onReminder: () -> Unit, onEvent: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canCallBack) PillButton(SummaryActionRules.CALL_BACK, onCallBack, icon = Icons.Rounded.Call, small = true)
        PillButton(SummaryActionRules.REMINDER, onReminder, icon = Icons.Rounded.Alarm, small = true)
        PillButton(SummaryActionRules.EVENT, onEvent, icon = Icons.Rounded.Event, small = true)
    }
}

/**
 * Call back through Link: the call's one suggestion ([CallbackRules]), its number and where it
 * came from, then Call; nothing is dialled before the tap. [name] is the contact whose number it
 * is, from this phone's contacts; never the caller's when the message gave another number.
 */
@Composable
fun CallBackDialog(callBack: CallbackRules.Callback, name: String?, onCancel: () -> Unit, onCall: () -> Unit) {
    val display = PhoneFormat.display(callBack.number)
    LinkDialog(
        title = CallbackRules.title(name, display),
        actions = {
            AlertButton(SummaryActionRules.CANCEL, onCancel)
            AlertButton(SummaryActionRules.CALL, onCall, emphasized = true)
        },
    ) {
        Text(CallbackRules.body(display, callBack.source))
    }
}

/**
 * A reminder or calendar event, as proposed and for the owner to change: the title, the day (‹ ›),
 * the time, an event's length, and whether the summary goes into the notes (off). Choose app
 * hands it to the calendar app the owner picks, which shows it once more before saving. Once the owner
 * changes the day or the time, what the summary said about them no longer applies and its line
 * goes, as on the iPhone.
 */
@Composable
fun SummaryActionDialog(
    draft: SummaryActionRules.Draft,
    now: ZonedDateTime,
    error: String?,
    onCancel: () -> Unit,
    onConfirm: (SummaryActionRules.Draft) -> Unit,
) {
    val ios = LinkTheme.ios
    var title by remember(draft) { mutableStateOf(draft.title) }
    var date by remember(draft) { mutableStateOf(draft.date) }
    var timeText by remember(draft) { mutableStateOf(SummaryActionRules.timeLabel(draft.time)) }
    var minutes by remember(draft) { mutableStateOf(draft.minutes) }
    var include by remember(draft) { mutableStateOf(draft.includeSummary) }
    var changed by remember(draft) { mutableStateOf(false) }
    val time = runCatching { LocalTime.parse(timeText.trim()) }.getOrNull()
    val current = time?.let { draft.copy(title = title.trim(), date = date, time = it, minutes = minutes, includeSummary = include) }
    val check = current?.let { SummaryActionRules.check(it, now) }
    val why = when {
        time == null -> "Type the time as 09:30."
        check is SummaryActionRules.Check.Bad -> check.why
        else -> null
    }
    LinkDialog(
        title = if (draft.kind == SummaryActionRules.Kind.REMINDER) SummaryActionRules.REMINDER_TITLE else SummaryActionRules.EVENT_TITLE,
        centered = false,
        actions = {
            AlertButton(SummaryActionRules.CANCEL, onCancel)
            AlertButton(SummaryActionRules.NEXT, { if (current != null && why == null) onConfirm(current) }, enabled = why == null, emphasized = true)
        },
    ) {
        if (!changed) FoundLine(draft)
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text(SummaryActionRules.TITLE_FIELD) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(SummaryActionRules.DATE_FIELD, style = IosType.body, color = ios.label, modifier = Modifier.weight(1f))
            IconButton(onClick = {
                date = date.minusDays(1)
                changed = true
            }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Day before") }
            Text(SummaryActionRules.dateLabel(date), style = IosType.body.tabular(), color = ios.label)
            IconButton(onClick = {
                date = date.plusDays(1)
                changed = true
            }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "Day after") }
        }
        OutlinedTextField(
            value = timeText,
            onValueChange = {
                if (it != timeText) changed = true
                timeText = it
            },
            label = { Text(SummaryActionRules.TIME_FIELD) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        if (draft.kind == SummaryActionRules.Kind.EVENT) {
            Text(SummaryActionRules.LENGTH_FIELD, style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            SegmentedControl(
                segments = SummaryActionRules.LENGTHS.map { Segment(SummaryActionRules.lengthLabel(it)) },
                selected = SummaryActionRules.LENGTHS.indexOf(minutes),
                onSelect = { minutes = SummaryActionRules.LENGTHS[it] },
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .clip(RoundedCornerShape(12.dp))
                .toggleable(value = include, role = Role.Switch, onValueChange = { include = it })
                .heightIn(min = 48.dp)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(SummaryActionRules.INCLUDE_SUMMARY, style = IosType.body, color = ios.label)
                Text(if (include) SummaryActionRules.INCLUDE_SUMMARY_ON else SummaryActionRules.INCLUDE_SUMMARY_LINE, style = IosType.footnote, color = ios.secondaryLabel)
            }
            LinkSwitch(include)
        }
        Text(SummaryActionRules.SYNC_NOTE, style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 4.dp))
        val shown = error ?: why
        if (shown != null) {
            Text(shown, style = IosType.footnote, color = ios.red, modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/**
 * What the summary found about an appointment, over the fields: the day and time it filled in
 * (to check), or in orange what it couldn't fill in and why. Nothing when it found nothing.
 */
@Composable
private fun FoundLine(draft: SummaryActionRules.Draft) {
    val ios = LinkTheme.ios
    val (text, warn) = when (val f = draft.found) {
        AppointmentRules.Found.None -> return
        is AppointmentRules.Found.Sure -> SummaryActionRules.fromSummary(draft) to false
        is AppointmentRules.Found.Unsure -> f.doubt.text to true
    }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            if (warn) Icons.Filled.Warning else Icons.Rounded.Event,
            contentDescription = null,
            tint = if (warn) LinkTheme.colors.onWarnContainer else MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 1.dp).size(18.dp),
        )
        Text(text, style = IosType.footnote, color = if (warn) ios.label else ios.secondaryLabel)
    }
}

/** What the summary's dialog asks: a call back through Link, or a reminder or event to hand on. */
sealed interface SummaryAsk {
    /** [name]: the contact whose number [callBack] is, if any. */
    data class CallBack(val callBack: CallbackRules.Callback, val name: String?) : SummaryAsk

    data class Plan(val draft: SummaryActionRules.Draft, val error: String? = null) : SummaryAsk
}
