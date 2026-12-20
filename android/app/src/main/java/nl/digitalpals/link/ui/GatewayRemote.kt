package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.GatewayTiming
import nl.digitalpals.link.domain.GatewayRemoteRules
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.store.GatewayDiagnosticsState
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Link › Link Gateway's Remote control, Call timing and Gateway logs (contract 4.10). Every word
 * comes from GatewayRemoteRules; these composables only lay it out.
 */

/** A command's icon on its tile. */
fun commandIcon(kind: String): ImageVector = when (kind) {
    GatewayCommand.TEST_CALL -> Icons.Filled.Call
    GatewayCommand.TEST_TEXT -> Icons.Filled.Sms
    GatewayCommand.RESTART -> Icons.Filled.RestartAlt
    GatewayCommand.RECONNECT -> Icons.Filled.CellTower
    GatewayCommand.CHECK_UPDATE -> Icons.Filled.SystemUpdate
    else -> Icons.Filled.BugReport
}

/**
 * Remote control (index.html's `.acts`): a tile per command Link says the Pixel can run now,
 * three to a row, then the last command's state or outcome as a plain line. The tiles wait while
 * a command is open. Nothing on a Link without remote control.
 */
@Composable
fun RemoteControlSection(state: GatewayState, published: String?, onCommand: (String) -> Unit, onViewLogs: () -> Unit) {
    val status = state.status ?: return
    val commands = status.commands ?: return
    val buttons = GatewayRemoteRules.buttons(commands.supported, status.appVersion, published)
    val enabled = state.canCommand
    GroupLabel(GatewayRemoteRules.TITLE)
    if (buttons.isNotEmpty()) {
        RoundActionGrid(
            buttons.map { b ->
                RoundAction(
                    icon = commandIcon(b.kind),
                    label = b.label,
                    onClick = { onCommand(b.kind) },
                    enabled = enabled,
                    busy = state.sendingCommand == b.kind,
                )
            },
        )
    }
    val result = GatewayRemoteRules.result(state.lastCommand)
    val note = GatewayRemoteRules.gridNote(commands.supported, open = state.commandOpen)
    val refusal = state.commandRefusal
    Column(
        Modifier
            .padding(start = Seg.Side + 16.dp, end = Seg.Side + 16.dp, top = 8.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        if (refusal != null) {
            ResultLine(refusal, Tone.WARN, open = false)
        } else if (result != null) {
            ResultLine(result.text, result.tone, result.open)
        }
        if (note != null && refusal == null) {
            Text(note, style = IosType.footnote, color = LinkTheme.ios.secondaryLabel, modifier = Modifier.padding(top = 4.dp))
        }
    }
    if (result?.logs == true && refusal == null) {
        TextButton(onClick = onViewLogs, modifier = Modifier.padding(start = Seg.Side + 4.dp)) { Text(GatewayRemoteRules.VIEW_LOGS, style = IosType.subheadline) }
    }
}

@Composable
private fun ResultLine(text: String, tone: Tone, open: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            open -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            tone == Tone.GOOD -> Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            else -> Icon(Icons.Filled.Warning, contentDescription = null, tint = LinkTheme.ios.orange, modifier = Modifier.size(18.dp))
        }
        Text(text, style = IosType.subheadline, color = LinkTheme.ios.label)
    }
}

/** The confirm sheet before Restart Gateway and Reconnect network. */
@Composable
fun CommandSheet(kind: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val c = GatewayRemoteRules.confirm(kind) ?: return
    ConfirmSheet(c.title, c.body, c.action, onCancel, onConfirm)
}

// ---- Call timing ---------------------------------------------------------------------------------

/** Care › Call timing: the medians in a line; opens the page. */
@Composable
fun CallTimingRow(shape: Shape, timing: GatewayTiming?, onClick: () -> Unit) {
    SegItem(
        GatewayRemoteRules.TIMING_TITLE,
        shape,
        subtitle = GatewayRemoteRules.timingLine(timing),
        icon = Icons.Filled.Speed,
        iconTint = LinkTheme.ios.pink,
        onClick = onClick,
        onClickLabel = "Open Call timing",
        trailing = { Chevron() },
    )
}

/** Link Gateway › Call timing: the medians, then the recent calls through the Pixel. */
@Composable
fun CallTimingPage(state: GatewayDiagnosticsState, nowMs: Long, zone: ZoneId, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    Page(GatewayRemoteRules.TIMING_TITLE, onBack, modifier) {
        val t = state.timing
        when {
            state.timingNotFound -> EmptyState(Icons.Filled.Info, "Call timing needs a newer Link server", body = "Update the call service on the server to see it here.")
            t == null && state.unreachable -> EmptyState(Icons.Filled.CloudOff, "Can't reach Link", body = "It shows when Link answers. This phone may be away from home without Tailscale.")
            t == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            t.calls.isEmpty() -> EmptyState(Icons.Filled.Speed, GatewayRemoteRules.TIMING_NONE, body = "Each call through the Pixel shows here with how fast it rang and connected.")
            else -> {
                val m = GatewayRemoteRules.medians(t)
                Row(Modifier.padding(horizontal = Seg.Side).fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    WidgetCard("Two-way audio", m.audio, Modifier.weight(1f).fillMaxHeight(), note = "Median")
                    WidgetCard("Jitter", m.jitter, Modifier.weight(1f).fillMaxHeight(), note = "Median")
                }
                GroupLabel("Recent calls", aside = "${t.calls.size}")
                SegGroup {
                    GatewayRemoteRules.callRows(t, Instant.ofEpochMilli(nowMs), zone).forEach { c ->
                        row { shape ->
                            SegItem(
                                title = c.title,
                                shape = shape,
                                subtitle = c.line,
                                icon = if (c.inbound) Icons.AutoMirrored.Filled.CallReceived else Icons.AutoMirrored.Filled.CallMade,
                                iconTint = MaterialTheme.colorScheme.primary,
                                subtitleColor = if (c.gapsWarn) LinkTheme.ios.orange else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Footnote(GatewayRemoteRules.TIMING_HOW)
            }
        }
    }
}

// ---- Gateway logs --------------------------------------------------------------------------------

/** Link Gateway › Gateway logs: the Pixel's last upload after Send logs, line by line. */
@Composable
fun GatewayLogsPage(state: GatewayDiagnosticsState, nowMs: Long, zone: ZoneId, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    Page(GatewayRemoteRules.LOGS_TITLE, onBack, modifier) {
        val logs = state.logs
        when {
            state.noLogs -> EmptyState(Icons.Filled.BugReport, GatewayRemoteRules.LOGS_NONE, body = GatewayRemoteRules.LOGS_NONE_BODY)
            logs == null && state.unreachable -> EmptyState(Icons.Filled.CloudOff, "Can't reach Link", body = "It shows when Link answers. This phone may be away from home without Tailscale.")
            logs == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            else -> {
                Text(
                    GatewayRemoteRules.logsHead(logs, Instant.ofEpochMilli(nowMs), zone),
                    style = IosType.footnote,
                    color = LinkTheme.ios.secondaryLabel,
                    modifier = Modifier.padding(start = Seg.Side + 16.dp, end = Seg.Side + 16.dp, top = 4.dp, bottom = 8.dp),
                )
                val mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
                SelectionContainer {
                    Column(
                        Modifier
                            .padding(horizontal = Seg.Side)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Kit.GroupCorner))
                            .background(cardColor())
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        logs.lines.forEach { line ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(GatewayRemoteRules.lineTime(line.at, zone), style = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(line.text, style = mono, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}
