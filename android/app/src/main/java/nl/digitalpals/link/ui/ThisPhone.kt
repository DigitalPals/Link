package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.DevicesFold
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.domain.AddressText
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.store.AddressChangeState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/** This phone (docs/design/android-redesign, “This phone”): only what affects this phone. */
@Immutable
data class ThisPhoneUiState(
    val deviceName: String,
    /** “10 Dec 2026”. */
    val enrolledOn: String,
    val serverHost: String,
    /** “Home network” or “Tailscale”: which of the server's addresses this phone uses. */
    val serverKind: String = "",
    /** Result of the app's last API request; null while unknown. */
    val reachable: Boolean?,
    /** `push.registered`; null while unknown. */
    val pushRegistered: Boolean?,
    /** “SIP account checked at 21:02”, see [sipLine]. */
    val sipLine: String,
    val sipOk: Boolean?,
    val checking: Boolean = false,
    val paused: Boolean = false,
    val pinMismatch: Boolean = false,
    /** False when this build has no Firebase values (CI and test builds). */
    val pushAvailable: Boolean = true,
    val fullScreenAllowed: Boolean = true,
    val batteryUnrestricted: Boolean = true,
    /** READ_CONTACTS (optional): names for calls and texts from this phone's address book. */
    val contactsAllowed: Boolean = true,
    /** “0.1.0 (1)”. */
    val version: String,
    /** Fold › Speaker when unfolded (AppPrefs.speakerWhenUnfolded). */
    val speakerWhenUnfolded: Boolean = true,
    /** This app › Colours: the wallpaper's instead of Link blue (AppPrefs.wallpaperColours). */
    val wallpaperColours: Boolean = false,
)

private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/** “10 Dec 2026” from an RFC 3339 time. */
fun enrolledOn(iso: String?, zone: ZoneId): String =
    iso?.let { runCatching { DATE.format(Instant.parse(it).atZone(zone)) }.getOrNull() } ?: ""

/** The Calling row's text: the time of the last successful one-off REGISTER (README 2.1). */
fun sipLine(checkedAt: Instant?, ok: Boolean?, zone: ZoneId, today: LocalDate): String = when {
    ok == false -> "SIP account check failed"
    checkedAt == null -> "SIP account not checked yet"
    else -> {
        val at = checkedAt.atZone(zone)
        if (at.toLocalDate() == today) "SIP account checked at ${TIME.format(at)}" else "SIP account checked on ${DAY.format(at)} at ${TIME.format(at)}"
    }
}

/** The server, push and calls chips under This phone's name: blue, or red with what's wrong. */
fun thisPhoneChips(state: ThisPhoneUiState): List<Pair<String, Tone>> = listOf(
    when {
        state.pinMismatch -> "Server key changed" to Tone.BAD
        state.reachable == true -> "Server reachable" to Tone.GOOD
        state.reachable == false -> "Can't reach server" to Tone.BAD
        else -> "Checking server" to Tone.NONE
    },
    when {
        !state.pushAvailable -> "No push in this build" to Tone.BAD
        state.pushRegistered == true -> "Push ready" to Tone.GOOD
        state.pushRegistered == false -> "Push not set up" to Tone.BAD
        else -> "Checking push" to Tone.NONE
    },
    when (state.sipOk) {
        true -> "Calls" to Tone.GOOD
        false -> "Calls failing" to Tone.BAD
        null -> "Calls not checked" to Tone.NONE
    },
)

/** Each local section has its own page. Only the current section's controls are composed. */
@Composable
internal fun ThisPhoneScreen(
    state: ThisPhoneUiState,
    onCheckConnection: () -> Unit,
    onFullScreen: () -> Unit,
    onBattery: () -> Unit,
    onLicences: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    onContacts: () -> Unit = {},
    /** Server address: switch between the server's home network and Tailscale addresses. */
    onChangeAddress: () -> Unit = {},
    onBack: (() -> Unit)? = null,
    page: Opened.Local = Opened.Local.CONNECTION,
    onEditDashboard: (() -> Unit)? = null,
    whatsapp: (@Composable () -> Unit)? = null,
    onSpeakerWhenUnfolded: (Boolean) -> Unit = {},
    onColours: (wallpaper: Boolean) -> Unit = {},
    /** The in-app updater's row (nl.digitalpals.link.update). */
    updates: (@Composable () -> Unit)? = null,
    /** More rows for Fold (the half-folded speaker); nothing when null. */
    foldRows: (@Composable (Shape) -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    Column(modifier.fillMaxSize()) {
        NavRow(onBack = onBack) {
            ScopePill(THIS_PHONE, Icons.Filled.DevicesFold)
        }
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            LargeTitle(page.title)
            when (page) {
                Opened.Local.CONNECTION -> {
                    CentredHeader(
                        state.deviceName,
                        icon = { AppIcon(Icons.Filled.DevicesFold, ios.gray, size = 58.dp) },
                        modifier = Modifier.padding(top = 4.dp),
                        line = "$THIS_PHONE · Link ${state.version}",
                        line2 = state.enrolledOn.takeIf { it.isNotBlank() }?.let { "Enrolled $it" },
                    )
                    FlowRow(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 20.dp, top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        thisPhoneChips(state).forEach { (text, tone) -> HealthChip(text, tone) }
                    }
                    if (state.pinMismatch) {
                        ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 12.dp)) {
                            BannerText(
                                Icons.Filled.Error,
                                "Server key changed.",
                                "Tap Check connection to try again. If you rebuilt the server, sign out in App preferences and enroll again.",
                            )
                        }
                    }
                    if (state.paused) {
                        ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 12.dp)) {
                            BannerText(Icons.Filled.PauseCircle, null, "This phone is paused on the server and won't ring.")
                        }
                    }
                    SegGroup(Modifier.padding(top = 16.dp)) {
                        row { shape ->
                            SegItem(
                                title = "Server address",
                                shape = shape,
                                subtitle = state.serverKind.takeIf { it.isNotBlank() },
                                icon = Icons.Filled.Link,
                                iconTint = MaterialTheme.colorScheme.primary,
                                onClick = onChangeAddress,
                                onClickLabel = "Change server address",
                                below = {
                                    Text(
                                        when {
                                            state.pinMismatch -> "${state.serverHost} · key changed"
                                            state.reachable == true -> "${state.serverHost} · reachable"
                                            state.reachable == false -> "Can't reach ${state.serverHost}"
                                            else -> "${state.serverHost} · checking…"
                                        },
                                        style = IosType.footnote,
                                        color = if (state.pinMismatch || state.reachable == false) ios.red else ios.secondaryLabel,
                                    )
                                },
                                trailing = { Chevron() },
                            )
                        }
                        row { shape ->
                            SegItem(
                                title = "Check connection",
                                shape = shape,
                                subtitle = if (state.checking) "Checking…" else state.sipLine,
                                icon = Icons.Filled.Refresh,
                                iconTint = ios.teal,
                                onClick = if (state.checking) null else onCheckConnection,
                                onClickLabel = "Check connection",
                                trailing = {
                                    if (state.checking) {
                                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        StateMark(state.sipOk)
                                    }
                                },
                            )
                        }
                    }
                    GroupFooter(AddressText.AUTO)
                }
                Opened.Local.RINGING -> {
                    GroupLabel("Incoming calls")
                    SegGroup {
                        row { shape -> RingingRow(state, shape, onFullScreen, onBattery) }
                    }
                    GroupLabel("Fold")
                    SegGroup {
                        row { shape ->
                            SegSwitch(
                                title = "Speaker when unfolded",
                                checked = state.speakerWhenUnfolded,
                                onChange = onSpeakerWhenUnfolded,
                                shape = shape,
                                icon = Icons.AutoMirrored.Filled.VolumeUp,
                                iconTint = ios.orange,
                            )
                        }
                        foldRows?.let { row(it) }
                    }
                    GroupFooter(FOLD_FOOTER)
                }
                Opened.Local.APP -> {
                    GroupLabel("This app")
                    SegGroup {
                        row { shape ->
                            SegItem(
                                title = "Contacts",
                                shape = shape,
                                subtitle = if (state.contactsAllowed) "Allowed · names stay on this phone" else "Not allowed: numbers only",
                                icon = Icons.Filled.Contacts,
                                onClick = if (state.contactsAllowed) null else onContacts,
                                onClickLabel = "Allow contacts",
                                trailing = { if (state.contactsAllowed) StateMark(true) else Chevron() },
                            )
                        }
                        row { shape -> ColoursRow(state.wallpaperColours, shape, onColours) }
                        onEditDashboard?.let { edit ->
                            row { shape ->
                                SegItem("Link tab", shape, subtitle = "Choose which status rows to show", icon = Icons.Filled.Link,
                                    iconTint = ios.indigo, onClick = edit, trailing = { Chevron() })
                            }
                        }
                        updates?.let { u ->
                            row { shape ->
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(shape)
                                        .background(cardColor())
                                        .padding(bottom = 12.dp),
                                ) { u() }
                            }
                        }
                        row { shape ->
                            SegItem(
                                title = "About and licences",
                                shape = shape,
                                subtitle = "Version ${state.version} · Open-source licences",
                                icon = Icons.Filled.Info,
                                onClick = onLicences,
                                onClickLabel = "Open licences",
                                trailing = { Chevron() },
                            )
                        }
                    }
                    whatsapp?.invoke()
                    SegGroup(Modifier.padding(top = 24.dp)) {
                        row { shape ->
                            SegItem(
                                title = "Sign out",
                                shape = shape,
                                titleColor = ios.red,
                                icon = Icons.AutoMirrored.Filled.Logout,
                                iconTint = ios.red,
                                onClick = onSignOut,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Under This phone's Fold group. */
const val FOLD_FOOTER = "Never with a headset."

/** Ringing: full-screen calls and unrestricted battery, a blue tick once both are allowed; a tap allows the first one missing. */
@Composable
private fun RingingRow(state: ThisPhoneUiState, shape: Shape, onFullScreen: () -> Unit, onBattery: () -> Unit) {
    val ok = state.fullScreenAllowed && state.batteryUnrestricted
    SegItem(
        title = "Ringing",
        shape = shape,
        subtitle = when {
            ok -> "Full-screen calls and battery allowed"
            !state.fullScreenAllowed && !state.batteryUnrestricted -> "Full-screen calls and unrestricted battery not allowed: Link may not ring"
            !state.fullScreenAllowed -> "Full-screen calls not allowed: calls won't ring over the lock screen"
            else -> "Battery optimised: Link may ring late or not at all"
        },
        icon = if (state.batteryUnrestricted) Icons.Filled.NotificationsActive else Icons.Filled.BatteryAlert,
        iconTint = if (ok) LinkTheme.ios.red else LinkTheme.ios.orange,
        onClick = when {
            ok -> null
            !state.fullScreenAllowed -> onFullScreen
            else -> onBattery
        },
        onClickLabel = if (!state.fullScreenAllowed) "Allow full-screen calls" else "Allow unrestricted battery use",
        trailing = { if (ok) StateMark(true) else WarnMark() },
    )
}

/** Colours: Link blue (the default) or the wallpaper's accent, for this phone. */
@Composable
private fun ColoursRow(wallpaper: Boolean, shape: Shape, onChange: (Boolean) -> Unit) {
    SegItem(
        title = "Colours",
        shape = shape,
        subtitle = if (wallpaper) "Your wallpaper's colours" else LINK_BLUE,
        icon = Icons.Filled.Palette,
        iconTint = LinkTheme.ios.pink,
        below = {
            SegmentedControl(
                listOf(Segment(LINK_BLUE), Segment("Wallpaper")),
                selected = if (wallpaper) 1 else 0,
                onSelect = { onChange(it == 1) },
                modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
            )
        },
    )
}

/** Design B's own colours: blue, the one accent. */
const val LINK_BLUE = "Link blue"

@Composable
private fun StateMark(ok: Boolean?) {
    when (ok) {
        true -> Icon(Icons.Filled.CheckCircle, contentDescription = "OK", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        false -> Icon(Icons.Filled.Error, contentDescription = "Problem", tint = LinkTheme.ios.red, modifier = Modifier.size(22.dp))
        null -> Unit
    }
}

@Composable
private fun WarnMark() {
    Icon(Icons.Filled.Warning, contentDescription = "Needs attention", tint = LinkTheme.ios.orange, modifier = Modifier.size(22.dp))
}

// ---- dialogs (board 6), drawn inside an OverlayHost --------------------------------------------

@Composable
fun SignOutDialog(busy: Boolean, onCancel: () -> Unit, onSignOut: () -> Unit) {
    LinkDialog(
        title = "Sign out of Link?",
        actions = {
            AlertButton("Cancel", onCancel, enabled = !busy)
            AlertBusyButton("Sign out", onSignOut, busy = busy, destructive = true)
        },
    ) {
        Text("This phone stops ringing for your mobile number and can't call out until you enroll it again with a new code. Recents saved on this phone are erased.")
    }
}

@Composable
fun OfflineSignOutDialog(deviceId: String, onCancel: () -> Unit, onSignOutHere: () -> Unit) {
    LinkDialog(
        title = "Sign out on this phone only?",
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Sign out here", onSignOutHere, destructive = true, emphasized = true)
        },
    ) {
        Text("The Link server can't be reached, so it will still list this phone. Link erases everything here; then revoke the phone on the server:")
        CodeBox("link-callsvc device revoke $deviceId", Modifier.padding(top = 12.dp))
    }
}

/**
 * This phone › Server address: another address of the same server (its Tailscale address
 * away from home, or back to the home network one). Check reads the server's key at
 * that address; only after Switch does anything change.
 */
@Composable
fun ChangeAddressDialog(
    state: AddressChangeState,
    onInput: (String) -> Unit,
    onUseAgain: () -> Unit,
    onCheck: () -> Unit,
    onSwitch: () -> Unit,
    onCancel: () -> Unit,
) {
    val confirming = state.step == AddressChangeState.Step.CONFIRM || state.step == AddressChangeState.Step.SAVING
    LinkDialog(
        title = "Change server address",
        actions = {
            AlertButton("Cancel", onCancel, enabled = state.step != AddressChangeState.Step.SAVING)
            if (confirming) {
                AlertBusyButton("Switch", onSwitch, busy = state.busy, busyText = "Switching…")
            } else {
                AlertBusyButton("Check", onCheck, busy = state.busy, busyText = "Checking…", enabled = state.input.isNotBlank())
            }
        },
    ) {
        if (confirming && state.pinPrefix != null && state.display != null && state.kind != null) {
            Text(AddressText.confirm(state.pinPrefix, state.display, state.kind))
        } else {
            Text(AddressText.INTRO)
            OutlinedTextField(
                value = state.input,
                onValueChange = onInput,
                label = { Text("Address") },
                placeholder = { Text("100.101.102.103 or link.tailnet.ts.net") },
                singleLine = true,
                enabled = !state.busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (!state.busy && state.input.isNotBlank()) onCheck() }),
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            )
            if (state.previous != null) {
                TextButton(onClick = onUseAgain, enabled = !state.busy, modifier = Modifier.padding(top = 4.dp)) {
                    Text("Use ${state.previous} again")
                }
            }
        }
        if (state.error != null) {
            Text(state.error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp))
        }
    }
}

/**
 * An alert's button that works for a moment ([AlertButton] with a spinner): while [busy] it rests
 * and shows [busyText] (or its [text]) after the spinner.
 */
@Composable
private fun AlertBusyButton(text: String, onClick: () -> Unit, busy: Boolean, busyText: String? = null, enabled: Boolean = true, destructive: Boolean = false) {
    val ios = LinkTheme.ios
    val on = enabled && !busy
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = on, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val color = when {
            !on -> ios.tertiaryLabel
            destructive -> ios.red
            else -> MaterialTheme.colorScheme.primary
        }
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = color)
            Spacer(Modifier.size(8.dp))
        }
        Text(if (busy) busyText ?: text else text, style = IosType.body.copy(fontWeight = FontWeight.SemiBold), color = color)
    }
}

@Composable
fun LicencesDialog(onClose: () -> Unit) {
    LinkDialog(
        title = "Open-source licences",
        centered = false,
        actions = { AlertButton("Close", onClose, emphasized = true) },
    ) {
        Text(
            "Link is built with:\n\n" +
                "• Linphone SDK (Belledonne Communications), GNU General Public License v3\n" +
                "• AndroidX, Jetpack Compose and Material components, Apache License 2.0\n" +
                "• OkHttp, Apache License 2.0\n" +
                "• Kotlin and kotlinx libraries, Apache License 2.0\n" +
                "• Firebase Cloud Messaging, Apache License 2.0\n" +
                "• DejaVu Sans Mono (Bitstream Vera and DejaVu), Bitstream Vera Fonts licence\n" +
                "• Inter (The Inter Project Authors), SIL Open Font License 1.1\n" +
                "• Haze (Chris Banes), Apache License 2.0\n" +
                "• ZXing core (QR codes), Apache License 2.0\n" +
                "• Google code scanner, ML Kit Terms of Service",
        )
    }
}
