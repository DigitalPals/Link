package nl.digitalpals.link.ui

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhoneIphone
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.isActive
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.api.PhoneView
import nl.digitalpals.link.domain.EnrollLink
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.domain.PhonesRules
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.store.PhonesController
import nl.digitalpals.link.store.PhonesState
import nl.digitalpals.link.store.PinEdit
import nl.digitalpals.link.store.PinEditStage
import nl.digitalpals.link.store.ShownCode
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Settings › Manage phones (docs/server-settings.md, section B): the check, the list with rename,
 * disable or enable and remove, and Add a phone with its code. Every word comes from
 * PhonesRules; these composables only lay it out.
 */

// ---- the check -----------------------------------------------------------------------------------

/** How the check before Phones went. */
enum class GateResult { OK, CANCELLED, NO_SCREEN_LOCK, LOCKED_OUT, FAILED }

/** Where the check is: asking, or why the list isn't shown yet. */
enum class GateStep { IDLE, ASKING, NO_SCREEN_LOCK, LOCKED_OUT, FAILED }

/** The check before Phones opens; a fake in tests. */
interface PhonesGate {
    /** Whether this phone can ask at all: it has a screen lock. */
    fun canAsk(): Boolean

    /** Asks for a fingerprint, face or the screen lock; [onResult] runs once, on the main thread. */
    fun ask(onResult: (GateResult) -> Unit)
}

/**
 * The framework `BiometricPrompt` with `BIOMETRIC_STRONG | DEVICE_CREDENTIAL`: a strong
 * fingerprint or face, or the phone's PIN, pattern or password. Fails closed: a phone
 * without a screen lock can't open Phones. The server page's restarts ask the same check
 * with their own [title] and [subtitle].
 */
class BiometricPhonesGate(
    private val context: Context,
    private val title: String = PhonesRules.PROMPT_TITLE,
    private val subtitle: String = PhonesRules.PROMPT_SUBTITLE,
) : PhonesGate {
    private val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL

    override fun canAsk(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val biometrics = context.getSystemService(BiometricManager::class.java)
        return keyguard?.isDeviceSecure == true && biometrics?.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    override fun ask(onResult: (GateResult) -> Unit) {
        if (!canAsk()) {
            onResult(GateResult.NO_SCREEN_LOCK)
            return
        }
        val prompt = BiometricPrompt.Builder(context)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)
            .build()
        var done = false
        fun finish(r: GateResult) {
            if (done) return
            done = true
            onResult(r)
        }
        prompt.authenticate(
            CancellationSignal(),
            context.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finish(GateResult.OK)

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish(gateError(errorCode))
            },
        )
    }

    companion object {
        /** A `BiometricPrompt` error as a [GateResult]: anything unknown fails closed. */
        fun gateError(errorCode: Int): GateResult = when (errorCode) {
            BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
            BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
            BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
            -> GateResult.NO_SCREEN_LOCK
            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT, BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT -> GateResult.LOCKED_OUT
            BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> GateResult.CANCELLED
            else -> GateResult.FAILED
        }
    }
}

/** What the page's buttons do; the defaults do nothing (screenshots). */
@Immutable
class PhonesActions(
    val back: () -> Unit = {},
    val unlock: () -> Unit = {},
    val enable: (PhoneView, Boolean) -> Unit = { _, _ -> },
    val rename: (PhoneView) -> Unit = {},
    val remove: (PhoneView) -> Unit = {},
    val add: () -> Unit = {},
    val retry: () -> Unit = {},
    val closeCode: () -> Unit = {},
    val dismissProblem: () -> Unit = {},
    /** Set or change the PIN new phones join with. */
    val editPin: () -> Unit = {},
    val pinDigit: (Char) -> Unit = {},
    val pinDelete: () -> Unit = {},
    val dismissPinSaved: () -> Unit = {},
)

/**
 * Settings › Manage phones with the controller and the check: it asks once when the page opens;
 * after a cancel, or when the app comes back from the background (which locks it), the
 * Unlock button asks again. The code's page keeps screenshots and the app switcher out.
 */
@Composable
fun PhonesRoute(
    controller: PhonesController,
    gate: PhonesGate,
    zone: ZoneId,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** The enrolled server's key, shown for a new phone to compare. */
    serverPin: String? = null,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val visit = rememberCoroutineScope()
    var step by remember { mutableStateOf(GateStep.IDLE) }
    fun ask() {
        if (step == GateStep.ASKING) return
        if (!gate.canAsk()) {
            step = GateStep.NO_SCREEN_LOCK
            return
        }
        step = GateStep.ASKING
        gate.ask result@{ r ->
            // The directory may have switched pages before the system returned its answer.
            if (!visit.isActive) return@result
            step = when (r) {
                GateResult.OK -> GateStep.IDLE
                GateResult.CANCELLED -> GateStep.IDLE
                GateResult.NO_SCREEN_LOCK -> GateStep.NO_SCREEN_LOCK
                GateResult.LOCKED_OUT -> GateStep.LOCKED_OUT
                GateResult.FAILED -> GateStep.FAILED
            }
            if (r == GateResult.OK) controller.unlock()
        }
    }
    // Once when the page opens; never again by itself (a prompt mustn't loop on a resume).
    LaunchedEffect(Unit) { if (!controller.state.value.unlocked) ask() }
    // The code and the PIN page keep screenshots, screen recording and the app switcher out.
    SecureWindow(state.code != null || state.pinEdit != null)
    val now = rememberClock(ticking = state.code != null)
    val actions = remember(controller) {
        PhonesActions(
            back = {
                when {
                    controller.state.value.pinEdit != null -> controller.pinBack()
                    controller.state.value.code != null -> controller.closeCode()
                    else -> onBack()
                }
            },
            unlock = ::ask,
            enable = controller::setEnabled,
            rename = controller::askRename,
            remove = controller::askRemove,
            add = controller::askAdd,
            retry = controller::refresh,
            closeCode = controller::closeCode,
            dismissProblem = controller::dismissProblem,
            editPin = controller::startPinEdit,
            pinDigit = controller::pinDigit,
            pinDelete = controller::pinDelete,
            dismissPinSaved = controller::dismissPinSaved,
        )
    }
    PhonesScreen(state, step, now, zone, actions, modifier, serverPin)
}

/** Settings › Manage phones for [state] at [nowMs] (this phone's clock). */
@Composable
fun PhonesScreen(
    state: PhonesState,
    step: GateStep,
    nowMs: Long,
    zone: ZoneId,
    actions: PhonesActions,
    modifier: Modifier = Modifier,
    serverPin: String? = null,
) {
    val code = state.code
    val pinEdit = state.pinEdit?.takeIf { state.unlocked }
    Column(modifier.fillMaxSize()) {
        when {
            pinEdit != null -> NavRow(onBack = actions.back, close = pinEdit.stage != PinEditStage.AGAIN)
            else -> TopBar(if (code != null) PhonesRules.CODE_TITLE else PhonesRules.TITLE, onBack = actions.back, close = code != null, large = true) {
                if (code == null) AllPhonesPill()
            }
        }
        val body = Modifier.weight(1f)
        when {
            !state.unlocked -> Locked(step, actions, body)
            pinEdit != null -> PinPage(pinEdit, actions, body)
            code != null -> CodePage(code, nowMs, zone, actions, body)
            state.notFound -> EmptyState(Icons.Filled.Info, "Phones need a newer Link server", body, body = "Update the call service on the server to manage phones here.")
            state.phones == null && state.paused -> EmptyState(Icons.Filled.PauseCircle, "This phone is paused", body, body = "Another phone can enable it again.")
            state.phones == null && state.unreachable -> Unreachable(actions, body)
            state.phones == null -> Box(body.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            else -> PhoneList(state, state.phones, nowMs, zone, actions, body, serverPin)
        }
    }
}

/** Set a PIN, or Change PIN (the current one first): Link's own pad, digits never shown. */
@Composable
private fun PinPage(edit: PinEdit, actions: PhonesActions, modifier: Modifier) {
    val (title, body) = when (edit.stage) {
        PinEditStage.CURRENT -> LanPairing.CURRENT_TITLE to LanPairing.CURRENT_BODY
        PinEditStage.NEW -> LanPairing.NEW_TITLE to LanPairing.NEW_BODY
        PinEditStage.AGAIN -> LanPairing.AGAIN_TITLE to LanPairing.AGAIN_BODY
    }
    PinEntry(
        title = title,
        body = body,
        entered = edit.entered,
        busy = edit.busy,
        error = edit.error,
        onDigit = actions.pinDigit,
        onDelete = actions.pinDelete,
        modifier = modifier,
        note = if (edit.change) LanPairing.CHANGE_TITLE else LanPairing.SET_TITLE,
    )
}

/** Joining at home: the PIN new phones enter, and the server key they compare first. */
@Composable
private fun JoinAtHome(state: PhonesState, serverPin: String?, actions: PhonesActions) {
    val pin = state.pin
    if (pin == null && serverPin == null) return
    GroupLabel(LanPairing.PHONES_GROUP)
    SegGroup {
        if (pin != null) {
            row { shape ->
                SegItem(
                    LanPairing.PIN_ROW,
                    shape,
                    subtitle = LanPairing.pinSubtitle(pin),
                    icon = Icons.Filled.Pin,
                    iconTint = MaterialTheme.colorScheme.primary,
                    trailing = {
                        if (pin == LanPairing.PinStatus.SET || pin == LanPairing.PinStatus.NOT_SET) {
                            val set = pin == LanPairing.PinStatus.SET
                            SmallButton(
                                if (set) LanPairing.CHANGE_PIN else LanPairing.SET_PIN,
                                actions.editPin,
                                Modifier.semantics { contentDescription = if (set) LanPairing.CHANGE_TITLE else LanPairing.SET_TITLE },
                                enabled = state.canEditPin,
                            )
                        }
                    },
                )
            }
        }
        if (serverPin != null) {
            row { shape ->
                SegItem(
                    LanPairing.KEY_LABEL,
                    shape,
                    icon = Icons.Filled.Key,
                    iconTint = LinkTheme.ios.indigo,
                    below = { KeyText(serverPin, Modifier.padding(top = 2.dp)) },
                )
            }
        }
    }
    GroupFooter(LanPairing.KEY_FOOTER)
}

@Composable
private fun Locked(step: GateStep, actions: PhonesActions, modifier: Modifier) {
    val noLock = step == GateStep.NO_SCREEN_LOCK
    ScrollFill(modifier, maxContentWidth = 480.dp, contentPadding = PaddingValues(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.heightIn(min = 56.dp))
        AppIcon(if (noLock) Icons.Filled.Lock else Icons.Filled.Fingerprint, if (noLock) LinkTheme.ios.red else MaterialTheme.colorScheme.primary)
        Text(
            if (noLock) PhonesRules.NO_SCREEN_LOCK else PhonesRules.LOCKED_TITLE,
            style = IosType.title2.copy(fontWeight = FontWeight.Bold),
            color = LinkTheme.ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 18.dp),
        )
        Text(
            if (noLock) PhonesRules.NO_SCREEN_LOCK_BODY else PhonesRules.LOCKED_BODY,
            style = IosType.subheadline,
            color = LinkTheme.ios.secondaryLabel,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (step == GateStep.LOCKED_OUT || step == GateStep.FAILED) {
            Text(
                if (step == GateStep.LOCKED_OUT) PhonesRules.LOCKED_OUT else "The check didn't work. Try again.",
                style = IosType.subheadline,
                color = LinkTheme.ios.red,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Spacer(Modifier.weight(1f).heightIn(min = 32.dp))
        if (!noLock) {
            BigButton(PhonesRules.UNLOCK, actions.unlock, Modifier.padding(bottom = 20.dp), enabled = step != GateStep.ASKING, icon = Icons.Filled.Fingerprint)
        }
    }
}

@Composable
private fun Unreachable(actions: PhonesActions, modifier: Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyState(Icons.Filled.CloudOff, "Can't reach Link", body = "Phones show when Link answers.")
        BigButton("Try again", actions.retry, Modifier.padding(horizontal = 32.dp), tinted = true)
    }
}

@Composable
private fun PhoneList(
    state: PhonesState,
    phones: List<PhoneView>,
    nowMs: Long,
    zone: ZoneId,
    actions: PhonesActions,
    modifier: Modifier,
    serverPin: String? = null,
) {
    val card = Modifier.padding(start = Seg.Side, end = Seg.Side, top = 4.dp, bottom = 8.dp)
    val serverNow = state.serverNow(nowMs)
    ScrollFill(modifier, maxContentWidth = 640.dp, contentPadding = PaddingValues(bottom = 20.dp)) {
        val problem = state.problem
        when {
            problem != null -> ToneCard(CardTone.ERROR, card.semantics { liveRegion = LiveRegionMode.Polite }) {
                BannerText(Icons.Filled.Error, problem.title, problem.body)
            }
            state.paused -> ToneCard(CardTone.WARN, card) { BannerText(Icons.Filled.PauseCircle, null, "This phone is paused on the server.") }
            state.unreachable -> ToneCard(CardTone.WARN, card) {
                BannerText(Icons.Filled.Warning, "Not current", "Can't reach Link. This is what it said last.")
            }
            state.pinSaved -> ToneCard(CardTone.OK, card.semantics { liveRegion = LiveRegionMode.Polite }) {
                BannerText(Icons.Filled.CheckCircle, null, LanPairing.PIN_SAVED)
            }
        }
        SegGroup {
            phones.forEach { p -> row { shape -> PhoneRow(p, state, serverNow, zone, actions, shape) } }
        }
        GroupFooter(PhonesRules.THIS_PHONE_NOTE)
        JoinAtHome(state, serverPin, actions)
        Spacer(Modifier.weight(1f).heightIn(min = 20.dp))
        if (state.showAdd) {
            BigButton(
                PhonesRules.ADD,
                actions.add,
                Modifier.padding(horizontal = Seg.Side),
                enabled = state.canAct,
                icon = Icons.Filled.Add,
                busy = state.busy == PhonesState.ADDING,
            )
        }
        Text(
            if (state.showAdd) PhonesRules.ADD_HINT else LanPairing.ADD_WITH_PIN,
            style = IosType.footnote,
            color = LinkTheme.ios.secondaryLabel,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp),
        )
        GroupFooter(PhonesRules.FOOTNOTE, Modifier.padding(top = 8.dp))
    }
}

/** One phone: its name, what it runs and when it was seen; the switch and a menu, except for this phone. */
@Composable
private fun PhoneRow(p: PhoneView, state: PhonesState, serverNow: Instant, zone: ZoneId, actions: PhonesActions, shape: Shape) {
    val ios = LinkTheme.ios
    val busy = state.busy == p.deviceId
    val enabled = state.canAct
    var menu by remember(p.deviceId) { mutableStateOf(false) }
    SegItem(
        title = PhonesRules.title(p),
        shape = shape,
        subtitle = PhonesRules.subtitle(p, serverNow, zone),
        minHeight = 64.dp,
        leading = {
            IconSquare(
                if (p.platform == "ios") Icons.Filled.PhoneIphone else Icons.Filled.PhoneAndroid,
                container = if (p.enabled) MaterialTheme.colorScheme.primary else ios.gray,
            )
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    busy -> Box(Modifier.width(51.dp).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = "Saving" }, strokeWidth = 2.dp)
                    }
                    !p.thisDevice -> IosSwitch(
                        checked = p.enabled,
                        onCheckedChange = { actions.enable(p, it) },
                        enabled = enabled,
                        modifier = Modifier.semantics {
                            contentDescription = PhonesRules.switchLabel(p)
                            stateDescription = if (p.enabled) "Enabled" else "Disabled"
                        },
                    )
                }
                Box {
                    IconButton(onClick = { menu = true }, enabled = enabled) {
                        Icon(Icons.Filled.MoreHoriz, contentDescription = "More for ${p.name}", tint = if (enabled) MaterialTheme.colorScheme.primary else ios.tertiaryLabel)
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                            onClick = {
                                menu = false
                                actions.rename(p)
                            },
                        )
                        if (!p.thisDevice) {
                            DropdownMenuItem(
                                text = { Text("Remove", color = ios.red) },
                                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null, tint = ios.red) },
                                onClick = {
                                    menu = false
                                    actions.remove(p)
                                },
                            )
                        }
                    }
                }
            }
        },
    )
}

/** The code's test tag (tests read it back). */
internal const val ENROLL_QR_TAG = "enroll-qr"

/** The code to add a phone: its QR code, the code in groups, the server address, and when it runs out. */
@Composable
private fun CodePage(code: ShownCode, nowMs: Long, zone: ZoneId, actions: PhonesActions, modifier: Modifier) {
    val expired = nowMs >= code.expiresAtMs
    ScrollFill(modifier, maxContentWidth = 560.dp, contentPadding = PaddingValues(bottom = 16.dp)) {
        if (expired) {
            EmptyState(Icons.Filled.Timer, PhonesRules.CODE_RAN_OUT, body = PhonesRules.CODE_RAN_OUT_BODY)
        } else {
            val expiry = PhonesRules.codeExpiry(Instant.ofEpochMilli(code.expiresAtMs), Instant.ofEpochMilli(nowMs), zone)
            SegGroup {
                row { shape -> SegItem(expiry, shape, modifier = Modifier.semantics(mergeDescendants = true) {}, icon = Icons.Filled.Timer, iconTint = LinkTheme.ios.orange) }
            }
            GroupFooter(PhonesRules.CODE_HOW, Modifier.padding(bottom = 8.dp))
            val qr = remember(code) { InvitationQr.encode(code.response.enrollUri) }
            if (qr != null) QrImage(qr, ENROLL_QR_TAG, "QR code to add a phone, for Scan enrollment code in Link on the new phone")
            val normal = EnrollLink.normalizeCode(code.response.code)
            val shown = normal?.let(EnrollLink::formatCode) ?: code.response.code
            Text(
                shown,
                style = TextStyle(fontFamily = Mono, fontSize = 27.sp, letterSpacing = 0.04.em),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .semantics { contentDescription = PhonesRules.spokenCode(shown) },
            )
            code.host?.let { host ->
                Text(
                    "Server address $host",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
            Text(
                PhonesRules.CODE_ONCE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
            )
        }
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        BigButton("Done", actions.closeCode, Modifier.padding(horizontal = Seg.Side))
    }
}

// ---- the dialogs (drawn inside an OverlayHost) ---------------------------------

/** Remove a phone: it asks first. */
@Composable
fun RemovePhoneDialog(phone: PhoneView, onCancel: () -> Unit, onRemove: () -> Unit) {
    LinkDialog(
        title = PhonesRules.removeTitle(phone),
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Remove", onRemove, destructive = true, emphasized = true)
        },
    ) {
        Text(PhonesRules.REMOVE_BODY)
    }
}

/** A name for a phone: Rename, or Add a phone's first step. The name is checked as typed. */
@Composable
fun PhoneNameDialog(title: String, body: String?, initial: String, confirm: String, onCancel: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val ok = PhonesRules.cleanName(name) != null
    LinkDialog(
        title = title,
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton(confirm, { onConfirm(name) }, enabled = ok, emphasized = true)
        },
    ) {
        if (body != null) Text(body, modifier = Modifier.padding(bottom = 12.dp))
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(PhonesRules.NAME_LABEL) },
            singleLine = true,
            isError = name.isNotEmpty() && !ok,
            supportingText = if (name.isNotEmpty() && !ok) ({ Text(PhonesRules.BAD_NAME) }) else null,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (ok) onConfirm(name) }),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
