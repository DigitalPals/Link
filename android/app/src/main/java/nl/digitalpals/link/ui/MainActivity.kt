package nl.digitalpals.link.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import nl.digitalpals.link.AppGraph
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.deviceName
import nl.digitalpals.link.domain.ComposeLink
import nl.digitalpals.link.domain.IntentLinks
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.WhatsAppRules
import nl.digitalpals.link.store.Credentials
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * The app's main window: sign-in (board 1), the adaptive home ([HomeRoute]:
 * Calls, Messages, Contacts and Link, with This phone and the Dial button), and the
 * signed-out screen.
 */
class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    /** Set from intents, consumed by the composition. */
    internal var pendingDial by mutableStateOf<String?>(null)
    internal var pendingRecents by mutableStateOf(false)

    /** From a message notification: the conversation's peer, or "" for the list. */
    internal var pendingMessages by mutableStateOf<String?>(null)

    /** From a WhatsApp notification: the chat's opaque id, or "" for the WhatsApp lane. */
    internal var pendingWhatsApp by mutableStateOf<String?>(null)
    internal var pendingLink by mutableStateOf<String?>(null)

    /** From a line status notification: Settings › Connection. */
    internal var pendingThisPhone by mutableStateOf(false)

    /** From a Gateway notice: Settings › Pixel Gateway. */
    internal var pendingGateway by mutableStateOf(false)

    /** From a quiet hours notice: Settings › Quiet hours. */
    internal var pendingQuietHours by mutableStateOf(false)

    /** From a phone notice: Settings › Manage phones (behind its check). */
    internal var pendingPhones by mutableStateOf(false)

    /** From a transcripts notice: Settings › Transcripts. */
    internal var pendingTranscripts by mutableStateOf(false)

    /** From an assistant settings notice: Settings › Assistant. */
    internal var pendingAssistant by mutableStateOf(false)

    internal var pendingAi by mutableStateOf(false)

    /** From a server restart notice: Settings › Link server. */
    internal var pendingServer by mutableStateOf(false)

    /** From an assistant message notice: the call whose detail opens (contract 5.6). */
    internal var pendingCallDetail by mutableStateOf<String?>(null)

    /** From an `sms:`/`smsto:` link: New message with the recipient (and text) filled in. */
    internal var pendingCompose by mutableStateOf<ComposeLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Android snapshots the whole activity, including a chat left open in split view.
        // Keep private conversations out of Recents even during a route change.
        setRecentsScreenshotEnabled(false)
        if (savedInstanceState == null) {
            handleIntent(intent)
            if (pendingLink == null) vm.discoverIfNew()
        }
        val graph = LinkApp.graph(this)
        setContent {
            LinkTheme {
                CompositionLocalProvider(LocalPhotos provides graph.photos) {
                    MainContent(this, graph, vm)
                }
            }
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) vm.atHome.forgetEntry()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data
        when (intent?.action) {
            ACTION_DIAL -> pendingDial = intent.getStringExtra(EXTRA_NUMBER)
            ACTION_RECENTS -> pendingRecents = true
            ACTION_MESSAGES -> pendingMessages = intent.getStringExtra(EXTRA_PEER).orEmpty()
            // Only Link's own opaque chat id is taken; anything else opens the lane.
            ACTION_WHATSAPP -> pendingWhatsApp = intent.getStringExtra(EXTRA_CHAT_ID)?.takeIf(WhatsAppRules::isChatId).orEmpty()
            ACTION_THIS_PHONE -> pendingThisPhone = true
            ACTION_GATEWAY -> pendingGateway = true
            ACTION_QUIET_HOURS -> pendingQuietHours = true
            ACTION_PHONES -> pendingPhones = true
            ACTION_TRANSCRIPTS -> pendingTranscripts = true
            ACTION_ASSISTANT -> pendingAssistant = true
            ACTION_AI -> pendingAi = true
            ACTION_SERVER -> pendingServer = true
            ACTION_CALL_DETAIL -> pendingCallDetail = intent.getStringExtra(EXTRA_CALL_ID)?.takeIf { it.isNotEmpty() }
            // tel: from another app only fills in the keypad; nothing is dialled.
            Intent.ACTION_DIAL -> pendingDial = IntentLinks.telNumber(data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart).orEmpty()
            Intent.ACTION_VIEW -> when {
                data?.scheme == "tel" -> pendingDial = IntentLinks.telNumber(data.schemeSpecificPart).orEmpty()
                // link://open from the setup page: the app opens as it is, and nothing else happens.
                IntentLinks.isOpen(data?.scheme, data?.host) -> Unit
                else -> intent.dataString?.let { pendingLink = it }
            }
            Intent.ACTION_SENDTO -> if (data?.scheme == "sms" || data?.scheme == "smsto") {
                pendingCompose = IntentLinks.sms(data.encodedSchemeSpecificPart, intent.getStringExtra(EXTRA_SMS_BODY))
                    ?: ComposeLink(number = "", body = intent.getStringExtra(EXTRA_SMS_BODY))
            }
        }
    }

    /** Google's code scanner: no camera permission needed (design README section 7). */
    internal fun startScan() {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { barcode -> barcode.rawValue?.let(vm::enrollFromLink) }
            .addOnFailureListener { vm.scanFailed() }
    }

    internal fun openCallScreen() {
        startActivity(Intent(this, CallActivity::class.java))
    }

    internal fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // Nothing on this phone handles it; nothing else to do.
        }
    }

    /** Starts the first of [intents] that this phone can handle. */
    internal fun openFirst(intents: List<Intent>) {
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                // Not here (or not visible to Link): the next one.
            }
        }
    }

    internal fun deviceName(): String = deviceName(this)

    companion object {
        const val ACTION_RECENTS = "nl.digitalpals.link.RECENTS"
        const val ACTION_MESSAGES = "nl.digitalpals.link.MESSAGES"
        const val EXTRA_PEER = "peer"

        /** A WhatsApp chat ([EXTRA_CHAT_ID]) or the WhatsApp lane, from a WhatsApp notification. */
        const val ACTION_WHATSAPP = "nl.digitalpals.link.WHATSAPP"
        const val EXTRA_CHAT_ID = "chat_id"
        const val ACTION_DIAL = "nl.digitalpals.link.DIAL"
        const val EXTRA_NUMBER = "number"
        /**
         * This phone (its connection). The string is the old Settings action's, so a notification
         * posted before the redesign still opens where its connection is now.
         */
        const val ACTION_THIS_PHONE = "nl.digitalpals.link.SETTINGS"
        const val ACTION_GATEWAY = "nl.digitalpals.link.GATEWAY"
        const val ACTION_QUIET_HOURS = "nl.digitalpals.link.QUIET_HOURS"
        const val ACTION_PHONES = "nl.digitalpals.link.PHONES"
        const val ACTION_TRANSCRIPTS = "nl.digitalpals.link.TRANSCRIPTS"
        const val ACTION_AI = "nl.digitalpals.link.AI"
        const val ACTION_ASSISTANT = "nl.digitalpals.link.ASSISTANT"

        /** Settings › Link server: another phone restarted it (`server_restart`). */
        const val ACTION_SERVER = "nl.digitalpals.link.SERVER"

        /** A call's detail in Recents, by [EXTRA_CALL_ID]: the assistant's message and the transcript. */
        const val ACTION_CALL_DETAIL = "nl.digitalpals.link.CALL_DETAIL"
        const val EXTRA_CALL_ID = "call_id"

        /** The text other apps put in an `sms:` intent. */
        private const val EXTRA_SMS_BODY = "sms_body"
    }
}

@Composable
private fun MainContent(activity: MainActivity, graph: AppGraph, vm: MainViewModel) {
    val account = graph.account
    val credentials by account.credentials.collectAsStateWithLifecycle()
    val signedOut by account.signedOutByServer.collectAsStateWithLifecycle()
    var onboarded by remember(credentials?.deviceId) { mutableStateOf(graph.prefs.onboarded) }
    var reviewPermissions by rememberSaveable { mutableStateOf(false) }

    val link = activity.pendingLink
    LaunchedEffect(link) {
        if (link == null) return@LaunchedEffect
        activity.pendingLink = null
        if (account.credentials.value == null) {
            account.acknowledgeServerSignOut()
            vm.requestEnrollFromExternalLink(link)
        } else {
            Toast.makeText(activity, "Already enrolled. Sign out in App preferences to enroll again.", Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(credentials == null) {
        if (credentials == null) {
            // An enrollment link arriving on a cold start already has its own confirmation.
            if (link == null && vm.pendingEnrollLink == null) vm.clearOnSignOut()
            activity.pendingDial = null
            activity.pendingRecents = false
            activity.pendingMessages = null
            activity.pendingWhatsApp = null
            activity.pendingThisPhone = false
            activity.pendingGateway = false
            activity.pendingQuietHours = false
            activity.pendingPhones = false
            activity.pendingTranscripts = false
            activity.pendingAssistant = false
            activity.pendingAi = false
            activity.pendingServer = false
            activity.pendingCallDetail = null
            activity.pendingCompose = null
        }
    }

    val c = credentials
    val pendingExternal = vm.pendingEnrollLink
    when {
        c == null && signedOut -> OverlayHost(
            overlay = pendingExternal?.let {
                { ConfirmEnrollLinkDialog(it.host, it.pinPrefix, onCancel = vm::dismissExternalEnroll, onEnroll = vm::confirmExternalEnroll) }
            },
            onDismiss = vm::dismissExternalEnroll,
        ) {
            SignedOutScreen(onEnrollAgain = {
                account.acknowledgeServerSignOut()
                vm.openAtHome()
            })
        }
        c == null -> OverlayHost(
            overlay = pendingExternal?.let {
                { ConfirmEnrollLinkDialog(it.host, it.pinPrefix, onCancel = vm::dismissExternalEnroll, onEnroll = vm::confirmExternalEnroll) }
            },
            onDismiss = vm::dismissExternalEnroll,
        ) {
            when (vm.page) {
                EnrollPage.AT_HOME -> {
                    BackHandler { vm.atHomeBack() }
                    val atHome by vm.atHome.state.collectAsStateWithLifecycle()
                    val actions = remember(vm) {
                        LanSetupActions(
                            back = vm::atHomeBack,
                            searchAgain = vm.atHome::start,
                            manual = vm.atHome::manual,
                            connect = vm.atHome::connect,
                            keyDifferent = vm.atHome::keyDifferent,
                            useCode = vm::atHomeUseCode,
                            digit = vm.atHome::digit,
                            delete = vm.atHome::delete,
                        )
                    }
                    LanSetupScreen(atHome, actions)
                }
                EnrollPage.ENTER_CODE -> {
                    BackHandler { vm.backToWelcome() }
                    EnterCodeScreen(
                        state = vm.enterCode,
                        onAddressChange = vm::setAddress,
                        onCodeChange = vm::setCode,
                        onConnect = vm::connect,
                        onPinMatches = vm::pinMatches,
                        onPinDifferent = vm::pinDifferent,
                        onBack = vm::backToWelcome,
                    )
                }
                EnrollPage.WELCOME -> WelcomeScreen(
                    deviceName = remember { activity.deviceName() },
                    onScan = activity::startScan,
                    onEnterCode = vm::openEnterCode,
                    onConnectAtHome = vm::openAtHome,
                    busy = vm.welcomeBusy,
                    error = vm.welcomeError,
                )
            }
        }
        !onboarded || reviewPermissions -> {
            if (onboarded) BackHandler { reviewPermissions = false }
            PermissionsRoute(activity, graph, c) {
                graph.prefs.onboarded = true
                onboarded = true
                reviewPermissions = false
            }
        }
        else -> HomeRoute(activity, graph, vm, c, onFixPermissions = { reviewPermissions = true })
    }
}

@Composable
private fun PermissionsRoute(activity: MainActivity, graph: AppGraph, credentials: Credentials, onFinished: () -> Unit) {
    val line by graph.account.line.collectAsStateWithLifecycle()
    var granted by remember { mutableStateOf(SystemAccess.granted(activity)) }
    LifecycleResumeEffect(Unit) {
        granted = SystemAccess.granted(activity)
        onPauseOrDispose { }
    }
    // A runtime permission the system won't ask for again opens the app's settings page on the next tap.
    var asked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = SystemAccess.granted(activity)
        if (PermissionItem.CONTACTS in granted) graph.contacts.refresh()
    }
    PermissionsScreen(
        state = PermissionsState(
            granted = granted,
            enrolledAs = line.device?.name ?: credentials.deviceName,
            pushReady = if (!line.pushAvailable) false else line.device?.push?.registered,
            sipChecked = line.sipOk,
        ),
        onAllow = { item ->
            val permission = SystemAccess.runtimePermission(item)
            when {
                permission == null -> activity.open(SystemAccess.settingsIntent(activity, item))
                permission in asked && !activity.shouldShowRequestPermissionRationale(permission) ->
                    activity.open(SystemAccess.settingsIntent(activity, item))
                else -> {
                    asked = asked + permission
                    launcher.launch(permission)
                }
            }
        },
        onLater = onFinished,
        onDone = onFinished,
    )
}

internal const val MAX_INPUT = 32
internal val KEYPAD_GAP_COVER = androidx.compose.ui.unit.Dp(92f)
internal val KEYPAD_GAP_UNFOLDED = androidx.compose.ui.unit.Dp(70f)

/** A number from a recent, a notification or the clipboard, as the keypad holds it: national digits. */
internal fun keypadInput(raw: String): String =
    PhoneFormat.toNational(raw.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }).take(MAX_INPUT)
