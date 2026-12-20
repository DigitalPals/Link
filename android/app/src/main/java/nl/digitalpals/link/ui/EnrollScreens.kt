package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PriorityHigh
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

// ---- Welcome (board 1) -------------------------------------------------------------------------

@Composable
fun WelcomeScreen(
    deviceName: String,
    onScan: () -> Unit,
    onEnterCode: () -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    error: String? = null,
    /** Connect at home (section 6): find Link on the home Wi-Fi and join with its PIN. */
    onConnectAtHome: () -> Unit = {},
) {
    val ios = LinkTheme.ios
    ScrollFill(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding(),
        maxContentWidth = 480.dp,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(48.dp))
        Box(Modifier.shadow(14.dp, RoundedCornerShape(26.dp), ambientColor = Color.Transparent, spotColor = MaterialTheme.colorScheme.primary)) {
            LinkMark(size = 88.dp, corner = 24.dp)
        }
        Text(
            "Link",
            style = IosType.largeTitle,
            color = ios.label,
            modifier = Modifier
                .padding(top = 18.dp)
                .semantics { heading() },
        )
        Text(
            "Your mobile number on this phone, through the Link server at home.",
            style = IosType.body,
            color = ios.secondaryLabel,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 6.dp),
        )
        GroupCard(Modifier.padding(top = 28.dp), padding = 16.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconSquare(Icons.Filled.Wifi, container = MaterialTheme.colorScheme.primary)
                Text(LanPairing.WELCOME_HOME_TITLE, style = IosType.headline, color = ios.label)
            }
            Text(LanPairing.WELCOME_HOME_BODY, style = IosType.subheadline, color = ios.secondaryLabel, modifier = Modifier.padding(top = 8.dp))
        }
        GroupCard(Modifier.padding(top = 12.dp), padding = 16.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconSquare(Icons.Filled.Dns, container = ios.indigo)
                Text(LanPairing.WELCOME_CODE_INTRO, style = IosType.body, color = ios.label)
            }
            CodeBox("link-callsvc enroll --name \"${shellDoubleQuote(deviceName)}\"", Modifier.padding(vertical = 10.dp))
            Text("and scan the code it shows.", style = IosType.subheadline, color = ios.secondaryLabel)
        }
        if (error != null) {
            ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 12.dp)) {
                BannerText(Icons.Filled.ErrorOutline, null, error)
            }
        }
        Spacer(Modifier.weight(1f).heightIn(min = 28.dp))
        Column(Modifier.padding(horizontal = Seg.Side), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton(LanPairing.CONNECT_AT_HOME, onClick = onConnectAtHome, enabled = !busy, icon = Icons.Filled.Wifi)
            BigButton(
                if (busy) "Enrolling…" else "Scan enrollment code",
                onClick = onScan,
                enabled = !busy,
                icon = Icons.Filled.QrCodeScanner,
                busy = busy,
                tinted = true,
            )
            BigButton("Enter code by hand", onClick = onEnterCode, enabled = !busy, icon = Icons.Filled.Keyboard, tinted = true)
        }
        Text(
            "Use home Wi-Fi with Tailscale off. Only scan codes from your server console or a paired phone.",
            style = IosType.footnote,
            color = ios.secondaryLabel,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 14.dp, bottom = 20.dp),
        )
    }
}

// ---- Enter code by hand (board 1) ---------------------------------------------------------------

@Immutable
data class EnterCodeState(
    val address: String = "",
    val code: String = "",
    /** The first 12 characters of the server's pin in groups of four, once the server answered. */
    val pinPrefix: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
)

@Composable
fun EnterCodeScreen(
    state: EnterCodeState,
    onAddressChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onConnect: () -> Unit,
    onPinMatches: () -> Unit,
    onPinDifferent: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding()
            .imePadding(),
    ) {
        TopBar("Enter code", onBack = onBack, large = true)
        ScrollFill(Modifier.weight(1f), maxContentWidth = 560.dp) {
            FieldGroup(
                value = state.address,
                onValueChange = onAddressChange,
                label = "Server address",
                footer = "Use the address on the server console or a paired phone. Port 8443 is added.",
                enabled = !state.busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                modifier = Modifier.padding(top = 8.dp),
            )
            FieldGroup(
                value = state.code,
                onValueChange = onCodeChange,
                label = "Enrollment code",
                footer = "Works once and expires after 10 minutes. O and 0, I and 1 count as the same.",
                enabled = !state.busy,
                textStyle = IosType.body.copy(letterSpacing = 0.08.em),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { if (state.pinPrefix == null) onConnect() }),
                modifier = Modifier.padding(top = 18.dp),
            )
            if (state.pinPrefix != null) PinCard(state.pinPrefix, Modifier.padding(top = 18.dp))
            if (state.error != null) {
                ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 18.dp)) {
                    BannerText(Icons.Filled.ErrorOutline, null, state.error)
                }
            }
            Spacer(Modifier.weight(1f).heightIn(min = 24.dp))
            Column(
                Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.pinPrefix == null) {
                    BigButton(
                        "Connect",
                        onClick = onConnect,
                        enabled = !state.busy && state.address.isNotBlank() && state.code.isNotBlank(),
                        busy = state.busy,
                    )
                } else {
                    BigButton("Key matches, enroll", onClick = onPinMatches, enabled = !state.busy, busy = state.busy)
                    BigButton("Key is different", onClick = onPinDifferent, enabled = !state.busy, tinted = true)
                }
            }
        }
    }
}

/** One text field in its own group (iOS's inset grouped field), with its note under the group. */
@Composable
internal fun FieldGroup(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    footer: String,
    enabled: Boolean,
    keyboardOptions: KeyboardOptions,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = IosType.body,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val clear = Color.Transparent
    Column(modifier) {
        GroupCard {
            TextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text(label) },
                singleLine = true,
                enabled = enabled,
                textStyle = textStyle,
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = clear,
                    unfocusedContainerColor = clear,
                    disabledContainerColor = clear,
                    errorContainerColor = clear,
                    focusedIndicatorColor = clear,
                    unfocusedIndicatorColor = clear,
                    disabledIndicatorColor = clear,
                    errorIndicatorColor = clear,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        GroupFooter(footer)
    }
}

@Composable
private fun PinCard(pinPrefix: String, modifier: Modifier = Modifier) {
    val ios = LinkTheme.ios
    GroupCard(modifier, padding = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconSquare(Icons.Filled.Shield, container = MaterialTheme.colorScheme.primary)
            Text("Check the server first", style = IosType.headline, color = ios.label, modifier = Modifier.semantics { heading() })
        }
        Text(
            LanPairing.KEY_LABEL,
            style = IosType.subheadline,
            color = ios.secondaryLabel,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            pinPrefix,
            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 22.sp, lineHeight = 30.sp, letterSpacing = 0.06.em, fontWeight = FontWeight.SemiBold),
            color = ios.label,
            modifier = Modifier
                .padding(top = 4.dp)
                .semantics { contentDescription = "Server key " + pinPrefix.toList().filter { it != ' ' }.joinToString(" ") },
        )
        Text(
            "Compare all 12 characters with the server console or a paired phone. The code is only sent after you confirm.",
            style = IosType.footnote,
            color = ios.secondaryLabel,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/**
 * A page's top (design B): round glass buttons, a back chevron (✕ when [close]) and [actions] at
 * the end, with the [title] inline in the middle. [large], or a page without [onBack], puts the
 * title under them as a Large Title instead.
 */
@Composable
fun TopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    close: Boolean = false,
    large: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    when {
        onBack == null -> LargeTitle(title, modifier.padding(top = 12.dp), trailing = { actions() })
        large -> Column(modifier.fillMaxWidth()) {
            NavRow(onBack = onBack, close = close, actions = { actions() })
            LargeTitle(title)
        }
        else -> NavRow(modifier, onBack = onBack, close = close, title = title, actions = { actions() })
    }
}

/**
 * iOS's large button (design B): a 50 dp blue capsule with on-tint semibold text, or [tinted] (the
 * tint on its pale fill) for the second choice. [busy] spins in place of the [icon] and keeps the
 * colour while the button is disabled.
 */
@Composable
fun BigButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    busy: Boolean = false,
    tinted: Boolean = false,
    destructive: Boolean = false,
) {
    val ios = LinkTheme.ios
    val accent = if (destructive) ios.red else MaterialTheme.colorScheme.primary
    val container = if (tinted) accent.copy(alpha = if (ios.dark) 0.22f else 0.12f) else accent
    val content = when {
        tinted -> accent
        destructive -> Color.White
        else -> ios.onTint
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            // While busy it keeps its colour, a little faded: the choice shows as made.
            disabledContainerColor = if (busy) container.copy(alpha = container.alpha * 0.6f) else ios.fill,
            disabledContentColor = if (busy) content else ios.tertiaryLabel,
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 50.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
            Spacer(Modifier.size(8.dp))
        } else if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.size(8.dp))
        }
        Text(text, style = IosType.headline)
    }
}

// ---- Before the first call (board 1) ------------------------------------------------------------

enum class PermissionItem(val title: String, val subtitle: String, val required: Boolean) {
    NOTIFICATIONS("Notifications", "Incoming and missed calls", true),
    MICROPHONE("Microphone", "So callers can hear you", true),
    FULL_SCREEN("Full-screen calls", "Ring over the lock screen", true),
    NEARBY("Nearby devices", "Bluetooth headsets and car kits", false),
    CONTACTS("Contacts", "Optional: names instead of numbers", false),
    BATTERY("Battery: unrestricted", "So the phone never puts Link to sleep", false),
}

@Immutable
data class PermissionsState(
    val granted: Set<PermissionItem> = emptySet(),
    /** “Galaxy Z Fold8”, from the enroll response. */
    val enrolledAs: String? = null,
    /** `push.registered`; null while unknown. */
    val pushReady: Boolean? = null,
    /** The one-off SIP REGISTER at enrollment; null while it runs. */
    val sipChecked: Boolean? = null,
) {
    val missingRequired: Boolean get() = PermissionItem.entries.any { it.required && it !in granted }
}

@Composable
fun PermissionsScreen(
    state: PermissionsState,
    onAllow: (PermissionItem) -> Unit,
    onLater: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ScrollFill(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding(),
        maxContentWidth = 560.dp,
    ) {
        LargeTitle(
            "Before the first call",
            Modifier.padding(top = 20.dp),
            subtitle = "Link rings like the phone app only with these. You can change them later in Settings.",
        )
        PermissionItem.entries.groupBy { it.required }.forEach { (required, items) ->
            GroupLabel(if (required) "Needed for calls" else "Nice to have")
            SegGroup {
                items.forEach { item -> row { shape -> PermissionRow(item, item in state.granted, shape) { onAllow(item) } } }
            }
        }
        if (state.enrolledAs != null) {
            val allOk = state.pushReady == true && state.sipChecked == true
            GroupLabel("This phone")
            SegGroup {
                row { shape ->
                    SegItem(
                        title = "Enrolled as ${state.enrolledAs}",
                        shape = shape,
                        subtitle = enrolledDetail(state),
                        leading = {
                            IconSquare(
                                if (allOk) Icons.Filled.Check else Icons.Filled.PriorityHigh,
                                container = if (allOk) MaterialTheme.colorScheme.primary else LinkTheme.ios.orange,
                            )
                        },
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f).heightIn(min = 24.dp))
        Column(
            Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BigButton("Done", onClick = onDone)
            BigButton("Later", onClick = onLater, tinted = true)
        }
    }
}

/** A permission in its group: a coloured square, what it is for, and Allow (or a blue check once allowed). */
@Composable
private fun PermissionRow(item: PermissionItem, granted: Boolean, shape: androidx.compose.ui.graphics.Shape, onAllow: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    SegItem(
        title = item.title,
        shape = shape,
        subtitle = item.subtitle,
        leading = { IconSquare(item.icon(), container = item.square()) },
        trailing = {
            if (granted) {
                Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = "Allowed",
                    tint = accent,
                    modifier = Modifier.padding(end = 4.dp).size(22.dp),
                )
            } else {
                SmallButton("Allow", onAllow, Modifier.semantics { contentDescription = "Allow ${item.title.lowercase()}" })
            }
        },
    )
}

private fun enrolledDetail(state: PermissionsState): String = listOf(
    when (state.pushReady) {
        true -> "Push ready"
        false -> "Push not set up"
        null -> "Checking push…"
    },
    when (state.sipChecked) {
        true -> "SIP account checked"
        false -> "SIP account check failed"
        null -> "Checking SIP account…"
    },
).joinToString(" · ")

private fun PermissionItem.icon() = when (this) {
    PermissionItem.NOTIFICATIONS -> Icons.Filled.Notifications
    PermissionItem.MICROPHONE -> Icons.Filled.Mic
    PermissionItem.FULL_SCREEN -> Icons.Filled.Fullscreen
    PermissionItem.NEARBY -> Icons.Filled.Bluetooth
    PermissionItem.CONTACTS -> Icons.Filled.Contacts
    PermissionItem.BATTERY -> Icons.Filled.BatteryFull
}

/** A row's small tinted capsule button (iOS's “Get”): Allow, Turn off. */
@Composable
internal fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val accent = MaterialTheme.colorScheme.primary
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = accent.copy(alpha = if (LinkTheme.ios.dark) 0.22f else 0.12f),
            contentColor = accent,
            disabledContainerColor = LinkTheme.ios.fill,
            disabledContentColor = LinkTheme.ios.tertiaryLabel,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        modifier = modifier.heightIn(min = 34.dp),
    ) { Text(text, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold)) }
}

/** Each permission's square: no green, and no red or orange, which mean a problem here. */
@Composable
private fun PermissionItem.square() = when (this) {
    PermissionItem.NOTIFICATIONS -> LinkTheme.ios.pink
    PermissionItem.MICROPHONE -> LinkTheme.ios.purple
    PermissionItem.FULL_SCREEN -> LinkTheme.ios.indigo
    PermissionItem.NEARBY -> MaterialTheme.colorScheme.primary
    PermissionItem.CONTACTS -> LinkTheme.ios.gray
    PermissionItem.BATTERY -> LinkTheme.ios.teal
}

// ---- Signed out by the server (board 6) --------------------------------------------------------

@Composable
fun SignedOutScreen(onEnrollAgain: () -> Unit, modifier: Modifier = Modifier) {
    val ios = LinkTheme.ios
    ScrollFill(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding(),
        maxContentWidth = 480.dp,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(112.dp))
        AppIcon(Icons.AutoMirrored.Filled.Logout, ios.red, size = 88.dp)
        Text(
            "This phone was signed out",
            style = IosType.title1.copy(fontWeight = FontWeight.Bold),
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(start = 32.dp, end = 32.dp, top = 24.dp)
                .semantics { heading() },
        )
        Text(
            "The Link server no longer accepts this phone: it was removed, on another phone or on the server. Its saved credentials have been erased.",
            style = IosType.body,
            color = ios.secondaryLabel,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 10.dp),
        )
        Spacer(Modifier.weight(1f).heightIn(min = 32.dp))
        BigButton(
            "Enroll again",
            onClick = onEnrollAgain,
            icon = Icons.Filled.Wifi,
            modifier = Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 20.dp),
        )
    }
}

/** Confirmation shown when an external link://enroll URL opens the app. */
@Composable
fun ConfirmEnrollLinkDialog(host: String, pinPrefix: String, onCancel: () -> Unit, onEnroll: () -> Unit) {
    LinkDialog(
        title = "Enroll with this server?",
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Enroll", onEnroll, emphasized = true)
        },
    ) {
        Text("This link wants to enroll your phone with $host.", textAlign = TextAlign.Center)
        Text(
            "Server pin starts with $pinPrefix",
            style = IosType.subheadline.copy(fontFamily = FontFamily.Monospace),
            color = LinkTheme.ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(top = 12.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(LinkTheme.ios.fill)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
        Text(
            "Only continue if you opened this link from your own Link server.",
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

/** Escapes characters that have special meaning inside double quotes in POSIX sh. */
internal fun shellDoubleQuote(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '\\', '"', '$', '`' -> append('\\').append(ch)
            '\n', '\r' -> append(' ')
            else -> append(ch)
        }
    }
}
