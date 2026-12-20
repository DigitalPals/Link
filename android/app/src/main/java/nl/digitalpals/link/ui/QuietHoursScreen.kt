package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.store.SettingsController
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/** Which time the picker sets. */
enum class QuietTime(val title: String) {
    FROM("From"),
    UNTIL("Until"),
}

/** The Quiet hours screen with the controller. */
@Composable
fun QuietHoursRoute(
    controller: SettingsController,
    onBack: (() -> Unit)?,
    onPickTime: (QuietTime) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    QuietHoursScreen(
        state = state,
        onBack = onBack,
        onMode = { controller.change(QuietHoursPatch(mode = it)) },
        onPickTime = onPickTime,
        modifier = modifier,
        onFavouritesRing = { controller.changeAi(AiSettingsPatch(favouritesBreakQuiet = it)) },
        onAssistantAnswers = { controller.changeReceptionist(ReceptionistPatch(duringQuietHours = it)) },
    )
}

/**
 * Settings › Quiet hours (docs/server-settings.md, section A; docs/design/unified-settings): a
 * skyline card with whether they apply now, Off, On or Scheduled for every phone, the hours
 * for Scheduled, and who still gets through: favourites ([onFavouritesRing], Link AI's
 * `favourites_break_quiet`) and the assistant ([onAssistantAnswers], the receptionist's
 * `during_quiet_hours`). An exception's switch shows only with its callback and while Link
 * sends its group. Each change sends only what changed; its controls rest while it is on its way.
 */
@Composable
fun QuietHoursScreen(
    state: SettingsState,
    onBack: (() -> Unit)?,
    onMode: (String) -> Unit,
    onPickTime: (QuietTime) -> Unit,
    modifier: Modifier = Modifier,
    onFavouritesRing: ((Boolean) -> Unit)? = null,
    onAssistantAnswers: ((Boolean) -> Unit)? = null,
) {
    val q = state.shown
    Page(
        QuietHoursRules.TITLE,
        onBack,
        modifier,
        subtitle = if (q != null) SHARED_CHIP else null,
        actions = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.sending != null) {
                    CircularProgressIndicator(
                        Modifier
                            .padding(end = 12.dp)
                            .size(20.dp)
                            .semantics { contentDescription = "Saving" },
                        strokeWidth = 2.dp,
                    )
                }
                AllPhonesPill()
            }
        },
    ) {
        when {
            q == null && state.notFound -> EmptyState(
                Icons.Filled.Info,
                "Quiet hours need a newer Link server",
                body = "Update the call service on the server to use them.",
            )
            q == null && (state.unreachable || state.paused) -> EmptyState(
                if (state.paused) Icons.Filled.PauseCircle else Icons.Filled.CloudOff,
                if (state.paused) "This phone is paused" else "Can't reach Link",
                body = if (state.paused) "Quiet hours show again when the server turns this phone back on." else "Quiet hours show when Link answers.",
            )
            q == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            else -> Loaded(state, q, onMode, onPickTime, onFavouritesRing, onAssistantAnswers)
        }
    }
}

@Composable
private fun Loaded(
    state: SettingsState,
    q: QuietHours,
    onMode: (String) -> Unit,
    onPickTime: (QuietTime) -> Unit,
    onFavouritesRing: ((Boolean) -> Unit)?,
    onAssistantAnswers: ((Boolean) -> Unit)?,
) {
    val card = Modifier.padding(start = Seg.Side, end = Seg.Side, top = 4.dp, bottom = 4.dp)
    // Link's own reading, never the change on its way; it stays while one is, so the rows don't move.
    val linkSays = state.settings?.quietHours ?: q
    val zone = QuietHoursRules.zone(state.settings?.timeZone)
    QuietSkylineCard(
        label = QuietHoursWords.label(linkSays),
        status = QuietHoursRules.statusLine(linkSays, zone),
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
    )
    when {
        state.error != null -> ToneCard(CardTone.ERROR, card) { BannerText(Icons.Filled.Error, null, state.error) }
        state.paused -> ToneCard(CardTone.WARN, card) { BannerText(Icons.Filled.PauseCircle, null, QuietHoursRules.PAUSED) }
        state.unreachable -> ToneCard(CardTone.WARN, card) {
            BannerText(Icons.Filled.Warning, "Not current", "Can't reach Link. This is what it said last.")
        }
    }
    val enabled = state.canChange
    ModeSegments(q.mode, enabled, onMode, Modifier.padding(horizontal = Seg.Side).padding(top = 10.dp))
    if (q.mode == QuietHours.SCHEDULED) {
        GroupLabel(QuietHoursWords.SCHEDULE, aside = QuietHoursWords.zoneNote(zone))
        SegGroup {
            row { shape -> TimeRow(QuietTime.FROM, q.from, enabled, shape) { onPickTime(QuietTime.FROM) } }
            row { shape -> TimeRow(QuietTime.UNTIL, q.until, enabled, shape) { onPickTime(QuietTime.UNTIL) } }
        }
    }
    if (q.mode == QuietHours.OFF) {
        GroupFooter(QuietHoursRules.FOOTNOTE, Modifier.padding(top = 4.dp))
        return
    }
    // Who still gets through: each from its own group, sent with its own change.
    val ai = if (onFavouritesRing != null) state.shownAi else null
    val r = if (onAssistantAnswers != null) state.shownReceptionist else null
    // The assistant's switch only while it answers calls at all (Settings › Assistant).
    val assistantShown = r != null && r.enabled
    if (ai == null && !assistantShown) {
        GroupFooter(QuietHoursRules.FOOTNOTE, Modifier.padding(top = 4.dp))
        return
    }
    GroupLabel(QuietHoursWords.DURING)
    SegGroup {
        if (ai != null && onFavouritesRing != null) {
            row { shape ->
                SegSwitch(
                    title = QuietHoursWords.LET_FAVOURITES,
                    checked = ai.favouritesBreakQuiet,
                    onChange = onFavouritesRing,
                    shape = shape,
                    icon = Icons.Filled.Star,
                    iconTint = LinkTheme.ios.yellow,
                    enabled = state.canChangeAi,
                    pending = state.sendingAi?.favouritesBreakQuiet != null,
                )
            }
        }
        if (r != null && assistantShown && onAssistantAnswers != null) {
            row { shape ->
                SegSwitch(
                    title = QuietHoursWords.LET_ASSISTANT,
                    checked = r.duringQuietHours,
                    onChange = onAssistantAnswers,
                    shape = shape,
                    icon = Icons.Outlined.SupportAgent,
                    iconTint = LinkTheme.ios.purple,
                    enabled = state.canChangeReceptionist,
                    pending = state.sendingReceptionist?.duringQuietHours != null,
                    assistant = true,
                )
            }
        }
    }
    GroupFooter(
        QuietHoursWords.during(
            favourites = ai?.favouritesBreakQuiet == true,
            assistant = assistantShown && r?.duringQuietHours == true,
        ),
    )
    listOfNotNull(
        state.aiError.takeIf { ai != null },
        state.receptionistError.takeIf { assistantShown },
    ).distinct().forEach { error ->
        ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Error, null, error)
        }
    }
}

/**
 * Off, On and Scheduled as the design's segmented control: a grey capsule with the chosen one
 * on a white thumb. Each segment is a radio button at least 48 dp tall, resting while a change
 * is on its way.
 */
@Composable
private fun ModeSegments(mode: String, enabled: Boolean, onMode: (String) -> Unit, modifier: Modifier = Modifier) {
    val ios = LinkTheme.ios
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .background(ios.fill)
            .selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        QuietHours.MODES.forEachIndexed { i, m ->
            val on = mode == m
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .selectable(selected = on, enabled = enabled, role = Role.RadioButton, onClick = { if (!on) onMode(m) })
                    .padding(start = if (i == 0) 3.dp else 1.5.dp, end = if (i == QuietHours.MODES.lastIndex) 3.dp else 1.5.dp, top = 3.dp, bottom = 3.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .then(if (on) Modifier.shadow(3.dp, RoundedCornerShape(10.dp), spotColor = Color.Black.copy(alpha = 0.2f)) else Modifier)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) (if (ios.dark) Color(0xFF636366) else Color.White) else Color.Transparent),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        QuietHoursRules.modeLabel(m),
                        style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = if (enabled || on) ios.label else ios.secondaryLabel,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** From or Until, under Scheduled: the time in blue at the end, tapped to change it. */
@Composable
private fun TimeRow(which: QuietTime, time: String, enabled: Boolean, shape: Shape, onClick: () -> Unit) {
    SegItem(
        title = which.title,
        shape = shape,
        modifier = Modifier
            .clip(shape)
            .clickable(enabled = enabled, onClickLabel = "Change ${which.title.lowercase()}", role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { stateDescription = time },
        trailing = {
            Text(
                time,
                style = IosType.body.tabular(),
                color = if (enabled) MaterialTheme.colorScheme.primary else LinkTheme.ios.secondaryLabel,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(LinkTheme.ios.fill)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        },
    )
}

/**
 * The keypad's mark while quiet hours apply, next to the line chip and in its style, so a
 * forgotten “On” shows outside the Link tab. Tapping it opens Quiet hours.
 */
@Composable
fun QuietHoursChip(onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier
            .heightIn(min = 32.dp)
            .border(1.dp, colors.outlineVariant, shape)
            .then(
                if (onClick != null) {
                    Modifier
                        .clip(shape)
                        .clickable(onClickLabel = "Open quiet hours", role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .semantics(mergeDescendants = true) { contentDescription = "Quiet hours on: your phones won't ring" }
            .padding(start = 8.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Filled.DoNotDisturbOn, contentDescription = null, tint = LinkTheme.colors.onWarnContainer, modifier = Modifier.size(16.dp))
        Text(QuietHoursRules.TITLE, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    }
}

/** A 24-hour time picker for From or Until (drawn inside an OverlayHost); Set hands back `HH:MM`. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuietTimeDialog(which: QuietTime, time: String, onCancel: () -> Unit, onSet: (String) -> Unit) {
    val (hour, minute) = QuietHoursRules.parts(time) ?: (if (which == QuietTime.FROM) 22 to 0 else 7 to 0)
    val picker = rememberTimePickerState(initialHour = hour, initialMinute = minute, is24Hour = true)
    LinkDialog(
        title = which.title,
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Set", { onSet(QuietHoursRules.time(picker.hour, picker.minute)) }, emphasized = true)
        },
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            TimePicker(state = picker)
        }
    }
}
