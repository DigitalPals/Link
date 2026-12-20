package nl.digitalpals.link.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Power
import androidx.compose.material.icons.filled.PriorityHigh
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.filled.ScreenLockPortrait
import androidx.compose.material.icons.filled.SettingsBackupRestore
import androidx.compose.material.icons.filled.SignalCellular4Bar
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import nl.digitalpals.link.R
import nl.digitalpals.link.api.GatewayManagement
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.GatewayRules.Chip
import nl.digitalpals.link.domain.GatewayRules.Mark
import nl.digitalpals.link.domain.GatewayRules.PixelLineKind
import nl.digitalpals.link.domain.InvitationText
import nl.digitalpals.link.domain.PixelManagementRules
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.store.GatewayController
import nl.digitalpals.link.store.GatewayNotice
import nl.digitalpals.link.store.GatewayPage
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/*
 * Link › Link Gateway (docs/design/gateway-settings): the Gateway
 * page by state, and Add gateway (the invitation, then the owner's confirmation).
 * Every word comes from GatewayRules; these composables only lay it out.
 */

/** What the page's buttons do; the defaults do nothing (screenshots). */
@Immutable
class GatewayActions(
    /** The top bar's arrow or ✕ (and Back): cancels in Add gateway, else leaves. */
    val back: () -> Unit = {},
    val add: () -> Unit = {},
    val confirm: () -> Unit = {},
    val notMine: () -> Unit = {},
    /** Cancel and Cancel invitation. */
    val cancel: () -> Unit = {},
    /** Close on “ran out” and “wasn't paired”. */
    val closeOutcome: () -> Unit = {},
    val switch: (calls: Boolean, on: Boolean) -> Unit = { _, _ -> },
    /** Remove gateway: asks first. */
    val remove: () -> Unit = {},
    /** Try now on the tidying-up card. */
    val tryNow: () -> Unit = {},
    val checkAgain: () -> Unit = {},
    val retry: () -> Unit = {},
    val fix: (GatewayRules.Fix) -> Unit = {},
    /** This Pixel: a setting's switch, Apply again, Restore previous settings. */
    val manage: (PixelManagementRules.Setting, Boolean) -> Unit = { _, _ -> },
    val reapply: () -> Unit = {},
    val restore: () -> Unit = {},
)

/** The invitation and the code: monospace with a distinct 0/O and 1/l/I (DejaVu Sans Mono, ASCII only). */
internal val Mono = FontFamily(
    Font(R.font.dejavu_sans_mono, FontWeight.Normal),
    Font(R.font.dejavu_sans_mono_bold, FontWeight.Bold),
)

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

/** At 130 % text the step chips, the legend and the longer hints hide (README section 4). */
@Composable
private fun largeText(): Boolean = LocalDensity.current.fontScale >= 1.25f

// ---- stateful entries (HomeRoute) ------------------------------------------------------------------

/** This phone's clock, every second while [ticking]. */
@Composable
internal fun rememberClock(ticking: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(ticking) {
        now = System.currentTimeMillis()
        while (ticking) {
            delay(1_000 - now % 1_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

/** The Gateway page with the controller, a ticking clock, the live network checks and the secure window. */
@Composable
fun GatewayRoute(
    controller: GatewayController,
    zone: ZoneId,
    serverKind: ServerAddress.Kind,
    paused: Boolean,
    onLeave: () -> Unit,
    onVpnSettings: () -> Unit,
    onServerAddress: () -> Unit,
    modifier: Modifier = Modifier,
    batteryCare: (@Composable () -> Unit)? = null,
    /** The Pixel's signal, battery and temperature, and the line's last 24 hours (from Status). */
    pixelHealth: (@Composable () -> Unit)? = null,
    /** Remote control of the Pixel (a later step); nothing when null. */
    remoteControl: (@Composable () -> Unit)? = null,
    /** Care › Call timing (a later step); nothing when null. */
    callTiming: (@Composable (Shape) -> Unit)? = null,
    /** The mobile line's last 24 hours, after the switches; null: it is part of [pixelHealth]. */
    pixelChart: (@Composable () -> Unit)? = null,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val shown = if (paused) state.copy(paused = true) else state
    val now = rememberClock(ticking = true)
    val network = rememberPairingNetwork()
    val checks = remember(network, serverKind) { GatewayRules.checks(network.wifi, network.vpn, serverKind) }
    SecureWindow(shown.page.secure)
    val notice = shown.notice
    LaunchedEffect(notice?.id) {
        if (notice != null) {
            delay(if (notice.retry != null) 8_000 else 5_000)
            controller.dismissNotice(notice.id)
        }
    }
    val actions = remember(controller) {
        GatewayActions(
            back = { if (!controller.back()) onLeave() },
            add = controller::add,
            confirm = controller::confirm,
            notMine = { controller.cancel(notMine = true) },
            cancel = { controller.cancel() },
            closeOutcome = controller::closeOutcome,
            switch = controller::setSwitch,
            remove = controller::askRemove,
            tryNow = controller::remove,
            checkAgain = controller::refresh,
            retry = controller::retry,
            fix = { fix ->
                when (fix) {
                    GatewayRules.Fix.VPN_SETTINGS -> onVpnSettings()
                    GatewayRules.Fix.SERVER_ADDRESS -> onServerAddress()
                }
            },
            manage = controller::setManagement,
            reapply = controller::reapply,
            restore = controller::restore,
        )
    }
    GatewayPage(shown, now, zone, checks, actions, modifier, batteryCare, pixelHealth, remoteControl, callTiming, pixelChart)
}

/**
 * `FLAG_SECURE` (no screenshots, a blank Recents thumbnail) and keep-screen-on while
 * [on]: the invitation or the claim's code is on screen. Cleared when it goes.
 */
@Composable
fun SecureWindow(on: Boolean) {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(on, activity) {
        val flags = WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) activity.window.addFlags(flags)
        onDispose { if (on) activity.window.clearFlags(flags) }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Whether the active network is Wi-Fi, and whether a VPN (Tailscale) carries it. */
@Immutable
data class PairingNetwork(val wifi: Boolean, val vpn: Boolean)

/** [PairingNetwork], live: the Before you start checks update as the network changes. */
@Composable
fun rememberPairingNetwork(): PairingNetwork {
    val context = LocalContext.current
    val cm = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    var network by remember { mutableStateOf(readNetwork(cm)) }
    DisposableEffect(cm) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                network = readNetwork(cm)
            }

            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                network = readNetwork(cm)
            }

            override fun onLost(n: Network) {
                network = readNetwork(cm)
            }
        }
        val registered = runCatching { cm?.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper())) }.isSuccess && cm != null
        onDispose { if (registered) runCatching { cm?.unregisterNetworkCallback(callback) } }
    }
    return network
}

private fun readNetwork(cm: ConnectivityManager?): PairingNetwork {
    val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
    return PairingNetwork(
        wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
        vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
    )
}

// ---- Link › Link Gateway ---------------------------------------------------------------------------

// ---- the Gateway page ------------------------------------------------------------------------------------

/** Link › Link Gateway: the page for [state] at [nowMs] (this phone's clock). */
@Composable
fun GatewayPage(
    state: GatewayState,
    nowMs: Long,
    zone: ZoneId,
    checks: List<GatewayRules.Check>,
    actions: GatewayActions,
    modifier: Modifier = Modifier,
    /** Battery care ([BatteryCareSection]) on the paired page, under Care; null hides it. */
    batteryCare: (@Composable () -> Unit)? = null,
    pixelHealth: (@Composable () -> Unit)? = null,
    remoteControl: (@Composable () -> Unit)? = null,
    callTiming: (@Composable (Shape) -> Unit)? = null,
    pixelChart: (@Composable () -> Unit)? = null,
) {
    val page = state.page
    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (page == GatewayPage.PAIRED) {
                // The drawn Pixel under it names the page (the board's Gateway); TalkBack hears the title.
                NavRow(onBack = actions.back, spokenTitle = "Link Gateway") { ScopePill("Pixel", Icons.Filled.PhoneAndroid) }
            } else {
                TopBar(if (page.addFlow) "Add gateway" else "Link Gateway", onBack = actions.back, close = page.addFlow, large = true) {
                    if (!page.addFlow) ScopePill("Pixel", Icons.Filled.PhoneAndroid)
                }
            }
            val body = Modifier.weight(1f)
            when (page) {
                GatewayPage.LOADING -> Loading(state, body)
                GatewayPage.UNAVAILABLE -> Unavailable(state, nowMs, zone, actions, body)
                GatewayPage.EMPTY -> Empty(state, nowMs, zone, checks, actions, body)
                GatewayPage.NOT_AT_HOME -> NotAtHome(state, checks, actions, body)
                GatewayPage.INVITATION -> Invitation(state, nowMs, zone, actions, body)
                GatewayPage.INVITATION_OPEN -> InvitationOpen(state, nowMs, zone, actions, body)
                GatewayPage.RAN_OUT -> RanOut(state, actions, body)
                GatewayPage.CONFIRM -> Confirm(state, nowMs, zone, actions, body)
                GatewayPage.CLAIM_GONE -> ClaimGone(state, actions, body)
                GatewayPage.PAIRED -> Paired(state, nowMs, zone, actions, body, batteryCare, pixelHealth, remoteControl, callTiming, pixelChart)
                GatewayPage.LEGACY -> Legacy(state, nowMs, zone, actions, body)
            }
        }
        state.notice?.let { GatewaySnackbar(it, actions.retry, Modifier.align(Alignment.BottomCenter)) }
    }
}

/** Remove gateway's dialog (board 5). [bothOff]: nothing goes through the Pixel now. */
@Composable
fun RemoveGatewayDialog(bothOff: Boolean, onCancel: () -> Unit, onRemove: () -> Unit) {
    LinkDialog(
        title = "Remove the Gateway?",
        actions = {
            AlertButton("Cancel", onCancel)
            AlertButton("Remove", onRemove, destructive = true, emphasized = true)
        },
    ) {
        Text(if (bothOff) "Nothing goes through the Pixel now." else "Calls and texts stop going through the Pixel straight away, and every phone gets a notice.")
        Text(
            "The Pixel forgets the pairing the next time it reaches Link. Texts it got but hasn't passed to Link by then won't arrive. To use it again, add it again.",
            Modifier.padding(top = 14.dp),
        )
    }
}

// ---- pages -----------------------------------------------------------------------------------------

/** The card at the top while Link can't be reached, or while this phone is paused. */
@Composable
private fun StatusCards(state: GatewayState, zone: ZoneId) {
    when {
        state.paused -> ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 6.dp)) {
            BannerText(Icons.Filled.PauseCircle, null, "This phone is paused on the server and won't ring.")
        }
        state.unreachable -> ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 6.dp)) {
            val at = state.answeredAtMs?.let { CLOCK.format(Instant.ofEpochMilli(it).atZone(zone)) }
            BannerText(
                Icons.Filled.CloudOff,
                "Can't reach Link",
                if (at != null) "Showing what Link said at $at. Trying again every 5 seconds." else "Trying again every 5 seconds.",
            )
        }
    }
}

@Composable
private fun Loading(state: GatewayState, modifier: Modifier) {
    ScrollFill(modifier) {
        StatusCards(state, ZoneId.systemDefault())
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 20.dp)
                .semantics { contentDescription = "Checking…" },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(17.dp)).background(LinkTheme.ios.fill))
            Spacer(Modifier.height(20.dp))
            SkeletonBar(160.dp, height = 18.dp)
            Spacer(Modifier.height(14.dp))
            SkeletonBar(280.dp)
            Spacer(Modifier.height(8.dp))
            SkeletonBar(240.dp)
        }
        Column(
            Modifier
                .padding(start = Seg.Side, end = Seg.Side, top = 22.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Kit.GroupCorner))
                .background(cardColor())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            SkeletonBar(110.dp)
            repeat(4) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.size(Kit.IconSize).clip(RoundedCornerShape(Kit.IconCorner)).background(LinkTheme.ios.fill))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SkeletonBar(150.dp)
                        SkeletonBar(200.dp, height = 10.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun Unavailable(state: GatewayState, nowMs: Long, zone: ZoneId, actions: GatewayActions, modifier: Modifier) {
    ScrollFill(modifier) {
        StatusCards(state, zone)
        Hero(
            Icons.Filled.CloudOff,
            "Link isn't set up for a Gateway",
            listOf(
                "Link isn't running its Gateway listener. It has no address for the Pixel yet, or the listener stopped after a storage error.",
                "The pairing guide says how to turn it on. Then Add gateway appears here.",
            ),
            neutral = true,
            top = 64.dp,
        )
        BigButton(
            "Check again",
            onClick = actions.checkAgain,
            icon = Icons.Filled.Refresh,
            tinted = true,
            modifier = Modifier.padding(start = Seg.Side, end = Seg.Side, top = 18.dp),
        )
    }
}

@Composable
private fun Empty(state: GatewayState, nowMs: Long, zone: ZoneId, checks: List<GatewayRules.Check>, actions: GatewayActions, modifier: Modifier) {
    ScrollFill(modifier) {
        StatusCards(state, zone)
        val greyed = Modifier.alpha(if (state.unreachable || state.paused) DISABLED else 1f)
        if (state.tidying) {
            ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 6.dp)) {
                BannerText(
                    Icons.Filled.Warning,
                    "Removed, Link is still tidying up",
                    "The pairing is gone, but Link couldn't drop the Pixel's call account yet. It tries again every 15 seconds.",
                )
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = actions.tryNow, enabled = state.canAct && state.busy == null) {
                        Text("Try now", color = LinkTheme.colors.onWarnContainer)
                    }
                }
            }
            Hero(
                Icons.Filled.SignalCellularAlt,
                "No gateway yet",
                listOf("A Gateway is a Pixel at home that carries calls and texts over its own SIM. Add it here with the Pixel next to you."),
                top = 28.dp,
                modifier = greyed,
            )
        } else {
            Hero(
                Icons.Filled.SignalCellularAlt,
                "No gateway yet",
                listOf("A Gateway is a Pixel at home that carries calls and texts over its own SIM. Add it here with the Pixel next to you. It takes about two minutes."),
                modifier = greyed,
            )
            BeforeYouStart(checks, actions.fix, Modifier.padding(top = 4.dp).then(greyed))
        }
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        Column(Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!state.tidying) {
                Text(
                    "Calls and texts stay off until you turn them on.",
                    style = IosType.footnote,
                    color = LinkTheme.ios.secondaryLabel,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                )
            }
            BigButton("Add gateway", actions.add, icon = Icons.Filled.Add, enabled = state.canAct && state.busy == null, busy = state.busy == GatewayRules.Act.ADD)
        }
    }
}

@Composable
private fun NotAtHome(state: GatewayState, checks: List<GatewayRules.Check>, actions: GatewayActions, modifier: Modifier) {
    ScrollFill(modifier) {
        StatusCards(state, ZoneId.systemDefault())
        PairAtHomeCard(Modifier.padding(start = Seg.Side, end = Seg.Side, top = 6.dp))
        BeforeYouStart(checks, actions.fix, Modifier.padding(top = 4.dp))
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        BigButton(
            "Try again",
            actions.add,
            icon = Icons.Filled.Refresh,
            enabled = state.canAct && state.busy == null,
            busy = state.busy == GatewayRules.Act.ADD,
            modifier = Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 12.dp),
        )
    }
}

@Composable
private fun PairAtHomeCard(modifier: Modifier = Modifier) {
    ToneCard(CardTone.ERROR, modifier) {
        BannerText(
            Icons.Filled.Error,
            "Pair at home",
            "Link only makes an invitation for a phone on the home network, without Tailscale. Turn Tailscale off, then try again.",
        )
    }
}

/**
 * Step 1 (board 2): the invitation, its time left, and what to do with it. The QR code
 * comes first, for Link Gateway's own offline scanner; the same invitation as text waits
 * behind Show as text for typing on the Pixel (and is all there is if no code can be made).
 */
@Composable
private fun Invitation(state: GatewayState, nowMs: Long, zone: ZoneId, actions: GatewayActions, modifier: Modifier) {
    val large = largeText()
    val seconds = state.secondsLeft(nowMs) ?: 0
    val text = state.invitation?.invitation.orEmpty()
    // In memory only, like the text: never saved state, a file or a log.
    val code = remember(text) { InvitationQr.encode(text) }
    var asText by rememberSaveable { mutableStateOf(false) }
    ScrollFill(modifier) {
        if (!large) Steps(step = 1)
        StatusCards(state, zone)
        WaitCard(
            seconds,
            "Waiting for the Pixel",
            if (large) null else "The invitation works once. Nothing is paired until you confirm.",
            Modifier.padding(top = if (state.unreachable || state.paused) 12.dp else 0.dp),
        )
        if (code != null) {
            HowText(
                buildAnnotatedString {
                    if (large) {
                        append("Scan this with ")
                        bold("Scan the code")
                        append(" in Link Gateway on the Pixel.")
                    } else {
                        append("On the Pixel, open ")
                        bold("Link Gateway › Setup › Scan the code")
                        append(" and point the Pixel at this code.")
                    }
                },
            )
            InvitationCode(code)
            TextToggle(asText) { asText = !asText }
        }
        if (code == null || asText) {
            val bring = remember { BringIntoViewRequester() }
            Column(Modifier.bringIntoViewRequester(bring)) {
                HowText(typeHow(large, scanned = code != null), top = if (code == null) 14.dp else 4.dp)
                InvitationBlock(text, large)
                if (!large) Legend()
            }
            LaunchedEffect(Unit) { if (code != null) bring.bringIntoView() }
        }
        Spacer(Modifier.weight(1f).heightIn(min = 12.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp),
            horizontalArrangement = if (large) Arrangement.End else Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!large) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(start = 4.dp)) {
                    Icon(Icons.Filled.VisibilityOff, contentDescription = null, tint = LinkTheme.ios.secondaryLabel, modifier = Modifier.size(16.dp))
                    Text("No screenshots", style = IosType.footnote, color = LinkTheme.ios.secondaryLabel)
                }
            }
            TextButton(onClick = actions.cancel, enabled = state.busy == null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel", style = IosType.body) }
        }
    }
}

/** How to type the text on the Pixel: after the code (“Or type …”), or alone when there is no code. */
@Composable
private fun typeHow(large: Boolean, scanned: Boolean): AnnotatedString = buildAnnotatedString {
    when {
        large -> {
            append(if (scanned) "Or type this on the Pixel in " else "Type this on the Pixel in ")
            bold("Invitation from Link")
            append(", then tap ")
            bold("Pair with Link")
            append(".")
        }
        else -> {
            append(if (scanned) "Or, on the Pixel, tap " else "On the Pixel, open ")
            bold(if (scanned) "Type it instead" else "Link Gateway › Setup › Scan the code › Type it instead")
            append(" and type this in ")
            bold("Invitation from Link")
            append(", then tap ")
            bold("Pair with Link")
            append(". Spaces and line breaks don't matter.")
        }
    }
}

/** Step 1 without the text: open, but not on this screen (board 2, second screen). */
@Composable
private fun InvitationOpen(state: GatewayState, nowMs: Long, zone: ZoneId, actions: GatewayActions, modifier: Modifier) {
    val seconds = state.secondsLeft(nowMs) ?: 0
    ScrollFill(modifier) {
        if (!largeText()) Steps(step = 1)
        StatusCards(state, zone)
        WaitCard(seconds, "An invitation is open", "Waiting for the Pixel", Modifier.padding(top = if (state.unreachable || state.paused) 12.dp else 0.dp))
        GroupCard(Modifier.padding(top = 16.dp), padding = 16.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.semantics(mergeDescendants = true) {}) {
                IconSquare(Icons.Filled.VisibilityOff)
                Column(Modifier.weight(1f)) {
                    Text("This phone can't show it again", style = IosType.headline, color = LinkTheme.ios.label)
                    Text(
                        "Link never stores the invitation, and this app forgets it when it closes: it can't show the code or the text again. If the Pixel already has it, go on there. Otherwise ask for a new one: it replaces this one.",
                        style = IosType.subheadline,
                        color = LinkTheme.ios.secondaryLabel,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        Column(Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton("New invitation", actions.add, icon = Icons.Filled.Refresh, enabled = state.canAct && state.busy == null, busy = state.busy == GatewayRules.Act.ADD)
            BigButton("Cancel invitation", actions.cancel, enabled = state.canAct && state.busy == null, tinted = true)
        }
    }
}

@Composable
private fun RanOut(state: GatewayState, actions: GatewayActions, modifier: Modifier) {
    OutcomePage(
        state,
        step = 1,
        icon = Icons.Filled.Timer,
        title = "The invitation ran out",
        body = listOf(
            "Five minutes passed without a claim from the Pixel. Nothing was paired.",
            "Ask for a new one. On the Pixel, scan the new code, or clear the field and type the new text.",
        ),
        actions = actions,
        modifier = modifier,
    )
}

@Composable
private fun ClaimGone(state: GatewayState, actions: GatewayActions, modifier: Modifier) {
    OutcomePage(
        state,
        step = 2,
        icon = Icons.Filled.LinkOff,
        title = "The Pixel wasn't paired",
        body = listOf(
            "Its claim is no longer waiting: the time ran out, a newer invitation replaced it, or it was cancelled. Nothing was saved.",
            "Start again with a new invitation. On the Pixel, tap Start over if it still shows the code.",
        ),
        actions = actions,
        modifier = modifier,
    )
}

@Composable
private fun OutcomePage(state: GatewayState, step: Int, icon: ImageVector, title: String, body: List<String>, actions: GatewayActions, modifier: Modifier) {
    ScrollFill(modifier) {
        if (!largeText()) Steps(step)
        StatusCards(state, ZoneId.systemDefault())
        Hero(icon, title, body, neutral = true, top = 44.dp)
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        Column(Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton("New invitation", actions.add, icon = Icons.Filled.Refresh, enabled = state.canAct && state.busy == null, busy = state.busy == GatewayRules.Act.ADD)
            BigButton("Close", actions.closeOutcome, tinted = true)
        }
    }
}

/** Step 2 (board 3): Is this your Pixel? Nothing is focused first, so Enter or a stray tap doesn't pair. */
@Composable
private fun Confirm(state: GatewayState, nowMs: Long, zone: ZoneId, actions: GatewayActions, modifier: Modifier) {
    val claim = state.status?.claim
    val seconds = state.secondsLeft(nowMs) ?: 0
    val busy = state.busy == GatewayRules.Act.CONFIRM
    val enabled = state.canAct && state.busy == null
    val ios = LinkTheme.ios
    ScrollFill(modifier) {
        if (!largeText()) Steps(step = 2)
        StatusCards(state, zone)
        Text(
            "Is this your Pixel?",
            style = IosType.title2.copy(fontWeight = FontWeight.Bold),
            color = ios.label,
            modifier = Modifier.padding(start = Kit.TextSide, end = Kit.TextSide, top = 6.dp).semantics { heading() },
        )
        if (state.pairAtHome) PairAtHomeCard(Modifier.padding(start = Seg.Side, end = Seg.Side, top = 16.dp))
        GroupCard(Modifier.padding(top = 16.dp), padding = 16.dp) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.semantics(mergeDescendants = true) {},
            ) {
                IconSquare(Icons.Filled.PhoneAndroid, size = 40.dp, container = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    val name = claim?.name
                    if (name != null) {
                        Text(name, style = IosType.title3.copy(fontWeight = FontWeight.SemiBold), color = ios.label)
                        Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Icon(Icons.Filled.Info, contentDescription = null, tint = ios.secondaryLabel, modifier = Modifier.size(14.dp))
                            Text("Name sent by the device · not checked", style = IosType.footnote, color = ios.secondaryLabel)
                        }
                    } else {
                        Text("This Link Gateway version sends no name.", style = IosType.subheadline, color = ios.secondaryLabel)
                    }
                }
            }
            HorizontalDivider(Modifier.padding(top = 16.dp, bottom = 12.dp), thickness = 0.5.dp, color = ios.separator)
            Text(
                "Code on the Pixel",
                style = IosType.subheadline,
                color = ios.secondaryLabel,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            CodeTiles(claim?.code.orEmpty(), Modifier.padding(top = 8.dp))
        }
        HowText(
            buildAnnotatedString {
                append("Confirm only if the Pixel shows ")
                bold("exactly these 16 characters")
                append(" and you just scanned or typed the invitation on it. If anything differs, choose ")
                bold("Not my Pixel")
                append(".")
            },
            top = 16.dp,
        )
        Row(
            Modifier
                .fillMaxWidth()
                .clearAndSetSemantics {
                    contentDescription = GatewayRules.spokenTimeLeft(seconds) + " to confirm"
                    liveRegion = LiveRegionMode.Polite
                },
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val tint = if (GatewayRules.timeLow(seconds)) ios.orange else ios.secondaryLabel
            Icon(Icons.Filled.Timer, contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
            Text("${GatewayRules.timeLeft(seconds)} left to confirm", style = IosType.footnote.tabular(), color = tint)
        }
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        Column(
            Modifier.padding(start = Seg.Side, end = Seg.Side, top = 10.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BigButton("Confirm", actions.confirm, icon = Icons.Filled.CheckCircle, enabled = enabled && claim != null, busy = busy)
            BigButton("Not my Pixel", actions.notMine, enabled = enabled, tinted = true, destructive = true)
        }
    }
}

/** What the paired page's red row says. */
const val REMOVE_PIXEL = "Remove this Pixel"

/**
 * The paired Pixel (docs/design/android-design-b, “Link Gateway”): the drawn Pixel, its widgets,
 * Remote control, what it is used for (the shared switches), Today's chart, Right now, the
 * Pixel's report, Care, and Remove this Pixel.
 */
@Composable
private fun Paired(
    state: GatewayState,
    nowMs: Long,
    zone: ZoneId,
    actions: GatewayActions,
    modifier: Modifier,
    batteryCare: (@Composable () -> Unit)? = null,
    pixelHealth: (@Composable () -> Unit)? = null,
    remoteControl: (@Composable () -> Unit)? = null,
    callTiming: (@Composable (Shape) -> Unit)? = null,
    pixelChart: (@Composable () -> Unit)? = null,
) {
    val status = state.status ?: return
    val ios = LinkTheme.ios
    val greyed = !state.canAct
    val dim = Modifier.alpha(if (greyed) DISABLED else 1f)
    ScrollFill(modifier, contentPadding = PaddingValues(bottom = 16.dp)) {
        StatusCards(state, zone)
        PixelHero(state, nowMs, zone)
        pixelHealth?.invoke()
        remoteControl?.invoke()
        GroupLabel("Uses the Pixel for", aside = "Saved on Link")
        SegGroup {
            row { shape -> SwitchRow(true, state, actions, dim, shape) }
            row { shape -> SwitchRow(false, state, actions, dim, shape) }
        }
        pixelChart?.invoke()
        val age = state.answeredAtMs?.let { (nowMs - it) / 1000 }
        GroupLabel(
            "Right now",
            aside = if (greyed || age == null) null else GatewayRules.updated(age),
            asideColor = if (age != null && age > GatewayRules.STALE_SECONDS) ios.orange else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (greyed) {
            GroupCard(padding = 16.dp) {
                Text(
                    if (state.paused) "Not known while this phone is paused." else "Not known while Link can't be reached. This phone may be away from home without Tailscale.",
                    style = IosType.subheadline,
                    color = ios.secondaryLabel,
                )
            }
        } else {
            SegGroup {
                row { shape -> RouteLine(GatewayRules.route(status.calls, calls = true, selected = status.selected.calls, pixel = status.pixel), Icons.Filled.Call, shape) }
                row { shape -> RouteLine(GatewayRules.route(status.sms, calls = false, selected = status.selected.sms, pixel = status.pixel), Icons.Filled.Sms, shape) }
            }
            if (GatewayRules.allOnOffline(status)) {
                ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 12.dp)) {
                    BannerText(
                        Icons.Filled.Warning,
                        GatewayRules.offlineTitle(status.lastSeenAt, state.serverNow(nowMs), zone),
                        "Check that it's on, on the home Wi-Fi, and that Link Gateway runs. After a restart it comes back by itself.",
                    )
                }
            }
        }
        GroupLabel("The Pixel")
        PixelLines(state, nowMs, zone)
        ThisPixel(state, nowMs, actions, dim)
        if (callTiming != null) {
            GroupLabel("Care")
            SegGroup { row(callTiming) }
        }
        batteryCare?.invoke()
        SegGroup(Modifier.padding(top = 24.dp)) {
            row { shape ->
                SegItem(
                    title = REMOVE_PIXEL,
                    shape = shape,
                    subtitle = if (greyed) null else "Ends the pairing on Link and on the Pixel",
                    titleColor = ios.red,
                    onClick = if (greyed || state.busy != null) null else actions.remove,
                    onClickLabel = REMOVE_PIXEL,
                    modifier = dim,
                    leading = {
                        if (state.busy == GatewayRules.Act.REMOVE) {
                            Box(Modifier.size(Kit.IconSize), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ios.red)
                            }
                        } else {
                            IconSquare(Icons.Filled.Delete, container = ios.red)
                        }
                    },
                )
            }
        }
        if (!greyed) {
            GroupFooter("Fix things on the Pixel itself: Link Gateway › Recovery lists what it needs. Every phone gets a notice when the Gateway is paired, removed or switched.")
        }
    }
}

/** The page's head (the board's `.gwh`): the Pixel drawn, whether it's online, its version and when it was seen. */
@Composable
private fun PixelHero(state: GatewayState, nowMs: Long, zone: ZoneId) {
    val status = state.status ?: return
    val ios = LinkTheme.ios
    val online = state.canAct && status.pixel != null
    val seen = GatewayRules.lastSeen(status.lastSeenAt, state.serverNow(nowMs), zone)
    Row(
        Modifier
            .padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 14.dp)
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PixelDrawing()
        Column(Modifier.weight(1f)) {
            Text("Pixel", style = IosType.title2.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp), color = ios.label)
            Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (online) MaterialTheme.colorScheme.primary else ios.red),
                )
                Text(
                    (if (online) "Online" else "Offline") + " · " + GatewayRules.version(status.appVersion),
                    style = IosType.footnote,
                    color = ios.label,
                )
            }
            Text("Seen ${seen.replaceFirstChar { it.lowercase() }}", style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 1.dp))
        }
    }
}

/** A Pixel, drawn (the board's `.pix`): a dark frame, a screen in the tint's light blue, the camera bar. */
@Composable
private fun PixelDrawing() {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    val frame = if (ios.dark) Color(0xFF48484A) else Color(0xFF1C1C1E)
    val (top, bottom) = if (ios.dark) {
        androidx.compose.ui.graphics.lerp(ios.card, tint, 0.3f) to androidx.compose.ui.graphics.lerp(ios.card, tint, 0.55f)
    } else {
        androidx.compose.ui.graphics.lerp(Color.White, tint, 0.1f) to androidx.compose.ui.graphics.lerp(Color.White, tint, 0.26f)
    }
    Box(
        Modifier
            .shadow(10.dp, RoundedCornerShape(12.dp), ambientColor = Color.Transparent, spotColor = Color.Black.copy(alpha = 0.5f))
            .size(width = 44.dp, height = 80.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(frame)
            .padding(3.dp),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(9.dp))
                .background(Brush.linearGradient(listOf(top, bottom))),
        )
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = 4.dp)
                .size(width = 28.dp, height = 9.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(frame),
        )
    }
}

/** Board 6: the old trial's pairing has no switches and no Right now. */
@Composable
private fun Legacy(state: GatewayState, nowMs: Long, zone: ZoneId, actions: GatewayActions, modifier: Modifier) {
    val greyed = !state.canAct
    ScrollFill(modifier) {
        StatusCards(state, zone)
        ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 6.dp)) {
            BannerText(
                Icons.Filled.Warning,
                "Paired for the old trial",
                "Link keeps this pairing but sends no calls or texts through it, and it has no switches. Remove it, then add the Pixel again.",
            )
        }
        GroupLabel("The Pixel")
        PixelLines(state, nowMs, zone)
        Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
        BigButton(
            REMOVE_PIXEL,
            actions.remove,
            icon = Icons.Filled.Delete,
            enabled = !greyed && state.busy == null,
            busy = state.busy == GatewayRules.Act.REMOVE,
            tinted = true,
            destructive = true,
            modifier = Modifier.padding(start = Seg.Side, end = Seg.Side, bottom = 12.dp),
        )
    }
}

// ---- This Pixel ------------------------------------------------------------------------------------

/**
 * This Pixel (docs/pixel-management.md): the Pixel's own settings, saved on Link, each with where
 * it is on the Pixel; Apply again and Restore previous settings; then the Pixel's health. Hidden
 * by a Link that doesn't keep them.
 */
@Composable
private fun ThisPixel(state: GatewayState, nowMs: Long, actions: GatewayActions, dim: Modifier) {
    val saved = state.management ?: return
    // Without Link's answer the Pixel's last word is no longer known: the choices stay, greyed.
    val age = state.pixelAge(nowMs)
    val fresh = state.canAct && age != null && age < PixelManagementRules.REPORT_FRESH_S
    val m = if (fresh) saved else saved.copy(report = null)
    GroupLabel("This Pixel", aside = "Saved on Link")
    SegGroup {
        PixelManagementRules.Setting.entries.forEach { setting ->
            row { shape -> ManagedSwitch(setting, state, m, fresh, actions, dim, shape) }
        }
    }
    val reapply = PixelManagementRules.offerReapply(m, fresh)
    val restore = PixelManagementRules.offerRestore(m, fresh) || state.managing == GatewayRules.Act.RESTORE
    SegGroup(Modifier.padding(top = 12.dp)) {
        if (reapply || state.managing == GatewayRules.Act.REAPPLY) {
            row { shape ->
                ManageButton(
                    PixelManagementRules.REAPPLY, PixelManagementRules.reapplyLine(m, fresh), Icons.Filled.Refresh, shape,
                    busy = state.managing == GatewayRules.Act.REAPPLY, enabled = state.canManage, onClick = actions.reapply, modifier = dim,
                )
            }
        }
        if (restore) {
            row { shape ->
                ManageButton(
                    PixelManagementRules.RESTORE, PixelManagementRules.RESTORE_LINE, Icons.Filled.SettingsBackupRestore, shape,
                    busy = state.managing == GatewayRules.Act.RESTORE, enabled = state.canManage, onClick = actions.restore, modifier = dim,
                )
            }
        }
    }
    if (state.canAct) GroupFooter(PixelManagementRules.FOOTER)
    PixelHealth(state, nowMs, m)
}

/** A setting's switch: what it does, and under it where it is on the Pixel. The whole row toggles. */
@Composable
private fun ManagedSwitch(
    setting: PixelManagementRules.Setting,
    state: GatewayState,
    m: GatewayManagement,
    fresh: Boolean,
    actions: GatewayActions,
    dim: Modifier,
    shape: Shape,
) {
    val on = state.managementOn(setting)
    val pending = state.managementPending(setting)
    val effect = if (pending) PixelManagementRules.Effect.PENDING else PixelManagementRules.effect(m, setting, fresh)
    val line = PixelManagementRules.stateLine(on, effect, m.report)
    SegItem(
        title = setting.title,
        shape = shape,
        subtitle = setting.what,
        icon = settingIcon(setting),
        iconTint = MaterialTheme.colorScheme.primary,
        modifier = dim
            .clip(shape)
            .toggleable(value = on, enabled = state.canManage, role = Role.Switch, onValueChange = { actions.manage(setting, it) })
            .testTag("manage-${setting.name.lowercase()}"),
        below = line?.let { l -> { StateLineText(l) } },
        trailing = { LinkSwitch(on, pending) },
    )
}

private fun settingIcon(setting: PixelManagementRules.Setting): ImageVector = when (setting) {
    PixelManagementRules.Setting.SILENT -> Icons.Filled.NotificationsOff
    PixelManagementRules.Setting.SCREEN -> Icons.Filled.ScreenLockPortrait
    PixelManagementRules.Setting.MEDIA -> Icons.AutoMirrored.Filled.VolumeOff
}

/** Where a setting is on the Pixel: blue with a tick when it holds, orange when it doesn't, else grey. */
@Composable
private fun StateLineText(line: PixelManagementRules.StateLine) {
    val ios = LinkTheme.ios
    val color = when (line.tone) {
        PixelManagementRules.Tone.GOOD -> MaterialTheme.colorScheme.primary
        PixelManagementRules.Tone.WARN -> ios.orange
        PixelManagementRules.Tone.QUIET -> ios.secondaryLabel
    }
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        when (line.tone) {
            PixelManagementRules.Tone.GOOD -> Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
            PixelManagementRules.Tone.WARN -> Icon(Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
            PixelManagementRules.Tone.QUIET -> Unit
        }
        Text(line.text, style = IosType.footnote, color = color)
    }
}

/** Apply again and Restore previous settings: a blue row that spins while its change is on its way. */
@Composable
private fun ManageButton(
    title: String,
    line: String,
    icon: ImageVector,
    shape: Shape,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tint = MaterialTheme.colorScheme.primary
    val live = enabled || busy
    SegItem(
        title = title,
        shape = shape,
        subtitle = line,
        titleColor = if (live) tint else LinkTheme.ios.tertiaryLabel,
        onClick = if (enabled) onClick else null,
        onClickLabel = title,
        modifier = modifier,
        leading = {
            if (busy) {
                Box(Modifier.size(Kit.IconSize), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = tint)
                }
            } else {
                IconSquare(icon, container = if (live) tint else LinkTheme.ios.gray)
            }
        },
    )
}

/** The Pixel's health from its settings report, with how old it is; a note while there is none. */
@Composable
private fun PixelHealth(state: GatewayState, nowMs: Long, m: GatewayManagement) {
    val status = state.status ?: return
    val ios = LinkTheme.ios
    val greyed = !state.canAct
    val report = m.report
    val age = state.pixelAge(nowMs)
    GroupLabel(
        "Pixel health",
        aside = if (greyed || age == null || state.management?.report == null) null else PixelManagementRules.reported(age),
        asideColor = if (age != null && age >= PixelManagementRules.REPORT_FRESH_S) ios.orange else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (greyed || report == null) {
        GroupCard(padding = 16.dp) {
            Text(
                when {
                    state.paused -> "Not known while this phone is paused."
                    greyed -> "Not known while Link can't be reached."
                    age != null && age >= PixelManagementRules.REPORT_FRESH_S -> PixelManagementRules.STALE
                    else -> PixelManagementRules.noReport(status)
                },
                style = IosType.subheadline,
                color = ios.secondaryLabel,
            )
        }
    } else {
        SegGroup {
            PixelManagementRules.health(report).forEach { line ->
                row { shape -> InfoLine(healthIcon(line.kind), line.title, line.value, shape, line.mark) }
            }
        }
    }
}

private fun healthIcon(kind: PixelManagementRules.HealthKind): ImageVector = when (kind) {
    PixelManagementRules.HealthKind.CONSENT -> Icons.Filled.VerifiedUser
    PixelManagementRules.HealthKind.ROOT -> Icons.Filled.AdminPanelSettings
    PixelManagementRules.HealthKind.UNLOCKED -> Icons.Filled.LockOpen
    PixelManagementRules.HealthKind.SPAM -> Icons.Filled.Report
    PixelManagementRules.HealthKind.STANDBY -> Icons.Filled.Bedtime
    PixelManagementRules.HealthKind.SCREEN -> Icons.Filled.LightMode
    PixelManagementRules.HealthKind.POWER -> Icons.Filled.Power
}

// ---- pieces ----------------------------------------------------------------------------------------

private const val DISABLED = 0.38f

@Composable
private fun SwitchRow(calls: Boolean, state: GatewayState, actions: GatewayActions, dim: Modifier, shape: Shape) {
    val status = state.status ?: return
    val on = state.switchOn(calls)
    val pending = state.pending(calls)
    val enabled = state.canAct && !pending
    SegSwitch(
        title = if (calls) "Calls" else "Texts",
        checked = on,
        onChange = { actions.switch(calls, it) },
        shape = shape,
        subtitle = GatewayRules.switchLine(on, if (calls) status.selected.calls else status.selected.sms, calls),
        icon = if (calls) Icons.Filled.Call else Icons.Filled.Sms,
        iconTint = MaterialTheme.colorScheme.primary,
        enabled = enabled,
        pending = pending,
        dimWhenOff = false,
        modifier = dim,
    )
}

/** One route of Right now; TalkBack reads it whole and announces it when it changes. */
@Composable
private fun RouteLine(row: GatewayRules.RouteRow, icon: ImageVector, shape: Shape) {
    SegItem(
        title = row.title,
        shape = shape,
        subtitle = row.reason,
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = row.spoken
            liveRegion = LiveRegionMode.Polite
        },
        icon = icon,
        iconTint = MaterialTheme.colorScheme.primary,
        trailing = { RouteChip(row.chip) },
    )
}

/** A route's state at the row's end: a dot of its colour and the word (never green). */
@Composable
private fun RouteChip(chip: Chip) {
    val ios = LinkTheme.ios
    val color = when (chip) {
        Chip.READY -> MaterialTheme.colorScheme.primary
        Chip.NOT_READY -> ios.orange
        Chip.OFFLINE -> ios.red
        Chip.NOT_SET_UP, Chip.OFF -> ios.gray
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(chip.label, style = IosType.subheadline, color = if (chip == Chip.NOT_SET_UP || chip == Chip.OFF) ios.secondaryLabel else color, maxLines = 1)
    }
}

/** The Pixel's lines: its report while fresh, else Last seen and Version with a note; greyed without Link. */
@Composable
private fun PixelLines(state: GatewayState, nowMs: Long, zone: ZoneId) {
    val status = state.status ?: return
    val greyed = !state.canAct
    val dim = Modifier.alpha(if (greyed) DISABLED else 1f)
    val serverNow = state.serverNow(nowMs)
    val lastSeen = if (greyed) {
        GatewayRules.lastSeenClock(status.lastSeenAt, serverNow, zone)?.let { "$it or later" } ?: "Not since Link started"
    } else {
        GatewayRules.lastSeen(status.lastSeenAt, serverNow, zone)
    }
    val version = GatewayRules.version(status.appVersion)
    val pixel = status.pixel
    SegGroup {
        if (pixel != null && !greyed) {
            GatewayRules.pixelLines(pixel).forEach { line -> row { shape -> InfoLine(pixelIcon(line.kind), line.title, line.value, shape, line.mark) } }
            row { shape -> InfoLine(Icons.Filled.Info, "Version", version, shape) }
            row { shape -> InfoLine(Icons.Filled.History, "Last seen", lastSeen, shape) }
        } else {
            row { shape -> InfoLine(Icons.Filled.History, "Last seen", lastSeen, shape, modifier = dim) }
            row { shape -> InfoLine(Icons.Filled.Info, "Version", version, shape, modifier = dim) }
        }
    }
    if (!greyed && (pixel == null)) {
        GroupFooter("SIM, network, call audio and texts show again with the Pixel's next report.")
    }
}

private fun pixelIcon(kind: PixelLineKind): ImageVector = when (kind) {
    PixelLineKind.SIM -> Icons.Filled.SimCard
    PixelLineKind.NETWORK -> Icons.Filled.SignalCellular4Bar
    PixelLineKind.INCOMING -> Icons.Filled.Call
    PixelLineKind.AUDIO -> Icons.AutoMirrored.Filled.VolumeUp
    PixelLineKind.TEXTS -> Icons.Filled.Sms
}

@Composable
private fun InfoLine(icon: ImageVector, title: String, value: String, shape: Shape, mark: Mark = Mark.NONE, modifier: Modifier = Modifier) {
    SegItem(
        title = title,
        shape = shape,
        subtitle = value,
        modifier = modifier.semantics(mergeDescendants = true) {},
        icon = icon,
        trailing = if (mark == Mark.NONE) null else ({ MarkIcon(mark) }),
    )
}

@Composable
private fun MarkIcon(mark: Mark) {
    val ios = LinkTheme.ios
    val (icon, tint, what) = when (mark) {
        Mark.TICK -> Triple(Icons.Filled.CheckCircle, MaterialTheme.colorScheme.primary, "OK")
        Mark.ERROR -> Triple(Icons.Filled.Error, ios.red, "Problem")
        Mark.WARN -> Triple(Icons.Filled.Warning, ios.orange, "Needs attention")
        Mark.QUESTION -> Triple(Icons.AutoMirrored.Filled.Help, ios.gray, "Not checked yet")
        else -> return
    }
    Icon(icon, contentDescription = what, tint = tint, modifier = Modifier.size(22.dp))
}

@Composable
private fun Hero(
    icon: ImageVector,
    title: String,
    body: List<String>,
    neutral: Boolean = false,
    top: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    val ios = LinkTheme.ios
    Column(
        modifier
            .fillMaxWidth()
            .padding(start = 28.dp, end = 28.dp, top = top, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AppIcon(icon, if (neutral) ios.gray else MaterialTheme.colorScheme.primary, size = 64.dp)
        Text(
            title,
            style = IosType.title2.copy(fontWeight = FontWeight.Bold),
            color = ios.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp).semantics { heading() },
        )
        body.forEach {
            Text(
                it,
                style = IosType.subheadline,
                color = ios.secondaryLabel,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** Before you start (README 3.2): three checks on this phone, live, and the Pixel. */
@Composable
private fun BeforeYouStart(checks: List<GatewayRules.Check>, onFix: (GatewayRules.Fix) -> Unit, modifier: Modifier = Modifier) {
    val ios = LinkTheme.ios
    Column(modifier) {
        GroupLabel("Before you start")
        SegGroup {
            checks.forEach { check ->
                row { shape ->
                    val (icon, square, what) = when (check.ok) {
                        true -> Triple(Icons.Filled.Check, MaterialTheme.colorScheme.primary, "OK")
                        false -> Triple(Icons.Filled.PriorityHigh, ios.orange, "Needs attention")
                        null -> Triple(Icons.Filled.PhoneAndroid, ios.gray, null)
                    }
                    SegItem(
                        title = check.title,
                        shape = shape,
                        subtitle = check.detail,
                        modifier = Modifier.semantics(mergeDescendants = true) {},
                        leading = {
                            IconSquare(
                                icon,
                                modifier = if (what != null) Modifier.semantics { contentDescription = what } else Modifier,
                                container = square,
                            )
                        },
                        trailing = check.fix?.let { fix -> { SmallButton(fix.label, { onFix(fix) }) } },
                    )
                }
            }
        }
    }
}

/** “1 Scan it on the Pixel · 2 Confirm”, or “✓ Pixel has it · 2 Confirm the Pixel”. Hidden at large text. */
@Composable
private fun Steps(step: Int) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
            .semantics(mergeDescendants = true) { contentDescription = if (step == 1) "Step 1 of 2: scan it on the Pixel" else "Step 2 of 2: confirm the Pixel" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (step == 1) {
            StepChip("1", "Scan it on the Pixel", on = true, done = false, Modifier.weight(1f))
            StepChip("2", "Confirm", on = false, done = false, Modifier.weight(1f))
        } else {
            StepChip("1", "Pixel has it", on = false, done = true, Modifier.weight(1f))
            StepChip("2", "Confirm the Pixel", on = true, done = false, Modifier.weight(1f))
        }
    }
}

@Composable
private fun StepChip(number: String, label: String, on: Boolean, done: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val ios = LinkTheme.ios
    Row(
        modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (on) cardColor() else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .clearAndSetSemantics { },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val circle = Modifier.size(22.dp).clip(CircleShape)
        when {
            done -> Box(circle.background(colors.primary), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = colors.onPrimary, modifier = Modifier.size(15.dp))
            }
            on -> Box(circle.background(colors.primary), contentAlignment = Alignment.Center) {
                Text(number, style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = colors.onPrimary)
            }
            else -> Box(
                circle.background(Color.Transparent).then(
                    Modifier.padding(0.dp),
                ),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(22.dp)) {
                    drawCircle(ios.tertiaryLabel, radius = size.minDimension / 2 - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
                Text(number, style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = ios.secondaryLabel)
            }
        }
        Text(
            label,
            style = IosType.footnote.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
            color = if (on) ios.label else ios.secondaryLabel,
            maxLines = 1,
        )
    }
}

/** The countdown with what it waits for (board 2). */
@Composable
private fun WaitCard(seconds: Long, title: String, detail: String?, modifier: Modifier = Modifier) {
    Row(
        modifier
            .padding(horizontal = Seg.Side)
            .fillMaxWidth()
            .clip(RoundedCornerShape(Kit.GroupCorner))
            .background(cardColor())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        CountdownRing(seconds)
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(title, style = IosType.headline, color = LinkTheme.ios.label)
            if (detail != null) Text(detail, style = IosType.subheadline, color = LinkTheme.ios.secondaryLabel, modifier = Modifier.padding(top = 1.dp))
        }
    }
}

/** The time left as a ring: amber under a minute. TalkBack hears it once a minute and at 30 s. */
@Composable
private fun CountdownRing(seconds: Long) {
    val low = GatewayRules.timeLow(seconds)
    val track = LinkTheme.ios.fill
    val fg = if (low) LinkTheme.ios.orange else MaterialTheme.colorScheme.primary
    val fraction = GatewayRules.ringFraction(seconds)
    // Larger at large text, so “4:14” stays inside the ring.
    val ring = if (largeText()) 64.dp else 52.dp
    Box(
        Modifier
            .size(ring)
            .clearAndSetSemantics {
                contentDescription = GatewayRules.spokenTimeLeft(seconds)
                liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(ring)) {
            val stroke = 4.dp.toPx()
            val r = size.minDimension / 2 - 4.dp.toPx()
            val topLeft = Offset(center.x - r, center.y - r)
            drawCircle(track, radius = r, style = Stroke(stroke))
            drawArc(fg, startAngle = -90f, sweepAngle = 360f * fraction, useCenter = false, topLeft = topLeft, size = Size(r * 2, r * 2), style = Stroke(stroke, cap = StrokeCap.Round))
        }
        Text(
            GatewayRules.timeLeft(seconds),
            style = TextStyle(fontSize = 13.5.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
            color = if (low) LinkTheme.ios.orange else LinkTheme.ios.label,
        )
    }
}

@Composable
private fun HowText(text: AnnotatedString, top: Dp = 14.dp) {
    Text(
        text,
        style = IosType.subheadline,
        color = LinkTheme.ios.secondaryLabel,
        modifier = Modifier.padding(start = Kit.TextSide, end = Kit.TextSide, top = top, bottom = 10.dp),
    )
}

@Composable
private fun AnnotatedString.Builder.bold(text: String) {
    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = LinkTheme.ios.label)) { append(text) }
}

/** The QR code's test tag (ScreensTest reads its pixels back). */
internal const val INVITATION_QR_TAG = "invitation-qr"

/**
 * The invitation as a QR code ([InvitationQr], docs/design/gateway-wizard section 6): black
 * on white in both themes, a quiet zone of four modules, 240–288 dp wide where the screen
 * allows. Every module is a whole number of pixels, so no edge blurs. TalkBack says what it
 * is, never what it holds; the text behind Show as text is the way for a screen reader.
 */
@Composable
private fun InvitationCode(code: InvitationQr.Code) {
    QrImage(code, INVITATION_QR_TAG, "QR code of the invitation, for Scan the code in Link Gateway on the Pixel")
}

/**
 * A QR code made on this phone ([InvitationQr]): black on white in both themes, a quiet zone
 * of four modules, 240–288 dp wide where the screen allows, whole pixels per module.
 * TalkBack hears [description], never what it holds.
 */
@Composable
internal fun QrImage(code: InvitationQr.Code, tag: String, description: String) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
        val density = LocalDensity.current
        val span = code.size + 2 * InvitationQr.QUIET
        val room = with(density) { maxWidth.roundToPx() }
        val (least, most) = with(density) { 240.dp.roundToPx() to 288.dp.roundToPx() }
        var module = maxOf(1, minOf(room, most) / span)
        if (module * span < least && (module + 1) * span <= room) module++
        val side = with(density) { (module * span).toDp() }
        // A one-module corner leaves every quiet-zone module's centre white.
        val corner = with(density) { module.toDp() }
        Canvas(
            Modifier
                .size(side)
                .background(Color.White, RoundedCornerShape(corner))
                .testTag(tag)
                .clearAndSetSemantics {
                    contentDescription = description
                    role = Role.Image
                },
        ) {
            val m = module.toFloat()
            val q = InvitationQr.QUIET
            for (y in 0 until code.size) {
                var x = 0
                while (x < code.size) {
                    if (!code.dark(x, y)) {
                        x++
                        continue
                    }
                    val start = x
                    while (x < code.size && code.dark(x, y)) x++
                    drawRect(Color.Black, topLeft = Offset((start + q) * m, (y + q) * m), size = Size((x - start) * m, m))
                }
            }
        }
    }
}

/** Show as text / Hide the text, under the code. */
@Composable
private fun TextToggle(shown: Boolean, onToggle: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(top = 4.dp), contentAlignment = Alignment.Center) {
        TextButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(if (shown) Icons.Filled.QrCode2 else Icons.Filled.TextFields, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(if (shown) "Hide the text" else "Show as text")
        }
    }
}

/**
 * The invitation (README 3.3): exactly its characters in groups of four, as many whole
 * groups per row as fit, rows numbered outside the text. Digits and symbols have their
 * own colours (symbols bold). Plain text: it can't be selected, copied or shared.
 * TalkBack reads it row by row, one character at a time.
 */
@Composable
private fun InvitationBlock(invitation: String, large: Boolean) {
    val link = LinkTheme.colors
    val style = TextStyle(fontFamily = Mono, fontSize = 19.sp, lineHeight = 1.62.em, color = MaterialTheme.colorScheme.onSurface)
    val numberWidth = if (large) 36.dp else 30.dp
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.padding(horizontal = Seg.Side).fillMaxWidth()) {
        val density = LocalDensity.current
        val charPx = remember(measurer, style, density) { measurer.measure("0", style).size.width.toFloat() }
        val available = with(density) { (maxWidth - 22.dp - numberWidth).toPx() }
        val perRow = InvitationText.perRow(available, charPx)
        val rows = remember(invitation, perRow) { InvitationText.rows(invitation, perRow) }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(cardColor())
                .padding(start = 8.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        ) {
            rows.forEachIndexed { i, groups ->
                Row(Modifier.clearAndSetSemantics { contentDescription = InvitationText.spokenRow(i + 1, groups) }) {
                    Text(
                        "${i + 1}",
                        style = TextStyle(fontSize = if (large) 15.sp else 12.sp),
                        color = LinkTheme.ios.tertiaryLabel,
                        textAlign = TextAlign.End,
                        modifier = Modifier
                            .width(numberWidth)
                            .padding(end = 12.dp)
                            .alignByBaseline(),
                    )
                    Text(
                        colored(groups.joinToString(" "), link.invitationDigit, link.invitationSymbol),
                        style = style,
                        softWrap = false,
                        maxLines = 1,
                        modifier = Modifier.alignByBaseline(),
                    )
                }
            }
        }
    }
}

private fun colored(row: String, digit: Color, symbol: Color): AnnotatedString = buildAnnotatedString {
    for (c in row) {
        when {
            c == ' ' -> append(c)
            InvitationText.kind(c) == InvitationText.Kind.DIGIT -> withStyle(SpanStyle(color = digit)) { append(c) }
            InvitationText.kind(c) == InvitationText.Kind.SYMBOL -> withStyle(SpanStyle(color = symbol, fontWeight = FontWeight.Bold)) { append(c) }
            else -> append(c)
        }
    }
}

/** “0-9 digits · {":,} symbols · Aa letters”. */
@Composable
private fun Legend() {
    val link = LinkTheme.colors
    val key = SpanStyle(fontFamily = Mono, fontWeight = FontWeight.Bold)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp)
            .clearAndSetSemantics { contentDescription = "Digits in blue, symbols in orange, letters plain" },
        horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
    ) {
        val style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp)
        val tint = MaterialTheme.colorScheme.onSurfaceVariant
        Text(buildAnnotatedString { withStyle(key.copy(color = link.invitationDigit)) { append("0-9") }; append(" digits") }, style = style, color = tint)
        Text(buildAnnotatedString { withStyle(key.copy(color = link.invitationSymbol)) { append("{\":,}") }; append(" symbols") }, style = style, color = tint)
        Text("Aa letters", style = style, color = tint)
    }
}

/**
 * The claim's code: four tiles of four at the design's 27 sp, never smaller; at large
 * text the tiles wrap instead. Tiles sit 6 dp apart (the mockup's 10 dp don't fit four
 * tiles on a 412 dp cover screen).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodeTiles(code: String, modifier: Modifier = Modifier) {
    FlowRow(
        modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = InvitationText.spokenCode(code) },
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        InvitationText.codeGroups(code).forEach { g ->
            Text(
                g,
                style = TextStyle(fontFamily = Mono, fontSize = 27.sp, letterSpacing = 0.04.em),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(LinkTheme.ios.fill)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun GatewaySnackbar(notice: GatewayNotice, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.BottomCenter) {
        Snackbar(
            modifier = Modifier.widthIn(max = 560.dp).semantics { liveRegion = LiveRegionMode.Polite; paneTitle = "Notice" },
            action = if (notice.retry != null) {
                { TextButton(onClick = onRetry) { Text("Try again", color = MaterialTheme.colorScheme.inversePrimary) } }
            } else {
                null
            },
        ) { Text(notice.text) }
    }
}
