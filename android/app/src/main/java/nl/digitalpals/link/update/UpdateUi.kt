package nl.digitalpals.link.update

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.ui.LeadIcon
import nl.digitalpals.link.ui.LinkDialog
import nl.digitalpals.link.ui.ListRow

private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

/** The texts of the updater's Settings row, free of Compose so they are unit tested. */
object UpdateText {
    fun installed(state: UpdateState): String = "${state.installedName} (${state.installedCode})"

    fun settingsSubtitle(state: UpdateState, zone: ZoneId, today: LocalDate): String {
        val r = state.available
        val phase = state.phase
        return when {
            r != null && phase is UpdatePhase.Downloading -> "Downloading ${r.versionName} · ${(phase.fraction * 100).toInt()}%"
            r != null && (phase == UpdatePhase.Verifying) -> "Checking the download of ${r.versionName}…"
            r != null && (phase == UpdatePhase.Ready || phase == UpdatePhase.Installing) -> "${r.versionName} is ready to install"
            r != null && phase == UpdatePhase.NeedsPermission -> "${r.versionName} needs your permission to install"
            r != null && phase is UpdatePhase.Failed -> "Updating to ${r.versionName} failed"
            r != null -> "${r.versionName} is available · you have ${installed(state)}"
            state.checking -> "Version ${installed(state)} · checking…"
            state.checkFailed -> "Version ${installed(state)} · couldn't reach the Link server"
            state.lastCheckedMs != null -> "Version ${installed(state)} · up to date, checked ${checkedAt(state.lastCheckedMs, zone, today)}"
            !state.autoChecks -> "Version ${installed(state)} · debug build: checks only from here"
            else -> "Version ${installed(state)}"
        }
    }

    private fun checkedAt(ms: Long, zone: ZoneId, today: LocalDate): String {
        val at = Instant.ofEpochMilli(ms).atZone(zone)
        return if (at.toLocalDate() == today) "at ${TIME.format(at)}" else "on ${DAY.format(at)}"
    }
}

/** Home's slim "Update available · 0.3.0" bar, under the return-to-call bar. */
@Composable
fun UpdateBanner(versionName: String, onUpdate: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .background(colors.secondaryContainer)
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Filled.SystemUpdate, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        Text(
            "Update available · $versionName",
            color = colors.onSecondaryContainer,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onUpdate) { Text("Update") }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Filled.Close, contentDescription = "Not now", tint = colors.onSecondaryContainer)
        }
    }
}

/** Settings' row: the installed version, what the server has, and "Check for updates". */
@Composable
fun UpdateSettingsRow(
    state: UpdateState,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
) {
    ListRow(
        title = "App updates",
        subtitle = UpdateText.settingsSubtitle(state, zone, today),
        minHeight = 60.dp,
        onClick = if (state.available != null) onUpdate else null,
        onClickLabel = "Update Link",
        leading = { LeadIcon(Icons.Filled.SystemUpdate) },
    )
    val buttonModifier = Modifier
        .padding(start = 72.dp, end = 16.dp, top = 4.dp)
        .heightIn(min = 40.dp)
    if (state.available != null) {
        FilledTonalButton(onClick = onUpdate, contentPadding = PaddingValues(horizontal = 16.dp), modifier = buttonModifier) {
            Icon(Icons.Filled.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(if (state.phase == UpdatePhase.Idle) "Update to ${state.available.versionName}" else "Show update")
        }
    } else {
        OutlinedButton(
            onClick = onCheck,
            enabled = !state.checking,
            contentPadding = PaddingValues(horizontal = 16.dp),
            modifier = buttonModifier,
        ) {
            if (state.checking) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                Spacer(Modifier.size(8.dp))
                Text("Checking…")
            } else {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Check for updates")
            }
        }
    }
}

/** The update dialog: release notes, then progress, the permission step or what went wrong. */
@Composable
fun UpdateDialog(
    state: UpdateState,
    onUpdate: () -> Unit,
    onClose: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onAllowInstalls: () -> Unit,
) {
    val r = state.available ?: return
    when (val phase = state.phase) {
        UpdatePhase.Idle -> LinkDialog(
            title = "Update Link to ${r.versionName}?",
            actions = {
                TextButton(onClick = onClose) { Text("Later") }
                TextButton(onClick = onUpdate) { Text("Update") }
            },
        ) {
            Text("You have ${UpdateText.installed(state)}. The download is ${UpdateRules.sizeText(r.sizeBytes)} from your Link server.")
            if (r.releaseNotes.isNotBlank()) {
                Text("What's new", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
                Text(r.releaseNotes)
            }
            Text(
                "Link restarts to update. It never updates during a call: the update waits until the call ends.",
                modifier = Modifier.padding(top = 14.dp),
            )
        }
        is UpdatePhase.Downloading, UpdatePhase.Verifying -> LinkDialog(
            title = "Updating Link",
            actions = {
                TextButton(onClick = onCancel) { Text("Cancel") }
                TextButton(onClick = onClose) { Text("Hide") }
            },
        ) {
            val downloading = phase as? UpdatePhase.Downloading
            Text(
                if (downloading != null) {
                    "Downloading ${r.versionName}: ${UpdateRules.sizeText(downloading.done)} of ${UpdateRules.sizeText(r.sizeBytes)}"
                } else {
                    "Checking the download…"
                },
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (downloading != null) {
                LinearProgressIndicator(progress = { downloading.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
            }
        }
        UpdatePhase.Ready, UpdatePhase.Installing -> LinkDialog(
            title = "Installing ${r.versionName}",
            actions = { TextButton(onClick = onClose) { Text("Hide") } },
        ) {
            Text("Confirm the update if Android asks. Link closes and the new version starts when you open it again.")
        }
        UpdatePhase.NeedsPermission -> LinkDialog(
            title = "Allow Link to install updates",
            actions = {
                TextButton(onClick = onClose) { Text("Later") }
                TextButton(onClick = onAllowInstalls) { Text("Open settings") }
            },
        ) {
            Text("Android asks this once: turn on Allow from this source for Link, then come back. The update installs then.")
        }
        is UpdatePhase.Failed -> LinkDialog(
            title = "Update didn't work",
            actions = {
                TextButton(onClick = onClose) { Text("Close") }
                if (phase.canRetry) TextButton(onClick = onRetry) { Text("Try again") }
            },
        ) {
            Text(phase.message)
        }
    }
}

/** What HomeRoute needs from the updater: the banner, the dialog and the Settings row. */
class UpdateHooks(
    val banner: (@Composable () -> Unit)?,
    val dialog: (@Composable () -> Unit)?,
    val closeDialog: () -> Unit,
    val settingsRow: @Composable () -> Unit,
)

/**
 * The updater on the signed-in home: hidden during calls, and starting the
 * installer (or Android's confirmation) only with the app in front and no
 * call active.
 */
@Composable
fun rememberUpdateHooks(updates: AppUpdates, activity: Activity): UpdateHooks {
    val state by updates.state.collectAsStateWithLifecycle()
    val confirm by updates.confirm.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val u = updates.updater

    LaunchedEffect(state.phase, state.callActive, resumed) {
        if (resumed && (state.phase == UpdatePhase.Ready || state.phase == UpdatePhase.NeedsPermission)) u.install(foreground = true)
    }
    LaunchedEffect(confirm, state.callActive, resumed) {
        val intent = confirm ?: return@LaunchedEffect
        if (UpdateRules.mayInterrupt(state.callActive, resumed)) {
            runCatching { activity.startActivity(intent) }
            updates.confirmShown()
        }
    }

    val release = state.available
    return UpdateHooks(
        banner = if (release != null && UpdateRules.bannerVisible(state)) {
            { UpdateBanner(release.versionName, onUpdate = u::openDialog, onDismiss = u::dismissBanner) }
        } else {
            null
        },
        dialog = if (state.dialogOpen && release != null && !state.callActive) {
            {
                UpdateDialog(
                    state = state,
                    onUpdate = u::startUpdate,
                    onClose = u::closeDialog,
                    onCancel = u::cancel,
                    onRetry = u::retry,
                    onAllowInstalls = { runCatching { activity.startActivity(updates.unknownSourcesIntent()) } },
                )
            }
        } else {
            null
        },
        closeDialog = u::closeDialog,
        settingsRow = {
            UpdateSettingsRow(
                state = state,
                onCheck = u::check,
                onUpdate = u::openDialog,
            )
        },
    )
}
