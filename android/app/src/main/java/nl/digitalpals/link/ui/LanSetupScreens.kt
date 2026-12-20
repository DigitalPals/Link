package nl.digitalpals.link.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.store.FoundServer
import nl.digitalpals.link.store.LanSetupState
import nl.digitalpals.link.store.LanStep
import nl.digitalpals.link.store.PinStage
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Connect at home (docs/android-app.md, section 6): the search, the server found with its key,
 * the PIN, and the dead ends (no server, no PIN yet, an older server). Every word comes from
 * LanPairing. The PIN pad is Link's own, so no keyboard learns or suggests the digits, and the
 * window is secure while it shows.
 */

/** What the screens' buttons do; the defaults do nothing (screenshots). */
@Immutable
class LanSetupActions(
    val back: () -> Unit = {},
    val searchAgain: () -> Unit = {},
    val manual: (String) -> Unit = {},
    val connect: () -> Unit = {},
    val keyDifferent: () -> Unit = {},
    val useCode: () -> Unit = {},
    val digit: (Char) -> Unit = {},
    val delete: () -> Unit = {},
)

@Composable
fun LanSetupScreen(state: LanSetupState, actions: LanSetupActions, modifier: Modifier = Modifier) {
    SecureWindow(state.step == LanStep.PIN)
    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding()
            .imePadding(),
    ) {
        val server = state.server
        when {
            state.step == LanStep.PIN -> {
                NavRow(onBack = actions.back)
                PinEntry(
                    title = pinTitle(state.stage),
                    body = pinBody(state.stage),
                    entered = state.entered,
                    busy = state.busy,
                    error = state.error,
                    onDigit = actions.digit,
                    onDelete = actions.delete,
                    modifier = Modifier.weight(1f),
                    note = server?.let { "Link at ${it.address}" },
                )
            }
            else -> {
                TopBar(LanPairing.CONNECT_AT_HOME, onBack = actions.back, large = true)
                val body = Modifier.weight(1f)
                when (state.step) {
                    LanStep.SEARCHING -> Searching(body)
                    LanStep.FOUND -> if (server != null) Found(server, state, actions, body)
                    LanStep.NOT_FOUND -> DeadEnd(
                        Icons.Filled.WifiOff, LanPairing.NOT_FOUND, LanPairing.NOT_FOUND_BODY, state.error, body,
                        primary = LanPairing.SEARCH_AGAIN to actions.searchAgain,
                        manual = actions.manual,
                        secondary = LanPairing.USE_CODE to actions.useCode,
                    )
                    LanStep.LOCKED -> DeadEnd(
                        Icons.Filled.Lock, LanPairing.LOCKED_TITLE, LanPairing.LOCKED_BODY, state.error, body,
                        primary = LanPairing.CHECK_AGAIN to actions.connect,
                        secondary = LanPairing.USE_CODE to actions.useCode,
                        busy = state.busy,
                    )
                    LanStep.OLD_SERVER -> DeadEnd(
                        Icons.Filled.Info, LanPairing.OLD_SERVER_TITLE, LanPairing.OLD_SERVER_BODY, state.error, body,
                        primary = LanPairing.USE_CODE to actions.useCode,
                    )
                    LanStep.PIN -> Unit
                }
            }
        }
    }
}

private fun pinTitle(stage: PinStage) = when (stage) {
    PinStage.CREATE -> LanPairing.CREATE_TITLE
    PinStage.CONFIRM -> LanPairing.CONFIRM_TITLE
    PinStage.ENTER -> LanPairing.ENTER_TITLE
}

private fun pinBody(stage: PinStage) = when (stage) {
    PinStage.CREATE -> LanPairing.CREATE_BODY
    PinStage.CONFIRM -> LanPairing.CONFIRM_BODY
    PinStage.ENTER -> LanPairing.ENTER_BODY
}

@Composable
private fun Searching(modifier: Modifier) {
    val ios = LinkTheme.ios
    ScrollFill(modifier, maxContentWidth = 480.dp, contentPadding = PaddingValues(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.heightIn(min = 56.dp))
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(96.dp), strokeWidth = 3.dp, color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
            AppIcon(Icons.Filled.WifiFind, MaterialTheme.colorScheme.primary)
        }
        Text(
            LanPairing.SEARCHING,
            style = IosType.title3,
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        Text(LanPairing.SEARCHING_HINT, style = IosType.subheadline, color = ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
    }
}

/** The server found: its address and key, and Connect; an unfamiliar key is compared first. */
@Composable
private fun Found(server: FoundServer, state: LanSetupState, actions: LanSetupActions, modifier: Modifier) {
    val ios = LinkTheme.ios
    val accent = MaterialTheme.colorScheme.primary
    ScrollFill(modifier, maxContentWidth = 560.dp) {
        if (state.error != null) {
            ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 4.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                BannerText(Icons.Filled.ErrorOutline, null, state.error)
            }
        }
        GroupCard(padding = 16.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconSquare(Icons.Filled.Wifi, container = accent)
                Column(Modifier.weight(1f)) {
                    Text("Link server", style = IosType.headline, color = ios.label, modifier = Modifier.semantics { heading() })
                    Text("${server.address} · home Wi-Fi", style = IosType.subheadline, color = ios.secondaryLabel)
                }
            }
            Row(
                Modifier
                    .padding(top = 14.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ios.orange.copy(alpha = if (ios.dark) 0.22f else 0.12f))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Icons.Filled.GppMaybe,
                    contentDescription = null,
                    tint = ios.orange,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    LanPairing.FOUND_UNKNOWN,
                    style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = ios.label,
                )
            }
            Text(LanPairing.KEY_LABEL, style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 14.dp))
            KeyText(server.pin, Modifier.padding(top = 2.dp), large = true)
            Text(LanPairing.FOUND_UNKNOWN_BODY, style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 10.dp))
        }
        Spacer(Modifier.weight(1f).heightIn(min = 24.dp))
        Column(Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton(LanPairing.KEY_MATCHES, actions.connect, enabled = !state.busy, busy = state.busy)
            BigButton(LanPairing.KEY_DIFFERENT, actions.keyDifferent, enabled = !state.busy, tinted = true)
            BigButton(LanPairing.USE_CODE, actions.useCode, enabled = !state.busy, tinted = true)
        }
    }
}

/** A server key as people compare it, in monospace groups, read out a character at a time. */
@Composable
internal fun KeyText(pin: String, modifier: Modifier = Modifier, large: Boolean = false) {
    Text(
        LanPairing.fingerprint(pin),
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = if (large) 22.sp else 17.sp,
            lineHeight = if (large) 30.sp else 24.sp,
            letterSpacing = 0.06.em,
            fontWeight = FontWeight.SemiBold,
        ),
        color = LinkTheme.ios.label,
        modifier = modifier.semantics { contentDescription = LanPairing.spokenFingerprint(pin) },
    )
}

@Composable
private fun DeadEnd(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    error: String?,
    modifier: Modifier,
    primary: Pair<String, () -> Unit>,
    secondary: Pair<String, () -> Unit>? = null,
    manual: ((String) -> Unit)? = null,
    busy: Boolean = false,
) {
    val ios = LinkTheme.ios
    ScrollFill(modifier, maxContentWidth = 480.dp, contentPadding = PaddingValues(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.heightIn(min = 48.dp))
        AppIcon(icon, if (icon == Icons.Filled.Info) MaterialTheme.colorScheme.primary else ios.gray)
        Text(
            title,
            style = IosType.title2.copy(fontWeight = FontWeight.Bold),
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 18.dp).semantics { heading() },
        )
        Text(body, style = IosType.subheadline, color = ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
        if (error != null) {
            Text(
                error,
                style = IosType.subheadline,
                color = ios.red,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (manual != null) {
            var address by remember { mutableStateOf("") }
            FieldGroup(
                value = address,
                onValueChange = { address = it },
                label = LanPairing.ADDRESS,
                footer = "For example, 192.168.1.20",
                enabled = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { manual(address) }),
                modifier = Modifier.padding(top = 18.dp),
            )
            BigButton(LanPairing.LOOK_UP, { manual(address) }, enabled = address.isNotBlank(), tinted = true)
        }
        Spacer(Modifier.weight(1f).heightIn(min = 32.dp))
        Column(Modifier.padding(bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton(primary.first, primary.second, enabled = !busy, busy = busy)
            if (secondary != null) BigButton(secondary.first, secondary.second, enabled = !busy, tinted = true)
        }
    }
}

// ---- the PIN (also Link › Phones › PIN) -------------------------------------------------------------

/**
 * Six digits on Link's own pad: [title] and [body] at the top, a dot per digit entered (the
 * digits are never drawn), the [error] under them and the pad at the bottom. [busy] while the
 * PIN is on its way. The caller keeps the digits; this only reports keys.
 */
@Composable
fun PinEntry(
    title: String,
    body: String,
    entered: Int,
    busy: Boolean,
    error: String?,
    onDigit: (Char) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    note: String? = null,
) {
    val ios = LinkTheme.ios
    ScrollFill(modifier, maxContentWidth = 480.dp, contentPadding = PaddingValues(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.heightIn(min = 8.dp))
        Text(
            title,
            style = IosType.title1.copy(fontWeight = FontWeight.Bold),
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(body, style = IosType.subheadline, color = ios.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
        PinDots(entered, Modifier.padding(top = 28.dp))
        Box(Modifier.heightIn(min = 48.dp).padding(top = 14.dp), contentAlignment = Alignment.TopCenter) {
            when {
                busy -> CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Checking" }, strokeWidth = 2.dp)
                error != null -> Text(
                    error,
                    style = IosType.subheadline,
                    color = ios.red,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
                note != null -> Text(note, style = IosType.footnote, color = ios.tertiaryLabel, textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        PinPad(onDigit, onDelete, enabled = !busy, canDelete = entered > 0, modifier = Modifier.padding(bottom = 20.dp))
    }
}

/** One dot per digit: filled as they are entered. */
@Composable
private fun PinDots(entered: Int, modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val ios = LinkTheme.ios
    Row(
        modifier.clearAndSetSemantics { contentDescription = LanPairing.spokenCount(entered) },
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        repeat(LanPairing.PIN_LENGTH) { i ->
            Box(
                Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .then(if (i < entered) Modifier.background(accent) else Modifier.border(1.5.dp, ios.tertiaryLabel, CircleShape)),
            )
        }
    }
}

private val PIN_KEYS = listOf("123", "456", "789")

/** 1–9, then 0 with Delete beside it: round keys, no letters, no long presses. */
@Composable
private fun PinPad(onDigit: (Char) -> Unit, onDelete: () -> Unit, enabled: Boolean, canDelete: Boolean, modifier: Modifier = Modifier) {
    val view = LocalView.current
    Column(modifier.widthIn(max = 320.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PIN_KEYS.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { d ->
                    PinKey(d.toString(), enabled) {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onDigit(d)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Spacer(Modifier.size(PIN_KEY))
            PinKey("0", enabled) {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onDigit('0')
            }
            Box(
                Modifier
                    .size(PIN_KEY)
                    .clip(CircleShape)
                    .clickable(enabled = enabled && canDelete, onClickLabel = "Delete") { onDelete() }
                    .semantics { contentDescription = "Delete" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Backspace,
                    contentDescription = null,
                    tint = if (enabled && canDelete) LinkTheme.ios.label else LinkTheme.ios.tertiaryLabel,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}

private val PIN_KEY = 72.dp

@Composable
private fun PinKey(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(PIN_KEY)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = TextStyle(fontSize = 30.sp, lineHeight = 32.sp),
            color = if (enabled) MaterialTheme.colorScheme.onSurface else LinkTheme.ios.tertiaryLabel,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}
