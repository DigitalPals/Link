package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PhoneMissed
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhoneDisabled
import androidx.compose.material.icons.filled.PhoneIphone
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.SmsFailed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.domain.ActivityRules
import nl.digitalpals.link.domain.ServerPageRules
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.store.ActivityState
import nl.digitalpals.link.store.RestartUi
import nl.digitalpals.link.store.ServerPageState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Link › Server's own pages (contract 4.17): the activity log (the Link tab's Activity and the
 * Event log), App releases, Backups and the Maintenance card. Every word comes from
 * ActivityRules and ServerPageRules; these composables only lay it out.
 */

// ---- activity ------------------------------------------------------------------------------------

/** An activity row's icon. */
fun ActivityRules.Icon.vector(): ImageVector = when (this) {
    ActivityRules.Icon.QUIET_HOURS -> Icons.Outlined.Bedtime
    ActivityRules.Icon.BATTERY -> Icons.Filled.BatteryChargingFull
    ActivityRules.Icon.TRANSCRIPTS -> Icons.AutoMirrored.Outlined.Notes
    ActivityRules.Icon.ASSISTANT -> Icons.Outlined.SupportAgent
    ActivityRules.Icon.PIXEL -> Icons.Filled.Smartphone
    ActivityRules.Icon.CALLS -> Icons.Filled.Call
    ActivityRules.Icon.MISSED_CALL -> Icons.AutoMirrored.Filled.PhoneMissed
    ActivityRules.Icon.TEXTS -> Icons.Filled.Sms
    ActivityRules.Icon.UPDATE -> Icons.Filled.SystemUpdate
    ActivityRules.Icon.LINE -> Icons.Filled.PhoneDisabled
    ActivityRules.Icon.SIGNAL -> Icons.Filled.SignalCellularAlt
    ActivityRules.Icon.TEXTS_LINE -> Icons.Filled.SmsFailed
    ActivityRules.Icon.PHONE -> Icons.Filled.Devices
    ActivityRules.Icon.SERVER -> Icons.Filled.Dns
    ActivityRules.Icon.RESTART -> Icons.Filled.RestartAlt
    ActivityRules.Icon.BACKUP -> Icons.Filled.Backup
    ActivityRules.Icon.REMOTE -> Icons.Filled.SettingsRemote
    ActivityRules.Icon.OTHER -> Icons.Filled.Info
}

/** An event's square: its tone's colour (the tint when fine, orange, red), grey for a plain event. */
@Composable
private fun rowSquare(tone: Tone): Color = if (tone == Tone.NONE) LinkTheme.ios.gray else toneTint(tone)

/** One event (the Event log's row): its icon in a coloured square, the sentence and when. */
@Composable
fun ActivityRowItem(row: ActivityRules.Row, shape: Shape) {
    SegItem(
        title = row.text,
        shape = shape,
        subtitle = row.time,
        modifier = Modifier.semantics(mergeDescendants = true) {},
        leading = { IconSquare(row.icon.vector(), container = rowSquare(row.tone)) },
    )
}

/**
 * The Link tab's “Activity” row: the newest event and when (“Quiet hours changed on the iPhone ·
 * 20:12”), or what the log keeps before any event. Null hides it: an older Link without the log.
 */
fun activitySetup(rows: List<ActivityRules.Row>, notFound: Boolean): SetupUi? {
    if (notFound) return null
    val latest = rows.firstOrNull() ?: return SetupUi(ActivityRules.ROW_LINE)
    return SetupUi("${latest.text} · ${latest.time}")
}

/** Link server › Event log: every event Link kept, newest first, older ones on Show older. */
@Composable
fun EventLogPage(state: ActivityState, rows: List<ActivityRules.Row>, onBack: (() -> Unit)?, onMore: () -> Unit, modifier: Modifier = Modifier) {
    Page(ActivityRules.TITLE, onBack, modifier) {
        when {
            state.notFound -> EmptyState(Icons.Filled.Info, ActivityRules.NEEDS_NEWER, body = NEWER_BODY)
            !state.loaded && (state.unreachable || state.paused) -> CantReach(state.paused)
            !state.loaded -> Loading()
            rows.isEmpty() -> EmptyState(Icons.AutoMirrored.Filled.ReceiptLong, ActivityRules.EMPTY, body = ActivityRules.EMPTY_BODY)
            else -> {
                if (state.unreachable) StaleCard()
                SegGroup(Modifier.padding(top = 4.dp)) {
                    rows.forEach { r -> row { shape -> ActivityRowItem(r, shape) } }
                }
                if (state.more) {
                    Box(Modifier.fillMaxWidth().padding(top = 12.dp), contentAlignment = Alignment.Center) {
                        if (state.loadingMore) {
                            CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Loading older events" }, strokeWidth = 2.dp)
                        } else {
                            TextButton(onClick = onMore) { Text(ActivityRules.OLDER) }
                        }
                    }
                }
            }
        }
    }
}

// ---- the Server page's rows ----------------------------------------------------------------------

/** Link server › Manage › App releases. */
@Composable
fun AppReleasesRow(shape: Shape, line: String, waiting: Boolean, onClick: () -> Unit) {
    SegItem(
        "App releases",
        shape,
        subtitle = line,
        subtitleColor = if (waiting) LinkTheme.ios.orange else MaterialTheme.colorScheme.onSurfaceVariant,
        icon = Icons.Filled.SystemUpdate,
        iconTint = MaterialTheme.colorScheme.primary,
        onClick = onClick,
        onClickLabel = "Open App releases",
        trailing = { Chevron() },
    )
}

/** Link server › Manage › Backups. */
@Composable
fun BackupsRow(shape: Shape, line: String, tone: Tone, onClick: () -> Unit) {
    SegItem(
        ServerPageRules.BACKUPS_TITLE,
        shape,
        subtitle = line,
        subtitleColor = if (tone == Tone.WARN) LinkTheme.ios.orange else MaterialTheme.colorScheme.onSurfaceVariant,
        icon = Icons.Filled.Backup,
        iconTint = LinkTheme.ios.teal,
        onClick = onClick,
        onClickLabel = "Open Backups",
        trailing = { Chevron() },
    )
}

/** Link server › Manage › Event log. */
@Composable
fun EventLogRow(shape: Shape, onClick: () -> Unit) {
    SegItem(
        ActivityRules.TITLE,
        shape,
        subtitle = ActivityRules.ROW_LINE,
        icon = Icons.Filled.History,
        iconTint = LinkTheme.ios.orange,
        onClick = onClick,
        onClickLabel = "Open the event log",
        trailing = { Chevron() },
    )
}

// ---- App releases --------------------------------------------------------------------------------

/** Link server › App releases: per app, what is published against what each phone and the Pixel run. */
@Composable
fun AppReleasesPage(state: ServerPageState, cards: List<ServerPageRules.AppCard>?, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    Page(ServerPageRules.RELEASES_TITLE, onBack, modifier) {
        when {
            state.notFound -> EmptyState(Icons.Filled.Info, "App releases need a newer Link server", body = NEWER_BODY)
            cards == null && (state.unreachable || state.paused) -> CantReach(state.paused)
            cards == null -> Loading()
            else -> {
                if (state.unreachable) StaleCard()
                cards.forEach { c -> AppCardView(c) }
                Footnote(ServerPageRules.RELEASES_HOW)
            }
        }
    }
}

@Composable
private fun AppCardView(c: ServerPageRules.AppCard) {
    GroupLabel(c.title)
    SegGroup {
        row { shape ->
            SegItem(
                title = if (c.published == ServerPageRules.NOTHING_PUBLISHED) c.published else "Published: ${c.published}",
                shape = shape,
                subtitle = c.detail,
                icon = Icons.Filled.Upload,
                iconTint = MaterialTheme.colorScheme.primary,
            )
        }
        c.runners.forEach { r ->
            row { shape ->
                SegItem(
                    title = r.name,
                    shape = shape,
                    subtitle = "Runs ${r.version}",
                    icon = when {
                        r.name == "Pixel" -> Icons.Filled.Smartphone
                        c.title.endsWith("iPhone") -> Icons.Filled.PhoneIphone
                        else -> Icons.Filled.PhoneAndroid
                    },
                    trailing = {
                        if (r.waiting) {
                            Text(
                                ServerPageRules.UPDATE_WAITING,
                                style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
                                color = LinkTheme.ios.orange,
                            )
                        }
                    },
                )
            }
        }
    }
    c.note?.let { Footnote(it) }
}

// ---- Backups -------------------------------------------------------------------------------------

/** Link server › Backups: the last backup Proxmox reported, and the recent ones. */
@Composable
fun BackupsPage(state: ServerPageState, nowMs: Long, zone: java.time.ZoneId, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    Page(ServerPageRules.BACKUPS_TITLE, onBack, modifier) {
        val b = state.backups
        val now = java.time.Instant.ofEpochMilli(nowMs)
        when {
            state.notFound -> EmptyState(Icons.Filled.Info, "Backups need a newer Link server", body = NEWER_BODY)
            b == null && (state.unreachable || state.paused) -> CantReach(state.paused)
            b == null -> Loading()
            b.last == null && b.recent.isEmpty() -> EmptyState(Icons.Filled.Backup, ServerPageRules.NO_BACKUP, body = ServerPageRules.NO_BACKUP_BODY)
            else -> {
                if (state.unreachable) StaleCard()
                ServerPageRules.last(b, now, zone)?.let { last -> LastBackupCard(last) }
                if (b.last == null) {
                    ToneCard(CardTone.WARN, Modifier.padding(horizontal = Seg.Side)) {
                        BannerText(Icons.Filled.Warning, "No backup succeeded yet", "Check the backup job in Proxmox.")
                    }
                }
                if (b.recent.isNotEmpty()) {
                    GroupLabel(ServerPageRules.RECENT)
                    SegGroup {
                        b.recent.forEach { backup ->
                            val r = ServerPageRules.backupRow(backup, now, zone)
                            row { shape ->
                                SegItem(
                                    title = r.title,
                                    shape = shape,
                                    subtitle = r.line,
                                    leading = {
                                        Box(Modifier.size(Kit.IconSize), contentAlignment = Alignment.Center) {
                                            Icon(
                                                if (r.ok) Icons.Filled.CheckCircle else Icons.Filled.Error,
                                                contentDescription = if (r.ok) "Made" else "Failed",
                                                tint = if (r.ok) MaterialTheme.colorScheme.primary else LinkTheme.ios.red,
                                                modifier = Modifier.size(24.dp),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                Footnote(ServerPageRules.BACKUPS_HOW)
            }
        }
    }
}

@Composable
private fun LastBackupCard(last: ServerPageRules.Last) {
    GroupLabel("Last backup")
    SegGroup {
        row { shape ->
            SegItem(
                title = last.title,
                shape = shape,
                subtitle = last.line,
                subtitleColor = if (last.tone == Tone.WARN) LinkTheme.ios.orange else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics(mergeDescendants = true) {},
                minHeight = 64.dp,
                leading = { IconSquare(Icons.Filled.Backup, size = 40.dp, container = if (last.tone == Tone.WARN) LinkTheme.ios.orange else LinkTheme.ios.teal) },
            )
        }
    }
}

// ---- Maintenance ---------------------------------------------------------------------------------

/** Under the Maintenance group: what a restart needs and who hears of it. */
const val MAINTENANCE_FOOTER = "Needs your fingerprint. Only while no call is running; the other phone gets a notice."

/**
 * Link server › Maintenance (the board's red rows): restart the call service or Asterisk, each
 * behind the phone's own check (made by the caller) and then a confirm alert; while one
 * restarts, “Restarting…” under the group until Status shows it back.
 */
@Composable
fun MaintenanceCard(restart: RestartUi, onRestart: (String) -> Unit, gateNote: String? = null) {
    val ios = LinkTheme.ios
    GroupLabel(ServerPageRules.MAINTENANCE)
    SegGroup {
        RestartTarget.ALL.forEach { target ->
            row { shape ->
                SegItem(
                    ServerPageRules.button(target),
                    shape,
                    modifier = Modifier
                        .clip(shape)
                        .clickable(enabled = restart.idle, role = Role.Button) { onRestart(target) }
                        .alpha(if (restart.idle || restart.sending == target) 1f else 0.45f),
                    icon = Icons.Filled.RestartAlt,
                    iconTint = ios.red,
                    titleColor = ios.red,
                    trailing = {
                        if (restart.sending == target) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ios.red)
                        } else {
                            Icon(Icons.Filled.Fingerprint, contentDescription = null, tint = ios.red.copy(alpha = 0.85f), modifier = Modifier.size(24.dp))
                        }
                    },
                )
            }
        }
    }
    val restarting = restart.restarting
    val line = when {
        restarting != null -> ServerPageRules.restarting(restarting)
        gateNote != null -> gateNote
        else -> restart.message
    }
    if (line != null) {
        Row(
            Modifier
                .padding(start = Seg.Side + 16.dp, end = Seg.Side + 16.dp, top = 10.dp)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                restarting != null -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                gateNote == null && restart.tone == Tone.GOOD -> Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                else -> Icon(Icons.Filled.Warning, contentDescription = null, tint = ios.orange, modifier = Modifier.size(18.dp))
            }
            Text(line, style = IosType.subheadline, color = ios.label)
        }
    }
    GroupFooter(MAINTENANCE_FOOTER)
}

/** The confirm alert after the check: what goes down, Cancel and Restart. */
@Composable
fun RestartSheet(target: String, onCancel: () -> Unit, onRestart: () -> Unit) {
    val c = ServerPageRules.confirm(target)
    ConfirmSheet(c.title, c.body, c.action, onCancel, onRestart)
}

/** An iOS alert that asks before something that briefly takes Link or the Pixel down. */
@Composable
fun ConfirmSheet(title: String, body: String, action: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    LinkDialog(
        title,
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton(action, onConfirm, destructive = true, emphasized = true)
        },
    ) {
        Text(body)
    }
}

// ---- shared bits ---------------------------------------------------------------------------------

private const val NEWER_BODY = "Update the call service on the server to see it here."

@Composable
private fun Loading() {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
    }
}

@Composable
private fun CantReach(paused: Boolean) {
    EmptyState(
        Icons.Filled.CloudOff,
        if (paused) "This phone is paused" else "Can't reach Link",
        body = if (paused) "It shows again when the server turns this phone back on." else "It shows when Link answers. This phone may be away from home without Tailscale.",
    )
}

@Composable
private fun StaleCard() {
    ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 8.dp)) {
        BannerText(Icons.Filled.CloudOff, null, "Can't reach Link: showing what it said last.")
    }
}

/** A plain note under a group (iOS's grey footer). */
@Composable
fun Footnote(text: String, modifier: Modifier = Modifier) {
    GroupFooter(text, modifier)
}
