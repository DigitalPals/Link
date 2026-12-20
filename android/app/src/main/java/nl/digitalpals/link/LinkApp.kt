package nl.digitalpals.link

import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nl.digitalpals.link.api.DeletedEvent
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.TranscriptEvent
import nl.digitalpals.link.api.WhatsAppEvent
import nl.digitalpals.link.call.AndroidCallHost
import nl.digitalpals.link.call.CallManager
import nl.digitalpals.link.call.CallNotifications
import nl.digitalpals.link.call.DisplayFoldMonitor
import nl.digitalpals.link.contacts.ContactPhotos
import nl.digitalpals.link.contacts.ContactsDirectory
import nl.digitalpals.link.domain.AssistantAlerts
import nl.digitalpals.link.domain.AssistantAnswering
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.DeleteKind
import nl.digitalpals.link.domain.GatewayAlerts
import nl.digitalpals.link.domain.LineAlerts
import nl.digitalpals.link.domain.PushCaller
import nl.digitalpals.link.domain.PushDedupe
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.ServerAlerts
import nl.digitalpals.link.domain.WhatsAppPush
import nl.digitalpals.link.domain.WhatsAppView
import nl.digitalpals.link.push.AnsweringNotifications
import nl.digitalpals.link.push.AssistantNotifications
import nl.digitalpals.link.push.FirebasePush
import nl.digitalpals.link.push.GatewayNotifications
import nl.digitalpals.link.push.LineNotifications
import nl.digitalpals.link.push.MessageNotifications
import nl.digitalpals.link.push.ServerNotifications
import nl.digitalpals.link.push.WhatsAppNotifications
import nl.digitalpals.link.sip.LinphoneSipEngine
import nl.digitalpals.link.sip.OldLinphoneFiles
import nl.digitalpals.link.store.Account
import nl.digitalpals.link.store.ActivityController
import nl.digitalpals.link.store.ApiActivityBackend
import nl.digitalpals.link.store.ApiGatewayDiagnosticsBackend
import nl.digitalpals.link.store.ApiServerPageBackend
import nl.digitalpals.link.store.ApiVoicesBackend
import nl.digitalpals.link.store.GatewayDiagnosticsController
import nl.digitalpals.link.store.MediaVoicePlayer
import nl.digitalpals.link.store.ServerPageController
import nl.digitalpals.link.store.VoicesController
import nl.digitalpals.link.store.AddressChanger
import nl.digitalpals.link.store.AddressChoice
import nl.digitalpals.link.store.AddressSelector
import nl.digitalpals.link.store.Networks
import nl.digitalpals.link.store.ApiDeleteBackend
import nl.digitalpals.link.store.ApiFavouritesBackend
import nl.digitalpals.link.store.ApiGatewayBackend
import nl.digitalpals.link.store.ApiPhonesBackend
import nl.digitalpals.link.store.AiStatusController
import nl.digitalpals.link.store.ApiAiStatusBackend
import nl.digitalpals.link.store.ApiHistorySearchBackend
import nl.digitalpals.link.store.ApiSettingsBackend
import nl.digitalpals.link.store.ConversationSearchController
import nl.digitalpals.link.store.ApiStatusBackend
import nl.digitalpals.link.store.ApiTranscriptBackend
import nl.digitalpals.link.store.ApiVocabularyBackend
import nl.digitalpals.link.store.AppPrefs
import nl.digitalpals.link.ui.theme.ColourChoice
import nl.digitalpals.link.store.CredentialStore
import nl.digitalpals.link.store.DeleteFile
import nl.digitalpals.link.store.Deletes
import nl.digitalpals.link.store.DiskWriter
import nl.digitalpals.link.store.Favourites
import nl.digitalpals.link.store.FavouritesCache
import nl.digitalpals.link.store.GatewayController
import nl.digitalpals.link.store.KeystoreSecretBox
import nl.digitalpals.link.store.SealedWhatsAppOutbox
import nl.digitalpals.link.store.WhatsAppController
import nl.digitalpals.link.store.Messages
import nl.digitalpals.link.store.PhonesController
import nl.digitalpals.link.store.RecentsCache
import nl.digitalpals.link.store.SettingsController
import nl.digitalpals.link.store.StatusController
import nl.digitalpals.link.store.TranscriptController
import nl.digitalpals.link.store.VocabularyController
import nl.digitalpals.link.telecom.TelecomBridge
import nl.digitalpals.link.update.AppUpdates

class LinkApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.start()
    }

    companion object {
        fun graph(context: Context): AppGraph = (context.applicationContext as LinkApp).graph
    }
}

/** The phone's display name for enrollment prompts and requests. */
fun deviceName(context: Context): String =
    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

/** The app's singletons, wired by hand. */
class AppGraph(private val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val prefs = AppPrefs(app).also { ColourChoice.wallpaper = it.wallpaperColours }
    // The caller's photo for the incoming-call notification: only one already in memory (see pushCaller).
    val notifications = CallNotifications(app) { number -> photos.cachedFor(number) }
    val push = FirebasePush(app)
    val sip = LinphoneSipEngine(app)
    private var foreground = false

    /** The phone's own address book, read-only and in memory (optional READ_CONTACTS). */
    val contacts = ContactsDirectory(app, scope)

    /** Contact photos for the avatars and the call notification (READ_CONTACTS only). */
    val photos = ContactPhotos(app, contacts)

    /** Writes the recents, favourites and delete caches in order, off the main thread. */
    private val diskWriter = DiskWriter.serial()
    val lineNotifications = LineNotifications(app)
    val gatewayNotifications = GatewayNotifications(app)
    val serverNotifications = ServerNotifications(app)
    val assistantNotifications = AssistantNotifications(app)
    val answeringNotifications = AnsweringNotifications(app)

    val account: Account = Account(
        scope = scope,
        store = CredentialStore(File(app.noBackupFilesDir, "credentials.bin"), KeystoreSecretBox()),
        prefs = prefs,
        cache = RecentsCache(File(app.noBackupFilesDir, "recents.json"), diskWriter),
        push = push,
        sip = sip,
        appVersion = BuildConfig.VERSION_NAME,
        deviceName = { deviceName(app) },
        onSignedOut = {
            callManager.onSignedOut()
            notifications.cancelMissed()
            messages.clear()
            whatsApp.clear()
            // WhatsApp photos: no share served from memory any more, no camera file left, no decoded picture.
            nl.digitalpals.link.store.PhotoProvider.forgetShared()
            nl.digitalpals.link.store.PhotoProvider.sweepCamera(app)
            nl.digitalpals.link.ui.PhotoBitmaps.clear()
            contacts.clear()
            photos.clear()
            lineAlerts.clear()
            gatewayAlerts.clear()
            // Signed out by the server: “Phone removed” stays on screen, it says why.
            serverAlerts.clear(keepPhones = account.signedOutByServer.value)
            assistantAlerts.clear()
            assistantAnswering.clear()
            phones.clear()
            gateway.clear()
            settings.clear()
            transcripts.clear()
            vocabulary.clear()
            conversationSearch.clear()
            aiStatus.clear()
            status.clear()
            activity.clear()
            serverPage.clear()
            voices.clear()
            gatewayDiagnostics.clear()
            favourites.clear()
            deletes.clear()
            addressChanger.close()
            diskWriter.flush()
        },
        onEnrolled = {
            if (foreground) {
                callManager.setForeground(true)
                messages.refresh()
                whatsApp.setForeground(true)
                settings.refresh()
            }
        },
        onPinRestored = {
            callManager.retryStream()
        },
        callLive = { callManager.call.value.let { it != null && it.phase != CallPhase.ENDED } },
        onAddressChanged = {
            // The stream reconnects to the new address; open screens reload from it.
            callManager.serverChanged()
            if (foreground) {
                messages.refresh()
                whatsApp.refresh()
                favourites.refresh()
                deletes.retry()
                settings.refresh()
            }
        },
        onHistoryLoaded = { deletes.loadedHistory(it) },
        onUnreachable = { addressSelector.unreachable() },
        whatsAppAlerts = { whatsApp.alertsWanted() },
        onWhatsAppAlertsRefused = { whatsApp.alertsRefused() },
    )

    /** The phone's networks: on the home network, and when the default network changes. */
    private val networks = Networks(app)

    /**
     * Link picks the server's home network or Tailscale address by itself (contract 3.1): at
     * start, in front, on network changes and when the address in use can't be reached; never
     * while a call is answered, placed or connected (one that only rings has nothing joined yet).
     */
    val addressSelector: AddressSelector by lazy {
        AddressSelector(
            scope = scope,
            account = account,
            onHomeNetwork = networks::onHomeNetwork,
            callLive = { callManager.call.value.let { it != null && it.phase != CallPhase.RINGING && it.phase != CallPhase.ENDED } },
        )
    }

    /** Settings › Server address: switching between the server's home network and Tailscale addresses. */
    val addressChanger = AddressChanger(scope, account)

    /** Settings › Gateway (contract 4.10): the Link Gateway's state and the owner's changes. */
    val gateway: GatewayController = GatewayController(
        scope = scope,
        backend = { account.api()?.let(::ApiGatewayBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** Status (contract 4.11): Link's health, and the Pixel's signal bars in the top bars. */
    val status: StatusController = StatusController(
        scope = scope,
        backend = { account.api()?.let(::ApiStatusBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /**
     * The shared settings (docs/server-settings.md, section A): quiet hours, their Settings row,
     * screen and the keypad's mark. Read in front only; nothing runs in the background.
     */
    val settings: SettingsController = SettingsController(
        scope = scope,
        backend = { account.api()?.let(::ApiSettingsBackend) },
        onUnauthorized = { account.onUnauthorized() },
        voices = { voices.ids() },
        onRetentionShortened = ::refreshRetainedContent,
    )

    private fun refreshRetainedContent() {
        // Start a new read even if a pre-change response is still on its way.
        scope.launch { account.refreshRecents() }
        transcripts.retry()
        conversationSearch.state.value.query?.let { query ->
            conversationSearch.close()
            conversationSearch.onQuery(query)
        }
    }

    /** Link's activity log (contract 4.17): the Link tab's Activity and the Event log, read in front only. */
    val activity: ActivityController = ActivityController(
        scope = scope,
        backend = { account.api()?.let(::ApiActivityBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** Link › Server's App releases, Backups and Maintenance (contract 4.17). */
    val serverPage: ServerPageController = ServerPageController(
        scope = scope,
        backend = { account.api()?.let(::ApiServerPageBackend) },
        status = status.state,
        onUnauthorized = { account.onUnauthorized() },
    )

    /** The assistant's voices and their samples (contract 4.18), cached in the app's cache. */
    val voices: VoicesController = VoicesController(
        scope = scope,
        backend = { account.api()?.let(::ApiVoicesBackend) },
        dir = File(app.cacheDir, "voice-previews"),
        player = MediaVoicePlayer(),
        onUnauthorized = { account.onUnauthorized() },
    )

    /** The Gateway's logs and call timing (contract 4.10), read when their page opens. */
    val gatewayDiagnostics: GatewayDiagnosticsController = GatewayDiagnosticsController(
        scope = scope,
        backend = { account.api()?.let(::ApiGatewayDiagnosticsBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** The call's detail (contract 4.14): its transcript, in memory only while it shows. */
    val transcripts: TranscriptController = TranscriptController(
        scope = scope,
        backend = { account.api()?.let(::ApiTranscriptBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** The search's “In conversations” (POST /v1/history/search): in memory only while the search is open. */
    val conversationSearch: ConversationSearchController = ConversationSearchController(
        scope = scope,
        backend = { account.api()?.let(::ApiHistorySearchBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** Link › Link AI's status (GET /v1/ai/status), read when it shows. */
    val aiStatus: AiStatusController = AiStatusController(
        scope = scope,
        backend = { account.api()?.let(::ApiAiStatusBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** Link › Transcripts › Vocabulary: the names Link spells as written, in memory while it shows. */
    val vocabulary: VocabularyController = VocabularyController(
        scope = scope,
        backend = { account.api()?.let(::ApiVocabularyBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /**
     * Settings › Phones (docs/server-settings.md, section B): read and changed only after the
     * app's check, and locked again when the app goes to the background.
     */
    val phones: PhonesController = PhonesController(
        scope = scope,
        backend = { account.api()?.let(::ApiPhonesBackend) },
        onUnauthorized = { account.onUnauthorized() },
    )

    /** The shared favourites (contract 4.8), cached in app-private storage so they call offline. */
    val favourites: Favourites = Favourites(
        scope = scope,
        backend = { account.api()?.let(::ApiFavouritesBackend) },
        cache = FavouritesCache(File(app.noBackupFilesDir, "favourites.json"), diskWriter),
        onUnauthorized = { account.onUnauthorized() },
    )

    val messageNotifications = MessageNotifications(app, scope) { peer -> contacts.resolve(peer) }

    val messages: Messages = Messages(
        scope = scope,
        backend = { account.smsBackend() },
        marks = prefs.smsMarks,
        notifier = messageNotifications,
        onUnauthorized = { account.onUnauthorized() },
        onFullLoad = { deletes.loadedSms(it) },
    )

    val whatsAppNotifications = WhatsAppNotifications(app)

    /**
     * WhatsApp on Link (contract 4.20): shown only when the server has it. Its unsent texts (and
     * photos' captions) with their keys are sealed on disk until their outcome is known; everything
     * else, every photo included, is in memory.
     */
    val whatsApp: WhatsAppController = WhatsAppController(
        scope = scope,
        backend = { account.whatsAppBackend() },
        outbox = SealedWhatsAppOutbox(File(app.noBackupFilesDir, "whatsapp-outbox.bin"), KeystoreSecretBox("link.whatsapp.v1")) {
            account.credentials.value?.deviceId
        },
        notifier = whatsAppNotifications,
        titleOf = { chat -> WhatsAppView.title(chat, contacts) },
        onUnauthorized = { account.onUnauthorized() },
        onSupportChanged = { account.whatsAppAlertsChanged() },
        notifyAtStart = prefs.whatsAppNotify,
        saveNotify = { prefs.whatsAppNotify = it },
        seen = prefs.whatsAppSeenMark,
        suggestAtStart = prefs.whatsAppSuggest,
        saveSuggest = { prefs.whatsAppSuggest = it },
        suggestRenewAtStart = prefs.whatsAppSuggestRenew,
    )

    /** Swipe to delete in Recents and Messages (contract 4.6, 4.7): held for Undo, then sent. */
    val deletes: Deletes = Deletes(
        scope = scope,
        backend = { account.api()?.let(::ApiDeleteBackend) },
        records = DeleteFile(File(app.noBackupFilesDir, "deletes.json"), DiskWriter.IMMEDIATE),
        knownSms = { messages.state.value.messages.values },
        onGone = { kind, ids ->
            when (kind) {
                DeleteKind.HISTORY -> {
                    account.dropHistory(ids)
                    transcripts.onDeleted(ids)
                }
                DeleteKind.SMS -> messages.drop(ids)
            }
        },
        onUnauthorized = { account.onUnauthorized() },
    )

    private val dedupe = PushDedupe().apply { restore(prefs.dedupe, System.currentTimeMillis()) }

    val lineAlerts = LineAlerts(
        enrolled = { account.enrolled },
        dedupe = dedupe,
        saveDedupe = { prefs.dedupe = it },
        notifier = lineNotifications,
        marks = prefs.lineMarks,
    )

    /** `gateway.changed` pushes: every pairing and switch change of the Link Gateway, each its own notification. */
    val gatewayAlerts = GatewayAlerts(
        enrolled = { account.enrolled },
        dedupe = dedupe,
        saveDedupe = { prefs.dedupe = it },
        notifier = gatewayNotifications,
    )

    /** `server.changed` pushes: another phone changed quiet hours, battery care or the phones, each its own notification. */
    val serverAlerts = ServerAlerts(
        enrolled = { account.enrolled },
        dedupe = dedupe,
        saveDedupe = { prefs.dedupe = it },
        notifier = serverNotifications,
    )

    /** `assistant.message` pushes: the assistant took a message; one notification per call, opening its detail. */
    val assistantAlerts = AssistantAlerts(
        enrolled = { account.enrolled },
        dedupe = dedupe,
        saveDedupe = { prefs.dedupe = it },
        notifier = assistantNotifications,
    )

    val callManager: CallManager = CallManager(
        scope = scope,
        backend = { account.backend() },
        sip = sip,
        telecom = TelecomBridge(app, scope),
        host = AndroidCallHost(app, notifications),
        dedupe = dedupe,
        saveDedupe = { prefs.dedupe = it },
        listener = object : CallManager.Listener by account {
            override fun onSms(message: SmsMessage) = messages.onEvent(message)
            override fun onWhatsApp(event: WhatsAppEvent) = whatsApp.onEvent(event)
            override fun onStreamHello() {
                messages.refresh()
                whatsApp.onStreamHello()
                favourites.refresh()
                deletes.retry()
                settings.refresh()
                transcripts.onStreamHello()
                activity.onStreamHello()
            }
            override fun onFavourites(version: Long) = favourites.onEvent(version)
            override fun onDeleted(event: DeletedEvent) = deletes.onServerDeleted(event)
            override fun onSettings(version: Long) = settings.onEvent(version)
            override fun onTranscript(event: TranscriptEvent) {
                account.transcriptChanged(event.callId, event.state)
                transcripts.onEvent(event)
            }
            override fun onLiveShown(callId: String) = assistantAnswering.shown(callId)
            override fun onAssistantCallOver(callId: String) = assistantAnswering.over(callId)
        },
        contacts = contacts,
        fold = DisplayFoldMonitor(app),
        speakerWhenUnfolded = { prefs.speakerWhenUnfolded },
        speakerWhenHalfFolded = { prefs.speakerWhenHalfFolded },
        assistantAvailable = ::assistantAvailable,
        transcriptsOffered = ::transcriptsOffered,
        givenName = contacts::givenName,
        handoffAtStart = prefs.handoff,
        reroute = { addressSelector.choose() is AddressChoice.Switched },
    )

    /**
     * `assistant.answered` pushes (contract 5.7): “The assistant is answering …”, opening the
     * live view; not while that view already shows the call.
     */
    val assistantAnswering: AssistantAnswering = AssistantAnswering(
        enrolled = { account.enrolled },
        dedupe = dedupe,
        saveDedupe = { prefs.dedupe = it },
        notifier = answeringNotifications,
        call = { id -> (account.api() ?: throw IllegalStateException("signed out")).call(id) },
        contacts = contacts::resolve,
        liveShows = { id -> callManager.liveShows(id) },
    )

    /**
     * Send to the assistant (contract 4.16) is offered while Link says its assistant can take a
     * call: from its settings once read, else from the last answer this phone saw.
     */
    private fun assistantAvailable(): Boolean {
        val s = settings.state.value
        if (s.notFound) return false
        return s.settings?.receptionist?.available ?: prefs.assistantAvailable
    }

    /** The per-call Transcribe switch needs Link's transcripts (contract 4.14); assumed until Link says otherwise. */
    private fun transcriptsOffered(): Boolean {
        val s = settings.state.value
        if (s.notFound) return false
        return s.settings?.let { it.transcripts != null } ?: true
    }

    /** In-app updates from the call service (docs/android-app.md, "Updates"). */
    val updates = AppUpdates(app, scope, { account.api() }, callManager.call)

    /**
     * The caller a `call.incoming` push carries (contract 5.1), decrypted with
     * this phone's push key, and the contact for it: no network, so the call is
     * shown with the real number and name from the first moment. Null when the
     * push has no caller, the phone has no key yet, or it doesn't decrypt
     * (then the call shows “Link” until the number loads, as before, and the
     * phone asks for a new push key at its next refresh).
     * Runs on the FCM handler's thread; never logs the number or the name.
     */
    fun pushCaller(msg: PushMessage): PushCaller? {
        val number = account.decryptCaller(msg) ?: return null
        // One lookup for the name and the photo's URI (the index once it has loaded).
        val contact = if (number.isEmpty()) null else contacts.lookupCold(number)
        // Into memory now, while this thread may block: the ringing notification and screen show it at once.
        if (contact != null) photos.prefetch(number, contact)
        return PushCaller(number, contact?.match)
    }

    /**
     * A `server.changed` push (on the FCM handler's thread): the notice, once, for a change
     * this app has words for; and a reload of the settings in any case, on the main thread.
     * A phone notice may be about this phone (`phone_disabled` and `phone_removed` reach the
     * phone they are about): it reads itself again, so a removed phone signs out at once (its
     * notice stays) and a disabled one shows it is paused; an open Phones list and Status
     * read again. Battery care changes what Status says about the Pixel.
     */
    fun onServerChangedPush(msg: PushMessage) {
        serverAlerts.onPush(msg)
        if (!account.enrolled) return
        val change = msg.serverChange.orEmpty()
        scope.launch {
            settings.refresh()
            if (ServerAlerts.aboutPhones(change)) {
                phones.onServerChanged()
                status.refresh()
                account.refreshDevice()
            }
            if (ServerAlerts.aboutBatteryCare(change)) status.refresh()
            // Every change is in the activity log: the Link tab shows it at once.
            if (foreground) activity.refresh()
        }
    }

    /**
     * An `assistant.message` push (contract 5.6, on the FCM handler's thread): the notice, once
     * per call, and the history read again so the message is there when it opens.
     */
    fun onAssistantMessagePush(msg: PushMessage) {
        if (assistantAlerts.onPush(msg) == null) return
        scope.launch { account.refreshRecentsSoon() }
    }

    /**
     * An `assistant.answered` push (contract 5.7), on the FCM handler's thread: it waits for the
     * call's caller (at most a few seconds) so the notification names them.
     */
    fun onAssistantAnsweredPush(msg: PushMessage) {
        runBlocking { assistantAnswering.onPush(msg) }
    }

    /** An `sms.received` push, handled once per message id (contract section 5). */
    fun onSmsPush(msg: PushMessage) {
        val messageId = msg.messageId ?: return
        val first = dedupe.firstTime(msg.dedupeKey, System.currentTimeMillis())
        if (!first) return
        prefs.dedupe = dedupe.snapshot()
        messages.onPush(messageId)
    }

    /**
     * A `whatsapp.received` push (contract 5.8, on the FCM handler's thread), once per chat and
     * time: the changes are read on the main thread, then the chat's notification. Never rings.
     */
    fun onWhatsAppPush(push: WhatsAppPush) {
        if (!account.enrolled) return
        if (!dedupe.firstTime(push.dedupeKey, System.currentTimeMillis())) return
        prefs.dedupe = dedupe.snapshot()
        scope.launch { whatsApp.onPush(push) }
    }

    fun start() {
        notifications.createChannels()
        messageNotifications.createChannel()
        whatsAppNotifications.createChannel()
        lineNotifications.createChannel()
        gatewayNotifications.createChannel()
        serverNotifications.createChannel()
        assistantNotifications.createChannel()
        answeringNotifications.createChannel()
        contacts.onChanged = { callManager.contactsChanged() }
        updates.start()
        // A phone can be paused on another device while this inbox is on screen.
        // The device stream and the authenticated self check both update line.disabled.
        scope.launch {
            account.line.map { it.disabled }.distinctUntilChanged().collect { disabled ->
                if (disabled) whatsApp.onDeviceDisabled()
                else if (account.enrolled && whatsApp.state.value.disabled) whatsApp.refresh()
            }
        }
        // Link's settings decide the ringing call's Assistant button and Transcribe switch.
        scope.launch {
            settings.state.map { s -> Triple(s.notFound, s.settings?.receptionist?.available, s.settings?.transcripts != null) }
                .distinctUntilChanged()
                .collect { (notFound, available, _) ->
                    if (notFound) prefs.assistantAvailable = false
                    else if (available != null) prefs.assistantAvailable = available
                    // A Link that says its assistant can take a call has the hand-off routes; false
                    // or absent says nothing (an older Link sends no `available`), and call views decide.
                    if (notFound) callManager.handoffKnown(false) else if (available == true) callManager.handoffKnown(true)
                    callManager.offersChanged()
                }
        }
        // What the call manager learns of the hand-off routes is kept for the next start.
        scope.launch { callManager.handoff.collect { prefs.handoff = it } }
        // The server's address (contract 3.1): chosen at start (also when a push started the app),
        // on network changes, and again when a live call ends if it was held back.
        networks.watch { addressSelector.networkChanged() }
        if (account.enrolled) addressSelector.request()
        scope.launch {
            callManager.call.map { it != null && it.phase != CallPhase.RINGING && it.phase != CallPhase.ENDED }
                .distinctUntilChanged()
                .collect { live -> if (!live) addressSelector.callEnded() }
        }
        runCatching { push.init() }
        // Databases an older build's Linphone left behind (docs/android-app.md section 9).
        scope.launch(Dispatchers.IO) {
            val removed = OldLinphoneFiles.remove(app.filesDir)
            if (removed > 0) Log.i("LinkSip", "removed $removed old Linphone files")
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                foreground = true
                callManager.setForeground(account.enrolled)
                messages.foreground = true
                whatsApp.setForeground(account.enrolled)
                settings.setForeground(true)
                if (account.enrolled) addressSelector.request()
                account.refresh()
                if (account.enrolled) {
                    messages.refresh()
                    contacts.refresh()
                    favourites.refresh()
                    deletes.retry()
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                foreground = false
                callManager.setForeground(false)
                messages.foreground = false
                whatsApp.setForeground(false)
                settings.setForeground(false)
                // The app went away: a delete held for Undo is sent now, and queued cache writes finish.
                deletes.commitNow()
                diskWriter.flush()
            }
        })
    }
}
