package nl.digitalpals.link.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nl.digitalpals.link.AppGraph
import nl.digitalpals.link.BuildConfig
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.HistoryAssistant
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.WhatsAppState
import nl.digitalpals.link.call.CallNotifications
import nl.digitalpals.link.contacts.PickPhoneNumber
import nl.digitalpals.link.domain.ActivityRules
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.BubbleAction
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallbackRules
import nl.digitalpals.link.domain.Contact
import nl.digitalpals.link.domain.ContactIndex
import nl.digitalpals.link.domain.ContactNumber
import nl.digitalpals.link.domain.ContactNumberEntry
import nl.digitalpals.link.domain.ContactSearch
import nl.digitalpals.link.domain.FavouriteChange
import nl.digitalpals.link.domain.FavouriteTile
import nl.digitalpals.link.domain.FavouritesRules
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.LinkHealth
import nl.digitalpals.link.domain.LinkTiles
import nl.digitalpals.link.domain.NumberCheck
import nl.digitalpals.link.domain.NumberRules
import nl.digitalpals.link.domain.PasteNumber
import nl.digitalpals.link.domain.People
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.PhonesRules
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.domain.RecentsRules
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.domain.ServerPageRules
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.domain.WhatsAppChatRow
import nl.digitalpals.link.domain.WhatsAppLaneLine
import nl.digitalpals.link.domain.WhatsAppRules
import nl.digitalpals.link.domain.WhatsAppView
import nl.digitalpals.link.domain.StatusRules
import nl.digitalpals.link.domain.SuggestedFavourite
import nl.digitalpals.link.domain.ThreadItem
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.domain.AiRules
import nl.digitalpals.link.domain.ConversationSearchRules
import nl.digitalpals.link.domain.SummaryActionRules
import java.time.ZonedDateTime
import nl.digitalpals.link.domain.VocabularyRules
import nl.digitalpals.link.store.Credentials
import nl.digitalpals.link.store.FavouriteResult
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.store.PhoneAsk
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.store.StatusState
import nl.digitalpals.link.store.TranscriptView
import nl.digitalpals.link.store.VocabularyView
import nl.digitalpals.link.ui.theme.ColourChoice
import nl.digitalpals.link.update.rememberUpdateHooks

/**
 * What's open over the tabs on the cover screen, and in the right pane unfolded:
 * a small back stack (contacts design README section 1). Saved as strings, so it
 * survives folding, unfolding and the process being recreated.
 */
internal sealed interface Opened {
    /** A person page: a contact by id, else the page of [number] (also the fallback when the contact goes). */
    data class Person(val contactId: Long?, val number: String?) : Opened

    data class Conversation(val peer: String) : Opened

    data object NewMessage : Opened

    /** A WhatsApp chat, by Link's opaque id (never a number or a name). */
    data class WaChat(val chatId: String) : Opened

    /**
     * A first WhatsApp message to a number Link looked up on the person's tap, or opened from its
     * row: for the linked account [account] (its `linked_at`), so it never shows on another link.
     */
    data class WaNew(val to: String, val account: String) : Opened

    /** Messages › WhatsApp: the link's page and settings. */
    data object WaPage : Opened

    /** The keypad, from the Dial button (unfolded it is also the right pane while nothing is open). */
    data object Keypad : Opened

    data object Settings : Opened

    enum class Local(val title: String) : Opened {
        CONNECTION("Connection"), RINGING("Ringing & audio"), APP("App preferences")
    }

    /** Settings › Pixel Gateway. */
    data object Gateway : Opened

    /** Status: from the Link tab's health card (unfolded also its right pane while nothing is open). */
    data object Status : Opened

    /** Settings › Quiet hours, or from the keypad's mark. */
    data object QuietHours : Opened

    /** Settings › Manage phones, behind the app's check. */
    data object Phones : Opened

    /** Settings › Link server. */
    data object Server : Opened

    /** Settings › Assistant. */
    data object Assistant : Opened

    /** Settings › Transcripts. */
    data object Transcripts : Opened

    /** Settings › Link AI. */
    data object Ai : Opened

    /** A call's detail: its summary and transcript (contract 4.14), from Calls or a person page. */
    data class Transcript(val callId: String) : Opened

    /** Settings › Transcripts › Vocabulary. */
    data object Vocabulary : Opened

    data object EditFavourites : Opened

    data object AddFavourite : Opened

    /** Link server › Event log, or the Link tab's Activity › All. */
    data object EventLog : Opened

    /** Link server › App releases. */
    data object AppReleases : Opened

    /** Link server › Backups. */
    data object Backups : Opened

    /** Link Gateway › Gateway logs, after Send logs. */
    data object GatewayLogs : Opened

    /** Link Gateway › Call timing. */
    data object CallTiming : Opened

    companion object {
        fun encode(o: Opened): String = when (o) {
            is Person -> "p|${o.contactId ?: ""}|${o.number.orEmpty()}"
            is Conversation -> "c|${o.peer}"
            NewMessage -> "n"
            is WaChat -> "wa|${o.chatId}"
            is WaNew -> "wn|${o.to}|${o.account}"
            WaPage -> "wp"
            Keypad -> "k"
            Settings -> "s"
            is Local -> "local|${o.name}"
            Gateway -> "g"
            Status -> "t"
            QuietHours -> "q"
            Phones -> "m"
            Server -> "v"
            Assistant -> "r"
            Transcripts -> "y"
            Ai -> "z"
            is Transcript -> "x|${o.callId}"
            Vocabulary -> "w"
            EditFavourites -> "e"
            AddFavourite -> "a"
            EventLog -> "l"
            AppReleases -> "u"
            Backups -> "b"
            GatewayLogs -> "o"
            CallTiming -> "i"
        }

        fun decode(s: String): Opened? = when {
            s.startsWith("p|") -> s.split("|", limit = 3).let { p ->
                Person(p.getOrNull(1)?.toLongOrNull(), p.getOrNull(2)?.takeIf { it.isNotEmpty() })
            }
            s.startsWith("c|") -> Conversation(s.substring(2))
            s == "n" -> NewMessage
            s.startsWith("wa|") -> s.substring(3).takeIf(WhatsAppRules::isChatId)?.let(::WaChat)
            // Without its account (saved by an older build) it can't be told whose it was: it stays closed.
            s.startsWith("wn|") -> s.split("|", limit = 3).let { p ->
                val to = p.getOrNull(1)?.takeIf(WhatsAppRules::validE164)
                val account = p.getOrNull(2)?.takeIf { it.isNotBlank() }
                if (to != null && account != null) WaNew(to, account) else null
            }
            s == "wp" -> WaPage
            s == "k" -> Keypad
            // Restore the old This phone sheet to the directory containing all its controls.
            s == "h" || s == "s" -> Settings
            s.startsWith("local|") -> Local.entries.find { it.name == s.substringAfter('|') }
            s == "g" -> Gateway
            s == "t" -> Status
            s == "q" -> QuietHours
            s == "m" -> Phones
            s == "v" -> Server
            s == "r" -> Assistant
            s == "y" -> Transcripts
            s == "z" -> Ai
            s.startsWith("x|") -> Transcript(s.substring(2))
            s == "w" -> Vocabulary
            s == "e" -> EditFavourites
            s == "a" -> AddFavourite
            s == "l" -> EventLog
            s == "u" -> AppReleases
            s == "b" -> Backups
            s == "o" -> GatewayLogs
            s == "i" -> CallTiming
            else -> null
        }

        val SAVER: Saver<List<Opened>, ArrayList<String>> = Saver(
            save = { ArrayList(it.map(::encode)) },
            restore = { it.mapNotNull(::decode) },
        )

        /** The Link tab's pages: picking another tab closes them. */
        val LINK_PAGES: Set<Opened> = setOf(Gateway, Status, QuietHours, Phones, Server, Assistant, Transcripts, Ai, Vocabulary, EventLog, AppReleases, Backups, GatewayLogs, CallTiming)
    }
}

/** Switching settings replaces the whole detail path, including any unlocked phone or account page. */
internal fun settingsStack(stack: List<Opened>, page: Opened?): List<Opened> =
    stack.takeWhile { it != Opened.Settings } + Opened.Settings + listOfNotNull(page)

/** Back keeps the directory on the cover, and leaves both panes together on the inner screen. */
internal fun popPage(stack: List<Opened>, twoPane: Boolean): List<Opened> {
    val parent = stack.dropLast(1)
    return if (twoPane && parent.lastOrNull() == Opened.Settings) parent.dropLast(1) else parent
}

/**
 * What a row of the WhatsApp lane opens: its chat, or (for the linked account [account]) its
 * first message as it is, with no lookup and nothing sent.
 */
internal fun whatsAppRowOpens(row: WhatsAppChatRow, account: String?): Opened? =
    row.to?.let { to -> account?.let { Opened.WaNew(to, it) } } ?: row.chatId?.let(Opened::WaChat)

/**
 * What stays open when WhatsApp on this phone goes from the account [was] to [now]
 * ([whatsAppAccount]): the old account's chats and every first message written for another
 * account close; the rest stays.
 */
internal fun whatsAppStackAfter(stack: List<Opened>, was: String?, now: String?): List<Opened> =
    stack.filterNot { (was != null && it is Opened.WaChat) || (it is Opened.WaNew && it.account != now) }

/** Two person pages are the same page: the same contact, or for a number's page the same number. */
internal fun samePerson(a: Opened.Person, b: Opened.Person): Boolean =
    if (a.contactId != null || b.contactId != null) a.contactId == b.contactId
    else ContactNumber.key(a.number.orEmpty()) == ContactNumber.key(b.number.orEmpty())

/** What Back does on Home, first to last: close what's open, close the search, go to Calls. */
internal enum class HomeBack { PAGE, SEARCH, CALLS }

/** Back on Home: what's open ([top]), then an open search, then (cover screen) the Calls tab; null leaves Link. */
internal fun homeBack(top: Opened?, searchOpen: Boolean, twoPane: Boolean, tab: HomeTab): HomeBack? = when {
    top != null -> HomeBack.PAGE
    searchOpen -> HomeBack.SEARCH
    !twoPane && tab != HomeTab.CALLS -> HomeBack.CALLS
    else -> null
}

/** The dialogs and sheets that can show over Home, in the order they win: one at a time. */
internal enum class HomeOverlay { DIALOG, ADDRESS, UPDATE, GATEWAY_COMMAND, RESTART, VOICES, REMOVE_GATEWAY, QUIET_TIME, PHONE_ASK, TRANSCRIPT_EDIT, SUMMARY_ASK, RETENTION, SUGGEST, TILE_EDITOR, SHEET }

/** What asks for an overlay over Home now, as plain facts. */
internal data class OverlayAsks(
    /** Sign out, signed out elsewhere, or the licences. */
    val dialog: Boolean = false,
    val address: Boolean = false,
    val update: Boolean = false,
    val gatewayCommand: Boolean = false,
    val restart: Boolean = false,
    val voices: Boolean = false,
    val removeGateway: Boolean = false,
    val quietTime: Boolean = false,
    val phoneAsk: Boolean = false,
    /** A transcript turn's editor. */
    val transcriptEdit: Boolean = false,
    /** A summary action's confirmation (Link AI). */
    val summaryAsk: Boolean = false,
    /** Link AI: shortening how long notes are kept. */
    val retention: Boolean = false,
    val tileEditor: Boolean = false,
    val suggest: Boolean = false,
    /** A long-press sheet. */
    val sheet: Boolean = false,
)

/**
 * The overlay that shows: a page's own (the Gateway's command and Remove, the server's restart,
 * the assistant's voices, quiet hours' time, Phones' ask) only while that page is on top ([top]),
 * the dashboard editor and suggestion prompt only in App preferences. Back and the scrim dismiss exactly this one, so one
 * left over under another page never takes their tap.
 */
internal fun homeOverlay(a: OverlayAsks, top: Opened?): HomeOverlay? = when {
    a.dialog -> HomeOverlay.DIALOG
    a.address -> HomeOverlay.ADDRESS
    a.update -> HomeOverlay.UPDATE
    a.gatewayCommand && top == Opened.Gateway -> HomeOverlay.GATEWAY_COMMAND
    a.restart && top == Opened.Server -> HomeOverlay.RESTART
    a.voices && top == Opened.Assistant -> HomeOverlay.VOICES
    a.removeGateway && top == Opened.Gateway -> HomeOverlay.REMOVE_GATEWAY
    a.quietTime && top == Opened.QuietHours -> HomeOverlay.QUIET_TIME
    a.phoneAsk && top == Opened.Phones -> HomeOverlay.PHONE_ASK
    a.transcriptEdit && top is Opened.Transcript -> HomeOverlay.TRANSCRIPT_EDIT
    a.summaryAsk && top is Opened.Transcript -> HomeOverlay.SUMMARY_ASK
    a.retention && top == Opened.Ai -> HomeOverlay.RETENTION
    a.suggest && top == Opened.Local.APP -> HomeOverlay.SUGGEST
    a.tileEditor && top == Opened.Local.APP -> HomeOverlay.TILE_EDITOR
    a.sheet -> HomeOverlay.SHEET
    else -> null
}

/** The long-press sheets: a favourite (board 2), or a number in Recents or Messages (board 5). */
private sealed interface Sheet {
    data class Favourite(val tile: FavouriteTile) : Sheet

    data class Number(val number: String, val title: String, val subtitle: String?, val avatar: AvatarSpec) : Sheet
}

private const val NOTICE_MS = 4_000L
private const val NO_NUMBER_TO_PASTE = "No number to paste"
private const val OFFLINE_NOTICE = "Can't reach the Link server. Favourites can't change now."
private val SAVED_TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

/** The search finds at most this many calls and conversations (people have their own limit). */
private const val SEARCH_ROWS = 20

/**
 * New message's two lanes (design B): each keeps its own recipient, and Texts' [text] stays with
 * the Texts recipient it was written for. Typing in To changes only the lane shown; a pick, an
 * `sms:` link or “Send a text instead” gives Texts another recipient through [textTo]. Nothing
 * moves between the lanes by itself.
 */
internal data class NewMessageDraft(
    val lane: MessageLane = MessageLane.TEXTS,
    val textsTo: String = "",
    val text: String = "",
    /** WhatsApp's recipient, looked up on Next; WhatsApp has no composer here. */
    val waTo: String = "",
) {
    fun to(shown: MessageLane): String = if (shown == MessageLane.WHATSAPP) waTo else textsTo

    fun typed(shown: MessageLane, to: String): NewMessageDraft = if (shown == MessageLane.WHATSAPP) copy(waTo = to) else copy(textsTo = to)

    /**
     * Texts' recipient becomes [to]. A draft written for another whole number goes to [park]
     * (that person's own conversation draft) and the composer starts empty; a draft without a
     * recipient yet, or with part of one (a suggestion picked while typing), stays.
     */
    fun textTo(to: String, park: (peer: String, text: String) -> Unit): NewMessageDraft {
        val was = whole(textsTo)
        val next = whole(to)
        if (text.isBlank() || was == null || (next != null && ContactNumber.key(was) == ContactNumber.key(next))) return copy(textsTo = to)
        park(was, text)
        return copy(textsTo = to, text = "")
    }

    /** WhatsApp found the number and its chat opens: Texts keeps its own recipient and draft. */
    fun lookedUp(): NewMessageDraft = copy(waTo = "")

    /**
     * WhatsApp on Link ended for this phone (another account, an unlink, a paused phone, a server
     * without it): its recipient goes; Texts keeps its own recipient and draft.
     */
    fun withoutWhatsApp(): NewMessageDraft = copy(waTo = "")

    fun sent(): NewMessageDraft = copy(textsTo = "", text = "")

    override fun toString(): String = "NewMessageDraft(lane=$lane, text=${text.length})"

    companion object {
        private fun whole(to: String): String? = (SmsRules.recipient(to) as? NumberCheck.Allowed)?.e164

        val Saver: Saver<NewMessageDraft, Any> = listSaver(
            save = { listOf(it.lane.name, it.textsTo, it.text, it.waTo) },
            restore = { l ->
                NewMessageDraft(MessageLane.entries.firstOrNull { it.name == l.getOrNull(0) } ?: MessageLane.TEXTS, l.getOrElse(1) { "" }, l.getOrElse(2) { "" }, l.getOrElse(3) { "" })
            },
        )
    }
}

/**
 * One draft per conversation, kept outside Compose state: a conversation's composer
 * holds its own text and writes it here as it changes, so typing never recomposes
 * [HomeRoute], and the text is back when the conversation opens again. Saved (with the
 * screen's state) as a flat list: peer, text, peer, text…
 */
internal class Drafts {
    private val map = HashMap<String, String>()

    operator fun get(peer: String): String = map[peer].orEmpty()

    operator fun set(peer: String, text: String) {
        if (text.isEmpty()) map.remove(peer) else map[peer] = text
    }

    companion object {
        val Saver: Saver<Drafts, Any> = listSaver(
            save = { d -> buildList { d.map.forEach { (k, v) -> add(k); add(v) } } },
            restore = { flat -> Drafts().apply { for (i in 0 until flat.size - 1 step 2) map[flat[i]] = flat[i + 1] } },
        )
    }
}

/**
 * The signed-in home (docs/design/android-design-b): Calls · Messages · Contacts · Link on the
 * cover screen with the floating tab bar, two panes at the fold unfolded, and what's open on top
 * ([Opened]). All screens get plain state and lambdas from here.
 */
@Composable
internal fun HomeRoute(
    activity: MainActivity,
    graph: AppGraph,
    vm: MainViewModel,
    credentials: Credentials,
    onFixPermissions: () -> Unit,
) {
    val account = graph.account
    val calls = graph.callManager
    val line by account.line.collectAsStateWithLifecycle()
    val recents by account.recents.collectAsStateWithLifecycle()
    val call by calls.call.collectAsStateWithLifecycle()
    // Link can change one call's Transcribe (contract 4.14): the keypad's chip shows only then.
    val handoff by calls.handoff.collectAsStateWithLifecycle()
    val addressChange by graph.addressChanger.state.collectAsStateWithLifecycle()
    val fav by graph.favourites.state.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val twoPane = windowWidth >= TwoPaneMinWidth
    val hingeX = if (twoPane) rememberHingeX(activity) else null

    var tab by rememberSaveable { mutableStateOf(HomeTab.CALLS) }
    var stack by rememberSaveable(stateSaver = Opened.SAVER) { mutableStateOf(emptyList<Opened>()) }
    val top = stack.lastOrNull()
    val settingsIndex = stack.indexOf(Opened.Settings)
    val inSettings = settingsIndex >= 0
    val directoryVisible = inSettings && (twoPane || top == Opened.Settings)
    var settingsQuery by rememberSaveable(inSettings) { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var refusal by rememberSaveable { mutableStateOf<String?>(null) }
    var missedOnly by rememberSaveable { mutableStateOf(false) }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPlace by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingTranscribe by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // The keypad's Transcribe chip (contract 4.14): null follows the setting; one call only.
    var transcribeChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // One search for Calls, Messages and Contacts.
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var addQuery by rememberSaveable { mutableStateOf("") }
    var cardDismissed by remember { mutableStateOf(graph.prefs.contactsCardDismissed) }
    var speakerWhenUnfolded by remember { mutableStateOf(graph.prefs.speakerWhenUnfolded) }
    var speakerWhenHalfFolded by remember { mutableStateOf(graph.prefs.speakerWhenHalfFolded) }
    var tiles by remember { mutableStateOf(LinkTiles.parse(graph.prefs.linkTiles)) }
    var tileEditor by rememberSaveable { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    // The Quiet hours screen's time picker: which time it sets, while it shows.
    var quietPicker by rememberSaveable { mutableStateOf<QuietTime?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(NOTICE_MS)
            notice = null
        }
    }
    // Rows keep their dots while Calls is open: the marker is taken when it opens (README section 6).
    var shownSeen by remember { mutableStateOf(recents.seenUpTo) }
    var recentsWasVisible by remember { mutableStateOf(false) }
    var system by remember { mutableStateOf(SystemAccess.granted(activity)) }
    LifecycleResumeEffect(Unit) {
        system = SystemAccess.granted(activity)
        onPauseOrDispose { }
    }

    val contacts by graph.contacts.index.collectAsStateWithLifecycle()
    // Just enrolled (the app's foreground start reads the address book otherwise).
    LaunchedEffect(credentials.deviceId) { if (!graph.contacts.index.value.loaded) graph.contacts.refresh() }

    fun push(o: Opened) {
        stack = stack.filterNot { it == o } + o
    }
    fun leaveSettings() {
        if (inSettings) stack = stack.take(settingsIndex)
    }
    fun pop() {
        stack = popPage(stack, twoPane)
    }
    fun openSettings(page: Opened? = null, replace: Boolean = false) {
        val initial = page ?: if (twoPane) {
            if (graph.settings.state.value.available) Opened.QuietHours else Opened.Local.CONNECTION
        } else null
        stack = settingsStack(if (replace) emptyList() else stack, initial)
    }
    // A cover-screen directory may be unfolded while open.
    LaunchedEffect(twoPane, top) {
        if (twoPane && stack.lastOrNull() == Opened.Settings) openSettings()
    }
    fun closeAll() {
        stack = emptyList()
    }

    /** From a list: what's open becomes [o] (unfolded, it replaces the right pane). */
    fun show(o: Opened) {
        stack = listOf(o)
    }

    /** A notification opens the same detail, with Settings over the Link tab. */
    fun showOnLink(o: Opened) {
        tab = HomeTab.LINK
        openSettings(o, replace = true)
    }

    /** The Dial button: the keypad (unfolded it is the right pane once nothing else is open). */
    fun openKeypad() {
        if (tab == HomeTab.LINK) tab = HomeTab.CALLS
        if (twoPane) closeAll() else show(Opened.Keypad)
    }

    fun closeSearch() {
        searching = false
        query = ""
    }

    /** A person page: back to it when it is already open underneath, else on top. */
    fun openPerson(contactId: Long?, number: String?, fromList: Boolean) {
        val id = contactId ?: number?.let { contacts.contactFor(it)?.id }
        val page = Opened.Person(id, number)
        val at = stack.indexOfFirst { it is Opened.Person && samePerson(it, page) }
        stack = when {
            fromList -> listOf(page)
            at >= 0 -> stack.take(at + 1)
            else -> stack + page
        }
    }

    // ---- Messages (docs/sms.md section 5) ----
    val messages = graph.messages
    val sms by messages.state.collectAsStateWithLifecycle()
    // Swipe to delete: what is deleted (held for Undo, being sent, or not yet gone from the server) is left out everywhere.
    val deletes = graph.deletes
    val deleting by deletes.state.collectAsStateWithLifecycle()
    val entries = remember(recents.entries, deleting.hidden) { deleting.hidden.history(recents.entries) }
    val smsMessages = remember(sms.messages, deleting.hidden) { deleting.hidden.sms(sms.messages) }
    // The app or this screen goes away (not a rotation or a fold): what waits for Undo is sent now.
    DisposableEffect(Unit) { onDispose { if (!activity.isChangingConfigurations) deletes.commitNow() } }
    // One draft per conversation: switching conversations keeps each one's text.
    val drafts = rememberSaveable(credentials.deviceId, saver = Drafts.Saver) { Drafts() }
    var newMsg by rememberSaveable(stateSaver = NewMessageDraft.Saver) { mutableStateOf(NewMessageDraft()) }
    var newToError by rememberSaveable { mutableStateOf<String?>(null) }

    // ---- WhatsApp (contract 4.20): its own lane beside Texts, only when the server has it ----
    val whatsApp = graph.whatsApp
    val wa by whatsApp.state.collectAsStateWithLifecycle()
    var lane by rememberSaveable { mutableStateOf(MessageLane.WHATSAPP) }
    var confirmSuggest by remember(top, wa.shown) { mutableStateOf(false) }
    val waGuard = rememberWhatsAppGuard(activity)
    val home = ServerAddress.kindOf(credentials.apiBase) == ServerAddress.Kind.HOME
    // A server without WhatsApp (or a sign-out): what was open of it closes, and New message's WhatsApp number goes.
    LaunchedEffect(wa.shown) {
        if (!wa.shown) {
            stack = stack.filterNot { it is Opened.WaChat || it is Opened.WaNew || it == Opened.WaPage }
            newMsg = newMsg.withoutWhatsApp()
        }
    }
    // The linked account WhatsApp on this phone belongs to. Another account, an unlink, a server
    // without WhatsApp or a sign-out closes the old one's chats and first messages, forgets New
    // message's WhatsApp number and its lookup, and an unlock still on its way does nothing.
    var waAccountHeld by rememberSaveable { mutableStateOf<String?>(null) }
    val waAccount = whatsAppAccount(waAccountHeld, wa)
    LaunchedEffect(waAccount) {
        val was = waAccountHeld
        if (waAccount == was) return@LaunchedEffect
        waAccountHeld = waAccount
        waGuard.end()
        stack = whatsAppStackAfter(stack, was, waAccount)
        newMsg = newMsg.withoutWhatsApp()
        whatsApp.clearLookup()
    }
    // A phone paused in Link: no WhatsApp number or lookup stays, and no unlock on its way acts.
    LaunchedEffect(wa.disabled) {
        if (wa.disabled) {
            waGuard.end()
            newMsg = newMsg.withoutWhatsApp()
            whatsApp.clearLookup()
        }
    }
    // The background ends an unlock on its way (Resume from a chat or the lane).
    LockOnStop(activity) { waGuard.end() }

    /** A conversation: from a list it replaces what's open; from a page it goes on top; after a send it replaces New message. */
    fun openConversation(peer: String, fromList: Boolean) {
        val c = Opened.Conversation(peer)
        val at = stack.indexOf(c)
        stack = when {
            fromList -> listOf(c)
            top == Opened.NewMessage -> stack.dropLast(1).filterNot { it == c } + c
            at >= 0 -> stack.take(at + 1)
            else -> stack + c
        }
    }

    /** A draft New message wrote for someone else goes to their own conversation, and says so. */
    fun parkDraft(peer: String, text: String) {
        drafts[peer] = WhatsAppView.moveToSms(text, drafts[peer])
        notice = "Your draft to ${SmsRules.title(peer, contacts)} stays in that conversation."
    }

    // Unfolded, the keypad is the right pane already: its page from the cover screen gives way.
    LaunchedEffect(twoPane) { if (twoPane && Opened.Keypad in stack) stack = stack.filterNot { it == Opened.Keypad } }
    val dial = activity.pendingDial
    LaunchedEffect(dial) {
        if (dial == null) return@LaunchedEffect
        activity.pendingDial = null
        input = keypadInput(dial)
        refusal = null
        selectedId = null
        openKeypad()
    }
    // Line notices open the connection checks directly.
    val openThisPhone = activity.pendingThisPhone
    LaunchedEffect(openThisPhone) {
        if (!openThisPhone) return@LaunchedEffect
        activity.pendingThisPhone = false
        openSettings(Opened.Local.CONNECTION, replace = true)
    }
    // A Gateway notice: Settings › Pixel Gateway, Back returns to the Link tab.
    val openGateway = activity.pendingGateway
    LaunchedEffect(openGateway) {
        if (!openGateway) return@LaunchedEffect
        activity.pendingGateway = false
        showOnLink(Opened.Gateway)
    }
    // A quiet hours notice: Settings › Quiet hours.
    val openQuietHours = activity.pendingQuietHours
    LaunchedEffect(openQuietHours) {
        if (!openQuietHours) return@LaunchedEffect
        activity.pendingQuietHours = false
        showOnLink(Opened.QuietHours)
    }
    // A phone notice: Settings › Manage phones (it asks for the check first).
    val openPhones = activity.pendingPhones
    LaunchedEffect(openPhones) {
        if (!openPhones) return@LaunchedEffect
        activity.pendingPhones = false
        showOnLink(Opened.Phones)
    }
    // A transcripts notice: Settings › Transcripts, where the switch is.
    val openTranscripts = activity.pendingTranscripts
    LaunchedEffect(openTranscripts) {
        if (!openTranscripts) return@LaunchedEffect
        activity.pendingTranscripts = false
        showOnLink(Opened.Transcripts)
    }
    // An assistant settings notice: Settings › Assistant.
    val openAssistant = activity.pendingAssistant
    LaunchedEffect(openAssistant) {
        if (!openAssistant) return@LaunchedEffect
        activity.pendingAssistant = false
        showOnLink(Opened.Assistant)
    }
    val openAi = activity.pendingAi
    LaunchedEffect(openAi) {
        if (!openAi) return@LaunchedEffect
        activity.pendingAi = false
        showOnLink(Opened.Ai)
    }
    // A server restart notice: Settings › Link server, where Maintenance is.
    val openServer = activity.pendingServer
    LaunchedEffect(openServer) {
        if (!openServer) return@LaunchedEffect
        activity.pendingServer = false
        showOnLink(Opened.Server)
    }
    // An assistant message notice: the call's detail over Calls, Back returns to Calls.
    val openCallDetail = activity.pendingCallDetail
    LaunchedEffect(openCallDetail) {
        if (openCallDetail == null) return@LaunchedEffect
        activity.pendingCallDetail = null
        tab = HomeTab.CALLS
        account.refreshRecentsSoon()
        stack = listOf(Opened.Transcript(openCallDetail))
    }
    val openRecents = activity.pendingRecents
    LaunchedEffect(openRecents) {
        if (!openRecents) return@LaunchedEffect
        activity.pendingRecents = false
        tab = HomeTab.CALLS
        closeAll()
    }
    val openMessages = activity.pendingMessages
    LaunchedEffect(openMessages) {
        if (openMessages == null) return@LaunchedEffect
        activity.pendingMessages = null
        tab = HomeTab.MESSAGES
        lane = MessageLane.TEXTS
        if (openMessages.isEmpty()) closeAll() else openConversation(openMessages, fromList = true)
    }
    // A WhatsApp notification: the chat in the WhatsApp lane (the lane alone without a chat).
    val openWhatsApp = activity.pendingWhatsApp
    LaunchedEffect(openWhatsApp) {
        if (openWhatsApp == null) return@LaunchedEffect
        activity.pendingWhatsApp = null
        tab = HomeTab.MESSAGES
        lane = MessageLane.WHATSAPP
        if (openWhatsApp.isEmpty()) closeAll() else show(Opened.WaChat(openWhatsApp))
    }
    val compose = activity.pendingCompose
    LaunchedEffect(compose) {
        if (compose == null) return@LaunchedEffect
        activity.pendingCompose = null
        tab = HomeTab.MESSAGES
        // An sms: link is a text: never WhatsApp.
        show(Opened.NewMessage)
        // A draft to another number isn't carried over: one for a whole number stays with that person.
        val was = newMsg
        val next = was.copy(lane = MessageLane.TEXTS).textTo(keypadInput(compose.number), ::parkDraft)
        newMsg = next.copy(text = compose.draft(was.textsTo, next.text))
        newToError = null
    }

    // The Settings directory replaces the tab list even on the unfolded screen.
    val listShown = !inSettings && (twoPane || top == null)
    val recentsVisible = resumed && tab == HomeTab.CALLS && listShown && !searching
    LaunchedEffect(recentsVisible, recents.entries) {
        if (recentsVisible) {
            if (!recentsWasVisible) {
                shownSeen = account.recents.value.seenUpTo
                account.refreshRecentsSoon()
            }
            account.markRecentsSeen()
        }
        recentsWasVisible = recentsVisible
    }
    // The favourites are on Calls.
    LaunchedEffect(recentsVisible) { if (recentsVisible) graph.favourites.refresh() }
    val openPeer = (top as? Opened.Conversation)?.peer
    val messagesVisible = resumed && ((tab == HomeTab.MESSAGES && listShown && !searching) || openPeer != null)
    LaunchedEffect(messagesVisible) { if (messagesVisible) messages.refresh() }
    val whatsAppListShown = resumed && wa.shown && tab == HomeTab.MESSAGES && listShown && !searching && lane == MessageLane.WHATSAPP
    LaunchedEffect(whatsAppListShown) { if (whatsAppListShown) whatsApp.refresh() }
    // The lane's Resume counts only while the lane still shows when the unlock comes back.
    val whatsAppListStillShown by rememberUpdatedState(whatsAppListShown)
    // The search's WhatsApp part: the query goes in a POST body after a short pause; gone with the search.
    LaunchedEffect(searching, query, wa.shown) {
        if (searching && wa.shown && query.trim().length >= 2) whatsApp.search(query) else whatsApp.closeSearch()
    }
    val visiblePeer = if (resumed) openPeer else null
    LaunchedEffect(visiblePeer) { messages.setVisible(visiblePeer) }
    DisposableEffect(Unit) { onDispose { messages.setVisible(null) } }
    val gateway = graph.gateway
    val gatewayState by gateway.state.collectAsStateWithLifecycle()
    // The shared settings (quiet hours, the assistant, transcripts): read with the Link tab, and fresh when their page opens.
    val shared = graph.settings
    val sharedState by shared.state.collectAsStateWithLifecycle()
    // Phones: whether Link has them (the Link tab's row), and access that ends in the background.
    val phones = graph.phones
    val phonesState by phones.state.collectAsStateWithLifecycle()
    val phonesGate = remember(activity) { BiometricPhonesGate(activity) }
    // Each directory visit refreshes availability, including when opened outside the Link tab.
    val linkVisible = resumed && tab == HomeTab.LINK && listShown
    val serverShown = resumed && top == Opened.Server
    val directoryShown = resumed && directoryVisible
    LaunchedEffect(linkVisible, directoryShown) {
        if (linkVisible || directoryShown) {
            gateway.refresh()
            shared.refresh()
            phones.probe()
        }
    }
    // Access to Phones ends when the app goes to the background (also when the phone locks)
    // and when Phones closes; the list and any code go with it. A rotation or a fold keeps it.
    LockOnStop(activity, phones::lock)
    val phonesOpen = Opened.Phones in stack
    LaunchedEffect(phonesOpen) { if (!phonesOpen) phones.lock() }
    val sharedPageShown = resumed && (top == Opened.QuietHours || top == Opened.Assistant || top == Opened.Transcripts)
    LaunchedEffect(sharedPageShown) { if (sharedPageShown) shared.screenOpened() }
    // The time picker belongs to the screen: it closes when something else is on top.
    LaunchedEffect(top) { if (top != Opened.QuietHours) quietPicker = null }
    LaunchedEffect(top) { if (top != Opened.Local.APP) tileEditor = false }
    val gatewayShown = resumed && top == Opened.Gateway
    LaunchedEffect(gatewayShown) {
        gateway.setVisible(gatewayShown)
        // Battery care on the Gateway page: fresh when it opens.
        if (gatewayShown) shared.refresh()
    }
    DisposableEffect(Unit) { onDispose { gateway.setVisible(false) } }
    // A call's detail: its transcript is read when it opens and dropped from memory when it closes.
    val transcripts = graph.transcripts
    val transcriptView by transcripts.state.collectAsStateWithLifecycle()
    val openTranscript = (top as? Opened.Transcript)?.callId
    LaunchedEffect(openTranscript) { if (openTranscript != null) transcripts.open(openTranscript) else transcripts.close() }
    // Edit on a call's detail, per call; the vocabulary is read for the caller's offer.
    var transcriptEditMode by rememberSaveable(openTranscript) { mutableStateOf(false) }
    // A summary action's confirmation belongs to its call's detail.
    var summaryAsk by remember(openTranscript) { mutableStateOf<SummaryAsk?>(null) }
    var summaryForActions by remember(openTranscript) { mutableStateOf<String?>(null) }
    // Link AI: its status reads when its page or the directory shows; a shorter retention asks first.
    val aiStatus = graph.aiStatus
    val aiStatusState by aiStatus.state.collectAsStateWithLifecycle()
    var retentionAsk by remember { mutableStateOf<Int?>(null) }
    val aiShown = resumed && top == Opened.Ai
    LaunchedEffect(aiShown, directoryShown) { if (aiShown || directoryShown) aiStatus.refresh() }
    LaunchedEffect(aiShown) {
        if (aiShown) shared.screenOpened() else retentionAsk = null
    }
    // The search's “In conversations”: the words go to Link after a pause; closing drops it all.
    val conversationSearch = graph.conversationSearch
    val conversationSearchState by conversationSearch.state.collectAsStateWithLifecycle()
    LaunchedEffect(searching, query) { if (searching) conversationSearch.onQuery(query) else conversationSearch.close() }
    val vocabulary = graph.vocabulary
    val vocabularyState by vocabulary.state.collectAsStateWithLifecycle()
    val vocabularyShown = top == Opened.Vocabulary || (openTranscript != null && transcriptEditMode)
    LaunchedEffect(vocabularyShown) { if (vocabularyShown) vocabulary.open() else vocabulary.clear() }
    // The detail's and the vocabulary's one-off lines (saved, changed elsewhere, added) as Home's notice.
    LaunchedEffect(transcriptView.notice) {
        transcriptView.notice?.let {
            notice = it
            transcripts.noticeShown()
        }
    }
    LaunchedEffect(vocabularyState.notice) {
        vocabularyState.notice?.let {
            notice = it
            vocabulary.noticeShown()
        }
    }
    // Status reads every 5 s while the Link tab, its health or a page built on it shows; the search bar's signal every 30 s.
    val status = graph.status
    val statusState by status.state.collectAsStateWithLifecycle()
    val statusShown = resumed && (
        linkVisible || directoryShown || top == Opened.Status || serverShown || gatewayShown || top == Opened.AppReleases ||
            (twoPane && tab == HomeTab.LINK && top == null)
        )
    LaunchedEffect(statusShown) { status.setScreenVisible(statusShown) }
    val barsShown = resumed && listShown && tab != HomeTab.LINK
    LaunchedEffect(barsShown) { status.setBarsVisible(barsShown) }
    // Paired or removed (here or on another phone): the bars follow at once.
    LaunchedEffect(gatewayState.status?.state) { if (gatewayState.status != null) status.refresh() }
    DisposableEffect(Unit) {
        onDispose {
            status.setScreenVisible(false)
            status.setBarsVisible(false)
        }
    }
    // The activity log: read while the Link tab or the Event log shows, every 30 s.
    val activityLog = graph.activity
    val activityState by activityLog.state.collectAsStateWithLifecycle()
    val activityShown = resumed && (linkVisible || top == Opened.EventLog)
    LaunchedEffect(activityShown) { activityLog.setVisible(activityShown) }
    DisposableEffect(Unit) { onDispose { activityLog.setVisible(false) } }
    // Releases and backups: read when the Server page, one of its pages or the Gateway page opens.
    val serverPage = graph.serverPage
    val serverPageState by serverPage.state.collectAsStateWithLifecycle()
    val releasesShown = resumed && (serverShown || gatewayShown || top == Opened.AppReleases || top == Opened.Backups)
    LaunchedEffect(releasesShown, top) { if (releasesShown) serverPage.open() }
    // The restart's line goes with the page (“Restarting…” stays until Link is back); it is
    // judged overdue only while the page is in front, where Status is read.
    LaunchedEffect(serverShown) {
        serverPage.setShown(serverShown)
        if (!serverShown) serverPage.dismissMessage()
    }
    DisposableEffect(Unit) { onDispose { serverPage.setShown(false) } }
    // Its confirm sheet holds only the check just made: it goes with the page and when the app
    // really stops, so every restart asks for the fingerprint again. A check that ends after the
    // page went opens nothing.
    val onServerPage = top == Opened.Server
    EndsWithThePage(activity, onServerPage, serverPage::dismiss)
    val stillOnServerPage by rememberUpdatedState(onServerPage)
    val restartGate = remember(activity) { BiometricPhonesGate(activity, ServerPageRules.PROMPT_TITLE, ServerPageRules.PROMPT_SUBTITLE) }
    var restartGateNote by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(serverShown) { if (!serverShown) restartGateNote = null }
    // The assistant's voices: read when its page opens; a sample stops when it goes.
    val voices = graph.voices
    val voicesState by voices.state.collectAsStateWithLifecycle()
    val assistantShown = resumed && top == Opened.Assistant
    LaunchedEffect(assistantShown) {
        if (assistantShown) {
            voices.open()
        } else {
            voices.stop()
            voices.pick(false)
        }
    }
    // The Gateway's call timing (its Care row and page) and logs: read when they open.
    val diagnostics = graph.gatewayDiagnostics
    val diagnosticsState by diagnostics.state.collectAsStateWithLifecycle()
    val timingShown = resumed && (gatewayShown || top == Opened.CallTiming)
    LaunchedEffect(timingShown, top) { if (timingShown) diagnostics.openTiming() }
    val logsShown = resumed && top == Opened.GatewayLogs
    LaunchedEffect(logsShown) { if (logsShown) diagnostics.openLogs() }

    // Back: what's open, then the search, then the Calls tab (cover screen). One handler, so the
    // order never depends on which of them became possible last (a search opened on Calls,
    // then another tab).
    val back = homeBack(top, searchOpen = searching && listShown && tab != HomeTab.LINK, twoPane = twoPane, tab = tab)
    BackHandler(enabled = back != null) {
        when (back) {
            // On the Gateway page, Back first cancels an open invitation; on Phones it first closes the PIN page or the code.
            HomeBack.PAGE -> when {
                top == Opened.Gateway && gateway.back() -> Unit
                top == Opened.Phones && phonesState.pinEdit != null -> phones.pinBack()
                top == Opened.Phones && phonesState.code != null -> phones.closeCode()
                else -> pop()
            }
            HomeBack.SEARCH -> closeSearch()
            HomeBack.CALLS -> tab = HomeTab.CALLS
            null -> Unit
        }
    }

    // The system's contact picker: no permission needed (it hands over the one picked number).
    val scope = rememberCoroutineScope()
    fun pickedNumber(uri: Uri?, use: (String) -> Unit) {
        if (uri == null) return
        scope.launch {
            PickPhoneNumber.read(activity, uri)?.let { use(keypadInput(ContactNumber.dialable(it))) }
        }
    }
    val pickForKeypad = rememberLauncherForActivityResult(PickPhoneNumber()) { uri ->
        pickedNumber(uri) {
            input = it
            refusal = null
            selectedId = null
            openKeypad()
        }
    }
    val pickForMessage = rememberLauncherForActivityResult(PickPhoneNumber()) { uri ->
        pickedNumber(uri) {
            newMsg = if (graph.whatsApp.state.value.shown && newMsg.lane == MessageLane.WHATSAPP) newMsg.copy(waTo = it) else newMsg.textTo(it, ::parkDraft)
            newToError = null
        }
    }
    fun pick(launcher: ActivityResultLauncher<Unit>) {
        try {
            launcher.launch(Unit)
        } catch (e: ActivityNotFoundException) {
            // No contacts app on this phone.
        }
    }
    var contactsAsked by rememberSaveable { mutableStateOf(false) }
    val contactsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        system = SystemAccess.granted(activity)
        graph.contacts.refresh()
    }
    fun askForContacts() {
        val permission = Manifest.permission.READ_CONTACTS
        if (contactsAsked && !activity.shouldShowRequestPermissionRationale(permission)) {
            // Refused for good: only the app's settings page can allow it now.
            activity.open(SystemAccess.settingsIntent(activity, PermissionItem.CONTACTS))
        } else {
            contactsAsked = true
            contactsLauncher.launch(permission)
        }
    }

    fun doPlace(raw: String, transcribe: Boolean? = null) {
        val refused = calls.place(raw, transcribe)
        if (refused == null) {
            input = ""
            refusal = null
            selectedId = null
            transcribeChoice = null
            activity.openCallScreen()
        } else {
            input = keypadInput(raw)
            refusal = refused
            openKeypad()
        }
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingPlace?.let { doPlace(it, pendingTranscribe) }
        pendingPlace = null
        pendingTranscribe = null
    }
    /** [transcribe]: the keypad's choice for this call; null leaves it to the server's setting. */
    fun place(raw: String, transcribe: Boolean? = null) {
        if (!SystemAccess.has(activity, Manifest.permission.RECORD_AUDIO)) {
            pendingPlace = raw
            pendingTranscribe = transcribe
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            doPlace(raw, transcribe)
        }
    }
    fun usePhoneApp(number: String) {
        activity.openFirst(SystemAccess.phoneAppIntents(activity, number.filter { it.isDigit() || it == '+' }))
    }
    fun copyNumber(number: String) = SystemAccess.copy(activity, "Phone number", PhoneFormat.toNational(number))

    // ---- favourites (contract 4.8): one change at a time, checked here first ----
    fun changeFavourite(change: FavouriteChange) {
        if (!fav.canEdit) {
            notice = OFFLINE_NOTICE
            return
        }
        graph.favourites.change(change) { result ->
            when (result) {
                is FavouriteResult.Refused -> notice = result.message
                FavouriteResult.Offline -> notice = OFFLINE_NOTICE
                FavouriteResult.Done -> Unit
            }
        }
    }
    fun toggleFavourite(number: String) {
        changeFavourite(if (fav.contains(number)) FavouriteChange.Remove(number) else FavouriteChange.Add(number))
    }

    val zone = remember { ZoneId.systemDefault() }
    val today = LocalDate.now(zone)
    val lineBanner = line.status.takeIf { lineBannerText(it) != null }
    val recentNumbers = remember(entries, smsMessages, today) {
        People.recentNumbers(entries, smsMessages.values, zone, today)
    }

    val sections = remember(entries, shownSeen, missedOnly, today, credentials.deviceId, contacts) {
        RecentsRules.sections(entries, credentials.deviceId, shownSeen, zone, today, missedOnly, contacts)
    }
    val shownUnseen = remember(entries, shownSeen) { RecentsRules.unseenCount(entries, shownSeen) }
    val recentsState = RecentsUiState(
        sections = sections,
        missedOnly = missedOnly,
        unseenMissed = shownUnseen,
        loading = !recents.loaded && recents.entries.isEmpty(),
        refreshing = recents.refreshing,
        offline = recents.offline,
        savedAt = recents.savedAt?.let { SAVED_TIME.format(it.atZone(zone)) },
        expandedId = if (twoPane) null else expandedId,
        selectedId = if (twoPane && (top is Opened.Person || top is Opened.Transcript)) selectedId else null,
        line = lineBanner,
        summaries = remember(sections, entries) { RecentsRules.summaries(sections.flatMap { it.rows }, entries) },
    )
    // Every recent call, for the Link pages' lists (the assistant's messages, the transcribed calls).
    val allRows = remember(entries, today, credentials.deviceId, contacts) {
        RecentsRules.sections(entries, credentials.deviceId, null, zone, today, false, contacts).flatMap { it.rows }
    }
    val maxChars = sms.limits.maxChars
    val conversations = remember(smsMessages, sms.pending, sms.readUpTo, sms.baseline, today, contacts) {
        SmsRules.conversations(smsMessages.values, sms.pending, sms.readUpTo, sms.baseline, zone, today, contacts)
    }
    val inboxState = MessagesUiState(
        rows = conversations,
        // The line banner already says the server can't be reached.
        banner = sms.banner.takeUnless { sms.offline && lineBanner == LineStatus.OFFLINE },
        offline = sms.offline,
        loading = !sms.loaded && sms.messages.isEmpty(),
        refreshing = sms.refreshing,
        selectedPeer = if (twoPane) openPeer else null,
        line = lineBanner,
    )
    // Unfolded, the row open on the right: a chat, or a first message without its chat yet.
    val openWa = when (val o = top) {
        is Opened.WaChat -> o.chatId
        is Opened.WaNew -> WhatsAppView.firstKey(o.to)
        else -> null
    }
    val waInbox = remember(wa, contacts, today, openWa, twoPane, waAccount) {
        whatsAppInboxUi(wa, contacts, Instant.now(), zone, today, if (twoPane) openWa else null, waAccount)
    }
    val contactsAllowed = PermissionItem.CONTACTS in system
    val favouriteTiles = remember(fav.numbers, contacts) { People.tiles(fav.numbers, contacts) }
    val favouriteKeys = remember(fav.numbers) { People.favouriteKeys(fav.numbers) }
    val favouritesState = FavouritesUiState(
        favourites = favouriteTiles,
        loaded = fav.loaded,
        canEdit = fav.canEdit,
        twoPane = twoPane,
    )
    val contactsState = ContactsUiState(
        contactsAllowed = contactsAllowed,
        cardDismissed = cardDismissed,
        loading = contactsAllowed && !contacts.loaded,
        sections = contacts.sections,
        line = line.status,
        selectedContactId = if (twoPane) (top as? Opened.Person)?.contactId else null,
    )
    val searchState = SearchUiState(
        active = searching,
        query = query,
        contactsAllowed = contactsAllowed,
        people = remember(query, favouriteTiles, contacts, recentNumbers) {
            People.search(query, fav.numbers, contacts, recentNumbers, favouriteTiles = favouriteTiles)
        },
        calls = remember(query, entries, today, credentials.deviceId, contacts) {
            if (query.isBlank()) {
                emptyList()
            } else {
                RecentsRules.sections(entries, credentials.deviceId, null, zone, today, false, contacts, query).flatMap { it.rows }.take(SEARCH_ROWS)
            }
        },
        texts = remember(query, conversations) { if (query.isBlank()) emptyList() else SmsRules.search(conversations, query).take(SEARCH_ROWS) },
        conversations = remember(conversationSearchState.entries, today, credentials.deviceId, contacts) {
            conversationSearchState.entries.map { RecentsRules.row(it, credentials.deviceId, null, zone, today, contacts) }
        },
        conversationSummaries = remember(conversationSearchState.entries) {
            conversationSearchState.entries.mapNotNull { e -> e.summary?.takeIf { it.isNotBlank() }?.let { e.callId to it } }.toMap()
        },
        conversationsShown = !conversationSearchState.notOffered && (conversationSearchState.query != null || conversationSearchState.tooLong),
        conversationsLoading = conversationSearchState.loading,
        conversationsNote = when {
            conversationSearchState.tooLong -> ConversationSearchRules.TOO_LONG
            conversationSearchState.failed -> ConversationSearchRules.CANT_REACH
            else -> null
        },
        conversationsRetry = conversationSearchState.failed,
        conversationsMore = conversationSearchState.hasMore,
        whatsApp = remember(wa.search, contacts, today) { wa.search?.hits?.let { whatsAppSearchRows(it, contacts, zone, today) }.orEmpty() },
        whatsAppShown = wa.shown && wa.search != null,
        whatsAppLoading = wa.search?.loading == true,
        whatsAppNote = wa.search?.error,
    )
    val typed = remember(input, contacts) { input.takeIf { it.isNotEmpty() }?.let(contacts::find) }
    val chipsNumber = keypadChipsNumber(input)
    val keypadState = KeypadState(
        input = input,
        status = line.status,
        refusal = refusal,
        permissionsMissing = PermissionsState(granted = system).missingRequired,
        contactName = typed?.name,
        contactLabel = typed?.label,
        suggestions = remember(input, favouriteTiles, contacts, recentNumbers) {
            People.keypadSuggestions(input, fav.numbers, contacts, recentNumbers, favouriteTiles)
        },
        favourite = chipsNumber?.let(fav::contains) == true,
        canStar = fav.canEdit,
        quietHours = sharedState.quietNow,
        // Only on a Link known to change one call (an older one sends transcripts but has no PUT /transcribe).
        transcribe = sharedState.shownTranscripts?.enabled?.takeIf { handoff == true }?.let { transcribeChoice ?: it },
    )
    val thisPhoneState = ThisPhoneUiState(
        deviceName = line.device?.name ?: credentials.deviceName,
        enrolledOn = enrolledOn(line.device?.createdAt ?: credentials.enrolledAt, zone),
        serverHost = runCatching { URI(credentials.apiBase).host }.getOrNull() ?: credentials.apiBase,
        serverKind = ServerAddress.kindOf(credentials.apiBase).label,
        reachable = line.reachable,
        pushRegistered = line.device?.push?.registered,
        sipLine = sipLine(line.sipCheckedAt, line.sipOk, zone, today),
        sipOk = line.sipOk ?: line.sipCheckedAt?.let { true },
        checking = vm.checking || line.checking,
        paused = line.disabled,
        pinMismatch = line.pinMismatch,
        pushAvailable = line.pushAvailable,
        fullScreenAllowed = PermissionItem.FULL_SCREEN in system,
        batteryUnrestricted = PermissionItem.BATTERY in system,
        contactsAllowed = contactsAllowed,
        version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        speakerWhenUnfolded = speakerWhenUnfolded,
        wallpaperColours = ColourChoice.wallpaper,
    )
    val assistantCall by graph.callManager.assistantCall.collectAsStateWithLifecycle()
    // The live card's time counts from when this phone first saw the assistant's call.
    var liveId by rememberSaveable { mutableStateOf<String?>(null) }
    var liveSince by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(assistantCall?.callId) {
        val id = assistantCall?.callId
        if (id != null && id != liveId) {
            liveId = id
            liveSince = System.currentTimeMillis()
        }
    }
    val live = call?.takeIf { it.phase != CallPhase.ENDED }
    val liveText = live?.let {
        val who = CallNotifications.callerTitle(it)
        if (it.phase == CallPhase.RINGING) "Incoming call · $who" else "Return to call · $who"
    }
    val dialog = vm.dialog
    val update = rememberUpdateHooks(graph.updates, activity)
    fun openAssistantCall(pickUp: Boolean) {
        assistantCall?.callId?.let { activity.startActivity(AssistantCallActivity.intent(activity, it, pickUp = pickUp)) }
    }

    /** Unfolded, the first thing open gets the keypad button (closing it brings the keypad back); deeper ones a back arrow. */
    val keypadNav: (() -> Unit)? = if (twoPane && stack.size <= 1) ::closeAll else null
    val backNav: (() -> Unit)? = if (keypadNav == null) ::pop else null

    @Composable
    fun conversation(peer: String) {
        val items = remember(peer, smsMessages, sms.pending, credentials.deviceId, sms.busy, sms.notes, today) {
            SmsRules.thread(peer, smsMessages.values, sms.pending, credentials.deviceId, sms.busy, sms.notes, zone, today)
        }
        val title = remember(peer, contacts) { SmsRules.title(peer, contacts) }
        val subtitle = remember(peer, contacts) { SmsRules.subtitle(peer, contacts) }
        // The same person on WhatsApp (a direct chat with this verified number): the lane switch.
        val waChat = if (wa.shown) remember(peer, wa.chats) { WhatsAppView.chatForPeer(peer, wa.chats.values) } else null
        ConversationPane(
            lanes = waChat?.let { c ->
                {
                    ChatLaneSwitch(
                        MessageLane.TEXTS,
                        whatsAppDot = c.unread > 0 || c.chatId in wa.draftKeys,
                        textsDot = false,
                        onLane = { l ->
                            if (l == MessageLane.WHATSAPP) {
                                stack = stack.map { if (it == Opened.Conversation(peer)) Opened.WaChat(c.chatId) else it }.distinct()
                                // Unfolded, the list beside it shows the same lane, with the chat selected.
                                if (twoPane) lane = MessageLane.WHATSAPP
                            }
                        },
                    )
                }
            },
            // Two routes in Messages: a text says it goes from the Pixel, with or without a WhatsApp chat.
            route = if (wa.shown) TEXT_ROUTE else null,
            peer = peer,
            drafts = drafts,
            maxChars = maxChars,
            title = title,
            subtitle = subtitle,
            items = items,
            callable = SmsRules.callable(peer) != null,
            banner = sms.banner.takeIf { sms.canCompose },
            blocked = if (!sms.canCompose) sms.banner else SmsRules.replyBlock(peer),
            onBack = backNav,
            onKeypad = keypadNav,
            onCall = { SmsRules.callable(peer)?.let(::place) },
            onSend = { body ->
                val to = (SmsRules.recipient(peer) as? NumberCheck.Allowed)?.e164
                if (to != null && sms.canCompose) {
                    messages.send(to, body)
                    true
                } else {
                    false
                }
            },
            onAction = { bubble, action ->
                when (action) {
                    BubbleAction.CHECK_SERVER -> bubble.messageId?.let(messages::check)
                    BubbleAction.RETRY_SERVER -> bubble.messageId?.let(messages::retry)
                    BubbleAction.CHECK_PENDING -> bubble.pendingKey?.let(messages::checkPending)
                    BubbleAction.TRY_AGAIN_PENDING -> bubble.pendingKey?.let(messages::tryAgainPending)
                    BubbleAction.DELETE_PENDING -> bubble.pendingKey?.let(messages::deletePending)
                }
            },
            onTitle = if (SmsRules.isNumber(peer)) ({ openPerson(null, peer, fromList = false) }) else null,
            onDeleteBubble = { bubble -> bubble.messageId?.let(deletes::deleteMessage) },
        )
    }

    @Composable
    fun newMessage() {
        val newText = newMsg.text
        val check = SmsRules.checkBody(newText, maxChars)
        // Each lane has its own recipient: WhatsApp's only when the server has it.
        val newLane = if (wa.shown) newMsg.lane else MessageLane.TEXTS
        val newTo = newMsg.to(newLane)
        // A name being typed isn't a number yet: no refusal for letters, only suggestions.
        val typingName = newTo.any { it.isLetter() }
        // WhatsApp has its own number rules (no SMS policy): only “not a number” is refused there.
        val waLane = newLane == MessageLane.WHATSAPP
        val waTo = if (waLane && !typingName) WhatsAppRules.normalizeNumber(newTo) else null
        val liveRefusal = when {
            typingName -> null
            waLane -> if (newTo.isNotBlank() && waTo == null && newTo.count { it.isDigit() } >= 6) "Not a phone number" else null
            else -> NumberRules.liveRefusal(newTo)?.let(SmsRules::refusalText)
        }
        val look = wa.lookup?.takeIf { waTo != null && it.to == waTo }
        // A number found on WhatsApp: its chat, or a first message to it. Never a send by itself.
        LaunchedEffect(look) {
            val l = look ?: return@LaunchedEffect
            if (l.onWhatsApp != true) return@LaunchedEffect
            val id = l.chat?.chatId
            // A first message belongs to the account it was looked up on.
            val opened = if (id != null) Opened.WaChat(id) else waAccount?.let { Opened.WaNew(l.to, it) }
            whatsApp.clearLookup()
            if (opened == null) return@LaunchedEffect
            // Only WhatsApp's recipient goes: Texts keeps its own with its draft.
            newMsg = newMsg.lookedUp()
            newToError = null
            stack = stack.map { if (it == Opened.NewMessage) opened else it }.distinct()
        }
        val waConnected = wa.status?.stateValue == WhatsAppState.CONNECTED && !wa.offline
        NewMessageScreen(
            state = NewMessageUiState(
                to = newTo,
                toError = liveRefusal ?: newToError,
                toName = newTo.takeIf { it.isNotBlank() && !typingName }?.let { contacts.find(it)?.name },
                banner = sms.banner.takeIf { sms.canCompose },
                composer = ComposerState(
                    text = newText,
                    check = check,
                    blocked = if (!sms.canCompose) sms.banner else null,
                    canSend = newTo.isNotBlank() && liveRefusal == null && !typingName,
                ),
                suggestions = remember(newTo, contacts) {
                    // Once To holds a contact's whole number, the suggestion has done its job.
                    if (!typingName && contacts.find(newTo) != null) emptyList() else People.recipientSuggestions(newTo, contacts)
                },
            ),
            onBack = backNav ?: ::pop,
            onTo = {
                newMsg = newMsg.typed(newLane, it.take(MAX_INPUT))
                newToError = null
            },
            onText = { newMsg = newMsg.copy(text = it) },
            onSend = {
                when (val c = SmsRules.recipient(newTo)) {
                    is NumberCheck.Refused -> newToError = SmsRules.refusalText(c.reason)
                    is NumberCheck.Allowed -> if (check.ok && sms.canCompose) {
                        messages.send(c.e164, check.normalized)
                        newMsg = newMsg.sent()
                        newToError = null
                        openConversation(c.e164, fromList = false)
                    }
                }
            },
            onPickContact = { pick(pickForMessage) },
            onPick = { row ->
                newToError = null
                if (waLane) {
                    newMsg = newMsg.copy(waTo = keypadInput(row.number))
                    // A pick is the person's own choice: in the WhatsApp lane it is looked up.
                    if (waConnected) WhatsAppRules.normalizeNumber(row.number)?.let(whatsApp::lookup)
                } else {
                    newMsg = newMsg.textTo(keypadInput(row.number), ::parkDraft)
                }
            },
            header = if (wa.shown) {
                {
                    val waBlock = WhatsAppView.sendBlock(wa.status, null, wa.offline)
                    NewMessageLaneHeader(
                        lane = newLane,
                        caption = when {
                            newLane == MessageLane.TEXTS -> "Goes as a text from the Gateway's mobile number."
                            waBlock == null -> WhatsAppView.LINKED_ROUTE
                            else -> waBlock
                        },
                        warn = newLane == MessageLane.WHATSAPP && waBlock != null,
                        onLane = { l ->
                            // Only the lane changes: each shows its own recipient, nothing moves across.
                            newMsg = newMsg.copy(lane = l)
                            newToError = null
                            whatsApp.clearLookup()
                        },
                    )
                }
            } else {
                null
            },
            bottom = if (waLane) {
                {
                    WhatsAppLookupBar(
                        WhatsAppLookupUi(
                            canLook = waTo != null && waConnected,
                            busy = look?.busy == true,
                            notOnWhatsApp = look?.onWhatsApp == false,
                            error = look?.error,
                        ),
                        onNext = { waTo?.let(whatsApp::lookup) },
                        onText = {
                            // “Send a text instead”: this number in Texts; a draft written there for someone else stays theirs.
                            newMsg = newMsg.copy(lane = MessageLane.TEXTS).textTo(newMsg.waTo, ::parkDraft)
                            newToError = null
                            whatsApp.clearLookup()
                        },
                    )
                }
            } else {
                null
            },
        )
    }

    @Composable
    fun person(page: Opened.Person) {
        val contact = page.contactId?.let(contacts::contact) ?: page.number?.let(contacts::contactFor)
        var all by remember(page) { mutableStateOf(false) }
        val state = remember(page, contact, fav, entries, smsMessages, today, twoPane, all) {
            personState(page, contact, fav.numbers, fav.canEdit, entries, smsMessages.values, credentials.deviceId, zone, today, all, twoPane)
        }
        if (state == null) {
            // Neither the contact nor a number is left: nothing to show.
            LaunchedEffect(page) { stack = stack.filterNot { it == page } }
            return
        }
        PersonScreen(
            state = state,
            onCall = ::place,
            onMessage = { openConversation(it, fromList = false) },
            onFavourite = ::toggleFavourite,
            onBack = backNav,
            onKeypad = keypadNav,
            onCreateContact = { activity.open(SystemAccess.createContactIntent(state.number)) },
            onAddToExisting = { activity.open(SystemAccess.addToContactIntent(state.number)) },
            onEditContact = { contact?.let { activity.open(SystemAccess.editContactIntent(it.id, it.lookupKey)) } },
            onCopyNumber = { copyNumber(state.number) },
            onUsePhoneApp = { usePhoneApp(state.number) },
            onShowAll = { all = true },
            onTranscript = { push(Opened.Transcript(it)) },
        )
    }

    /** The other party's name in a call's transcript: the contact's, else the number, else “Other person”. */
    fun transcriptRemoteName(callId: String): String {
        val number = (entries.firstOrNull { it.callId == callId } ?: conversationSearch.entry(callId))?.remote?.shownNumber
        return number?.let(contacts::find)?.name ?: number?.let(PhoneFormat::display) ?: TranscriptRules.OTHER_PERSON
    }

    @Composable
    fun transcript(callId: String) {
        // A call found by what was said may be older than Recents' list: the search's entry then.
        val entry = remember(entries, callId, conversationSearchState.entries) { entries.firstOrNull { it.callId == callId } ?: conversationSearch.entry(callId) }
        val number = entry?.remote?.shownNumber
        val contact = remember(number, contacts) { number?.let(contacts::find) }
        val title = contact?.name ?: entry?.let { RecentsRules.titleFor(number, it.remote.presentationValue) } ?: TranscriptRules.TITLE
        val subtitle = remember(entry, today) {
            entry?.let { RecentsRules.row(it, credentials.deviceId, null, zone, today).detail.replaceFirstChar { c -> c.uppercase() } }
        }
        val view = transcriptView.takeIf { it.callId == callId } ?: TranscriptView(callId, TranscriptView.Phase.LOADING)
        val remoteName = transcriptRemoteName(callId)
        val editable = view.transcript?.canEdit == true
        // Only a contact's name, only in Edit, only when Link's list is known and lacks it.
        val addCaller = contact?.name?.takeIf { name ->
            editable && transcriptEditMode && vocabularyState.phase == VocabularyView.Phase.READY &&
                VocabularyRules.check(name) is VocabularyRules.Check.Ok && !VocabularyRules.contains(vocabularyState.terms, name)
        }
        val turns = remember(view.transcript, remoteName) { view.transcript?.let { TranscriptRules.turns(it, remoteName) }.orEmpty() }
        val assistant = remember(entry) { entry?.assistant?.let(::assistantDetail) }
        val callBack = remember(entry) { entry?.let(CallbackRules::forEntry) }
        TranscriptScreen(
            state = TranscriptUiState(
                title = title,
                subtitle = subtitle,
                phase = view.phase,
                // The history's one line while the full summary loads.
                summary = (if (view.phase == TranscriptView.Phase.LOADING) entry?.summary else view.transcript?.summary)?.takeIf { it.isNotBlank() },
                turns = turns,
                refreshing = view.refreshing,
                assistant = assistant,
                editable = editable,
                editMode = transcriptEditMode,
                summaryUpdating = view.regenerating || view.transcript?.updatingSummary == true,
                addCaller = addCaller,
                addingCaller = vocabularyState.sending,
                actions = true,
                callBack = callBack,
            ),
            onBack = backNav,
            onKeypad = keypadNav,
            onRetry = transcripts::retry,
            onCopy = { SystemAccess.copySensitive(activity, TranscriptRules.SUMMARY, it) },
            onShare = { summary ->
                activity.open(SystemAccess.shareText(TranscriptRules.shareText(title, subtitle.orEmpty(), summary)))
            },
            actions = SummaryActionCallbacks(
                // The one suggestion, named only by the contact whose number it is.
                onCallBack = { callBack?.let { summaryAsk = SummaryAsk.CallBack(it, contacts.find(it.number)?.name) } },
                onReminder = { summary ->
                    summaryForActions = summary
                    summaryAsk = SummaryAsk.Plan(SummaryActionRules.draft(SummaryActionRules.Kind.REMINDER, title, ZonedDateTime.now(zone)))
                },
                onEvent = { summary ->
                    summaryForActions = summary
                    summaryAsk = SummaryAsk.Plan(SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, title, ZonedDateTime.now(zone), summary))
                },
            ),
            edits = TranscriptEditActions(
                onEditMode = { transcriptEditMode = it },
                onCorrect = transcripts::startEdit,
                onUpdateSummary = transcripts::regenerate,
                onAddCaller = { addCaller?.let(vocabulary::add) },
            ),
        )
    }

    @Composable
    fun addFavourite() {
        // The suggestions as they were when the screen opened: a starred one stays, with its star filled.
        val base = remember { fav.numbers }
        val suggested = remember(entries, smsMessages, base) {
            People.suggestedFavourites(entries, smsMessages.values, base, Instant.now())
        }
        val state = remember(addQuery, fav.numbers, suggested, contacts, fav.canEdit, favouriteKeys) {
            addFavouriteState(addQuery, fav.numbers, suggested, contacts, fav.canEdit, favouriteKeys)
        }
        AddFavouriteScreen(
            state = state,
            onBack = {
                addQuery = ""
                pop()
            },
            onQuery = { addQuery = it },
            onStar = { row -> toggleFavourite(row.number) },
        )
    }

    @Composable
    fun keypadScreen() {
        KeypadScreen(
            state = keypadState,
            onKey = { ch ->
                input = (input + ch).take(MAX_INPUT)
                refusal = null
                selectedId = null
            },
            onBackspace = {
                input = input.dropLast(1)
                refusal = null
                selectedId = null
            },
            onClear = {
                input = ""
                refusal = null
                selectedId = null
            },
            onCall = { place(input, keypadState.transcribe) },
            onUsePhoneApp = { usePhoneApp(input) },
            onPaste = {
                val pasted = PasteNumber.clean(SystemAccess.paste(activity))
                if (pasted == null) {
                    notice = NO_NUMBER_TO_PASTE
                } else {
                    input = pasted.take(MAX_INPUT)
                    refusal = null
                    selectedId = null
                }
            },
            onFixPermissions = onFixPermissions,
            topGap = if (twoPane) KEYPAD_GAP_UNFOLDED else KEYPAD_GAP_COVER,
            onContacts = { pick(pickForKeypad) },
            onVoicemail = {
                // Long-press 1 on an empty keypad calls voicemail; while typing it is just a 1.
                if (input.isEmpty()) {
                    place(NumberRules.VOICEMAIL, keypadState.transcribe)
                } else {
                    input = (input + '1').take(MAX_INPUT)
                    refusal = null
                    selectedId = null
                }
            },
            onSuggestion = { row ->
                input = keypadInput(row.number)
                refusal = null
                selectedId = null
            },
            onCallSuggestion = { row -> place(row.number, keypadState.transcribe) },
            onMessage = chipsNumber?.let { n -> { openConversation(n, fromList = false) } },
            onAddContact = chipsNumber?.let { n -> { activity.open(SystemAccess.createContactIntent(n)) } },
            onFavourite = chipsNumber?.let { n -> { toggleFavourite(n) } },
            onQuietHours = { openSettings(Opened.QuietHours) },
            onTranscribe = { transcribeChoice = it },
        )
    }

    // With the directory beside a top-level page, its own back button would just duplicate the directory's.
    val settingsBack: (() -> Unit)? = if (twoPane && inSettings && stack.size == settingsIndex + 2) null else ::pop

    @Composable
    fun thisPhone(page: Opened.Local) {
        ThisPhoneScreen(
            state = thisPhoneState,
            onCheckConnection = vm::checkConnection,
            onFullScreen = { activity.open(SystemAccess.settingsIntent(activity, PermissionItem.FULL_SCREEN)) },
            onBattery = { activity.open(SystemAccess.settingsIntent(activity, PermissionItem.BATTERY)) },
            onLicences = vm::showLicences,
            onSignOut = vm::askSignOut,
            onContacts = ::askForContacts,
            onChangeAddress = graph.addressChanger::open,
            onBack = settingsBack,
            page = page,
            onEditDashboard = if (linkTiles(sharedState, gatewayState).isEmpty()) null else ({ tileEditor = true }),
            whatsapp = if (!wa.shown) null else ({
                WhatsAppPreferences(wa.notify, wa.suggestOn, whatsApp::setNotify, onSuggest = { on ->
                    if (on) confirmSuggest = true else whatsApp.setSuggest(false)
                }, renew = wa.suggestRenew)
            }),
            onSpeakerWhenUnfolded = {
                graph.prefs.speakerWhenUnfolded = it
                speakerWhenUnfolded = it
            },
            foldRows = { shape ->
                SpeakerWhenHalfFoldedRow(speakerWhenHalfFolded, {
                    graph.prefs.speakerWhenHalfFolded = it
                    speakerWhenHalfFolded = it
                }, shape)
            },
            onColours = {
                graph.prefs.wallpaperColours = it
                ColourChoice.wallpaper = it
            },
            updates = update.settingsRow,
        )
    }

    val assistantMessages = remember(allRows) {
        allRows.filter { r -> r.assistant.any { it == AssistantOutcome.MESSAGE } }.take(PAGE_ROWS)
    }
    val transcribedCalls = remember(allRows) {
        allRows.filter { r -> r.transcripts.any { it != null } }.take(PAGE_ROWS)
    }

    @Composable
    fun directory() {
        val health = statusState.status?.takeUnless { statusState.unreachable || statusState.paused || statusState.stale(System.currentTimeMillis()) }
        SettingsDirectory(
            phone = thisPhoneState,
            shared = sharedState,
            onOpen = { page ->
                if (top == Opened.Gateway && page != top) gateway.back()
                openSettings(page)
            },
            onBack = {
                if (top == Opened.Gateway) gateway.back()
                leaveSettings()
            },
            query = settingsQuery,
            onQuery = { settingsQuery = it },
            current = stack.getOrNull(settingsIndex + 1),
            aiStatus = aiStatusState.status,
            whatsapp = wa.shown,
            phones = !phonesState.notFound,
            gateway = !gatewayState.notFound,
            pixelState = health?.gateway?.let {
                when {
                    !StatusRules.paired(it.state) -> "Not paired"
                    it.online -> "Online"
                    else -> "Offline"
                }
            },
            serverState = if (statusState.unreachable) "Unreachable" else health?.let { LinkHealth.serverCaption(it.server, it.line) },
        )
    }

    @Composable
    fun detail(o: Opened) {
        when (o) {
            is Opened.Person -> person(o)
            is Opened.Conversation -> conversation(o.peer)
            Opened.NewMessage -> newMessage()
            is Opened.WaChat -> WhatsAppChatPane(
                controller = whatsApp,
                chatId = o.chatId,
                contacts = contacts,
                selfDeviceId = credentials.deviceId,
                visible = resumed && top == o,
                home = home,
                smsReady = sms.canCompose,
                textsDot = { peer -> drafts[peer].isNotEmpty() || smsMessages.values.any { it.peer == peer && SmsRules.unreadCount(listOf(it), sms.readUpTo, sms.baseline) > 0 } },
                guard = waGuard,
                zone = zone,
                today = today,
                onBack = backNav,
                onKeypad = keypadNav,
                onTexts = { peer, moved ->
                    // Only on the person's tap: what was in the texts draft stays first; nothing is sent.
                    if (moved != null) {
                        drafts[peer] = WhatsAppView.moveToSms(moved, drafts[peer])
                        notice = if (moved.isNotEmpty()) WhatsAppView.MOVED_TO_TEXTS else WhatsAppView.TEXTS_ROUTE
                    }
                    stack = stack.map { if (it == o) Opened.Conversation(peer) else it }.distinct()
                    if (twoPane) lane = MessageLane.TEXTS
                },
                onCall = { place(it) },
                onPage = { openSettings(Opened.WaPage) },
                onNotice = { notice = it },
            )
            is Opened.WaNew -> WhatsAppNewChatPane(
                controller = whatsApp,
                to = o.to,
                account = o.account,
                current = waAccount,
                contacts = contacts,
                zone = zone,
                today = today,
                onBack = backNav,
                onKeypad = keypadNav,
                onOpened = { id -> stack = stack.map { if (it == o) Opened.WaChat(id) else it }.distinct() },
                onPage = { openSettings(Opened.WaPage) },
                onNotice = { notice = it },
                smsReady = sms.canCompose,
                onTexts = { peer, moved ->
                    // As from a chat: only on the person's tap, after what the texts draft holds; nothing is sent.
                    drafts[peer] = WhatsAppView.moveToSms(moved, drafts[peer])
                    notice = if (moved.isNotEmpty()) WhatsAppView.MOVED_TO_TEXTS else WhatsAppView.TEXTS_ROUTE
                    stack = stack.map { if (it == o) Opened.Conversation(peer) else it }.distinct()
                    if (twoPane) lane = MessageLane.TEXTS
                },
            )
            Opened.WaPage -> WhatsAppPageRoute(activity, whatsApp, waGuard, home, onTop = top == Opened.WaPage, zone = zone, onBack = settingsBack, onKeypad = null)
            // Opened from Dial: a way back to the list (unfolded, back to the plain keypad).
            Opened.Keypad -> KeypadPage(onBack = if (twoPane) ::closeAll else ::pop) { keypadScreen() }
            Opened.Settings -> directory()
            is Opened.Local -> androidx.compose.runtime.key(o) { thisPhone(o) }
            Opened.Gateway -> GatewayRoute(
                controller = gateway,
                zone = zone,
                serverKind = ServerAddress.kindOf(credentials.apiBase),
                paused = line.disabled,
                onLeave = ::pop,
                onVpnSettings = { activity.open(Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) },
                onServerAddress = graph.addressChanger::open,
                batteryCare = { BatteryCareSection(sharedState, shared::changeCare) },
                pixelHealth = { PixelHealthEntry(status, PixelPart.WIDGETS) },
                pixelChart = { PixelHealthEntry(status, PixelPart.CHART) },
                remoteControl = {
                    RemoteControlSection(
                        state = gatewayState,
                        published = serverPageState.releases?.gateway?.versionName,
                        onCommand = gateway::askCommand,
                        onViewLogs = { push(Opened.GatewayLogs) },
                    )
                },
                callTiming = if (diagnosticsState.timingNotFound) null else ({ shape -> CallTimingRow(shape, diagnosticsState.timing) { push(Opened.CallTiming) } }),
            )
            Opened.EditFavourites -> EditFavouritesScreen(
                favourites = favouriteTiles,
                onClose = ::pop,
                onMove = { number, to -> changeFavourite(FavouriteChange.Move(number, to)) },
                onRemove = { changeFavourite(FavouriteChange.Remove(it)) },
                onAdd = { push(Opened.AddFavourite) },
                canEdit = fav.canEdit,
            )
            Opened.AddFavourite -> addFavourite()
            Opened.Status -> StatusRoute(status, zone, onBack = ::pop)
            Opened.QuietHours -> QuietHoursRoute(shared, onBack = settingsBack, onPickTime = { quietPicker = it })
            Opened.Phones -> PhonesRoute(phones, phonesGate, zone, onBack = ::pop, serverPin = credentials.pin)
            Opened.Server -> ServerPage(
                status = statusState,
                nowMs = System.currentTimeMillis(),
                zone = zone,
                onBack = settingsBack,
                appReleases = if (serverPageState.notFound) null else ({ shape ->
                    val line = ServerPageRules.releasesLine(serverPageState.releases, statusState.status, BuildConfig.VERSION_NAME)
                    AppReleasesRow(shape, line, line.startsWith(ServerPageRules.UPDATE_WAITING)) { push(Opened.AppReleases) }
                }),
                backups = if (serverPageState.notFound) null else ({ shape ->
                    val now = Instant.now()
                    BackupsRow(shape, ServerPageRules.backupsLine(serverPageState.backups, now, zone), ServerPageRules.backupsTone(serverPageState.backups, now)) {
                        push(Opened.Backups)
                    }
                }),
                eventLog = if (activityState.notFound) null else ({ shape -> EventLogRow(shape) { push(Opened.EventLog) } }),
                maintenance = if (serverPageState.notFound) null else ({
                    MaintenanceCard(
                        restart = serverPageState.restart,
                        gateNote = restartGateNote,
                        onRestart = { target ->
                            restartGateNote = null
                            restartGate.ask { r ->
                                when (r) {
                                    GateResult.OK -> if (stillOnServerPage) serverPage.ask(target)
                                    GateResult.CANCELLED -> Unit
                                    GateResult.NO_SCREEN_LOCK -> restartGateNote = ServerPageRules.NO_SCREEN_LOCK
                                    GateResult.LOCKED_OUT -> restartGateNote = PhonesRules.LOCKED_OUT
                                    GateResult.FAILED -> restartGateNote = "Couldn't confirm it's you. Try again."
                                }
                            }
                        },
                    )
                }),
            )
            Opened.EventLog -> EventLogPage(
                state = activityState,
                rows = remember(activityState.events, today, line.device?.name) {
                    ActivityRules.rows(activityState.events, line.device?.name ?: credentials.deviceName, Instant.now(), zone)
                },
                onBack = ::pop,
                onMore = activityLog::loadMore,
            )
            Opened.AppReleases -> AppReleasesPage(
                state = serverPageState,
                cards = serverPageState.releases?.let { ServerPageRules.releaseCards(it, statusState.status, BuildConfig.VERSION_NAME, Instant.now(), zone) },
                onBack = ::pop,
            )
            Opened.Backups -> BackupsPage(serverPageState, System.currentTimeMillis(), zone, onBack = ::pop)
            Opened.GatewayLogs -> GatewayLogsPage(diagnosticsState, System.currentTimeMillis(), zone, onBack = ::pop)
            Opened.CallTiming -> CallTimingPage(diagnosticsState, System.currentTimeMillis(), zone, onBack = ::pop)
            Opened.Assistant -> AssistantPage(
                state = sharedState,
                onChange = shared::changeReceptionist,
                onBack = settingsBack,
                messages = assistantMessages,
                onMessage = { row ->
                    val i = row.assistant.indexOfFirst { it == AssistantOutcome.MESSAGE }
                    row.callIds.getOrNull(i)?.let { push(Opened.Transcript(it)) }
                },
                voice = sharedState.shownReceptionist?.takeIf { !voicesState.notFound }?.let { r ->
                    { shape ->
                        VoiceRow(
                            shape = shape,
                            chosen = r.voice,
                            voices = voicesState,
                            onPlay = voices::toggle,
                            onPick = if (voicesState.voices.size > 1 && sharedState.canChangeReceptionist) ({ voices.pick(true) }) else null,
                        )
                    }
                },
            )
            Opened.Transcripts -> TranscriptsPage(
                state = sharedState,
                onChange = shared::changeTranscripts,
                onBack = settingsBack,
                calls = transcribedCalls,
                onCall = { row -> row.transcriptCallIds.firstOrNull()?.let { push(Opened.Transcript(it)) } },
                onVocabulary = { push(Opened.Vocabulary) },
            )
            Opened.Ai -> AiPage(
                state = sharedState,
                status = aiStatusState,
                onChange = shared::changeAi,
                onRetention = { days ->
                    val now = sharedState.shownAi?.retentionDays
                    if (now != null && AiRules.shortens(now, days)) retentionAsk = days
                    else if (now != days) shared.changeAi(AiSettingsPatch(retentionDays = days))
                },
                onBack = settingsBack,
            )
            is Opened.Transcript -> transcript(o.callId)
            Opened.Vocabulary -> VocabularyPage(
                state = vocabularyState,
                onBack = ::pop,
                onAdd = vocabulary::add,
                onRemove = vocabulary::remove,
                onRetry = vocabulary::open,
                onTyping = { if (vocabularyState.error != null) vocabulary.clearError() },
            )
        }
    }

    @Composable
    fun sheetFor(s: Sheet) {
        fun close() {
            sheet = null
        }
        when (s) {
            is Sheet.Favourite -> {
                val t = s.tile
                FavouriteSheet(
                    tile = t,
                    who = t.contactId?.let(contacts::contact)?.let { it.givenName ?: it.name },
                    canEdit = fav.canEdit,
                    onCall = {
                        close()
                        place(t.number)
                    },
                    onMessage = {
                        close()
                        openConversation(t.number, fromList = true)
                    },
                    onOpen = {
                        close()
                        openPerson(t.contactId, t.number, fromList = true)
                    },
                    onEdit = {
                        close()
                        show(Opened.EditFavourites)
                    },
                    onRemove = {
                        close()
                        changeFavourite(FavouriteChange.Remove(t.number))
                    },
                )
            }
            is Sheet.Number -> NumberSheet(
                title = s.title,
                subtitle = s.subtitle,
                avatar = s.avatar,
                starrable = FavouritesRules.normalize(s.number) != null,
                starred = fav.contains(s.number),
                canEdit = fav.canEdit,
                onStar = {
                    close()
                    toggleFavourite(s.number)
                },
                onCopy = {
                    close()
                    copyNumber(s.number)
                },
            )
        }
    }

    fun numberSheet(number: String) {
        val c = contacts.contactFor(number)
        val match = contacts.find(number)
        sheet = Sheet.Number(
            number = number,
            title = c?.name ?: PhoneFormat.display(number),
            subtitle = if (c != null) PhoneFormat.numberLine(number, match?.label) else PhoneFormat.kindLabel(number),
            avatar = c?.let { AvatarSpec.of(it.name) } ?: AvatarSpec.NUMBER,
        )
    }

    // ---- the Link tab ----
    val gatewayTicking = tab == HomeTab.LINK && gatewayState.status?.state.let { it == GatewayStatus.INVITED || it == GatewayStatus.CLAIMED }
    val gatewayNow = rememberClock(ticking = gatewayTicking)
    val linkState = linkTabState(
        status = statusState,
        shared = sharedState,
        gateway = gatewayState,
        layout = tiles,
        home = ServerAddress.kindOf(credentials.apiBase) == ServerAddress.Kind.HOME,
        paused = line.disabled,
        phonesOffered = !phonesState.notFound,
        // The Gateway's countdown ticks while an invitation is open; else the time of this read.
        nowMs = if (gatewayTicking) gatewayNow else System.currentTimeMillis(),
        zone = zone,
    )

    val unseenMissed = remember(entries, recents.seenUpTo) { RecentsRules.unseenCount(entries, recents.seenUpTo) }
    val unreadMessages = remember(smsMessages, sms.readUpTo, sms.baseline) { SmsRules.unreadCount(smsMessages.values, sms.readUpTo, sms.baseline) }
    val openSettingsButton: () -> Unit = { openSettings() }
    // The one dialog or sheet over Home; Back and the scrim close this same one.
    val overlayShown = homeOverlay(
        OverlayAsks(
            dialog = dialog != null,
            address = addressChange != null,
            update = update.dialog != null,
            gatewayCommand = gatewayState.commandAsked != null,
            restart = serverPageState.restart.asked != null,
            voices = voicesState.picking && sharedState.shownReceptionist != null,
            removeGateway = gatewayState.removeAsked,
            quietTime = quietPicker != null,
            phoneAsk = phonesState.ask != null,
            transcriptEdit = transcriptView.edit != null,
            summaryAsk = summaryAsk != null,
            retention = retentionAsk != null,
            tileEditor = tileEditor,
            suggest = confirmSuggest,
            sheet = sheet != null,
        ),
        top = top,
    )
    HomeScreen(
        tab = tab,
        twoPane = twoPane,
        hingeX = hingeX,
        unseenMissed = unseenMissed,
        // Texts and WhatsApp each count their own; the tab shows both.
        unreadMessages = unreadMessages + if (wa.shown) wa.unread else 0,
        onTab = { t ->
            if (t != tab && t != HomeTab.LINK) stack = stack.filterNot { it in Opened.LINK_PAGES }
            // The Link tab has no search bar: the search ends there.
            if (t == HomeTab.LINK) closeSearch()
            tab = t
        },
        onDial = ::openKeypad,
        detail = top?.let { o -> { detail(o) } },
        settingsList = if (twoPane && inSettings) ({ directory() }) else null,
        liveCall = liveText,
        onReturnToCall = activity::openCallScreen,
        assistantCall = assistantCall?.text,
        onAssistantCall = { openAssistantCall(pickUp = false) },
        notice = notice,
        banner = update.banner,
        undo = deleting.undo?.let { u -> UndoBar(u.text) { deletes.undo() } },
        // Unfolded, All and Missed sit beside the Calls title (the board's `.ltrow`).
        titleTrailing = if (twoPane && tab == HomeTab.CALLS) {
            { CallsFilter(recentsState, onFilter = { missedOnly = it }, onRefresh = { account.refreshRecentsSoon() }) }
        } else {
            null
        },
        searchBar = {
            LinkSearchBar(
                state = searchState,
                onActivate = { searching = true },
                onQuery = { query = it },
                onClose = ::closeSearch,
                signal = {
                    SignalChipEntry(status) {
                        closeSearch()
                        tab = HomeTab.LINK
                    }
                },
                onSettings = openSettingsButton,
                onNewMessage = if (tab == HomeTab.MESSAGES) ({
                    // On the lane the list shows: WhatsApp's New message from the WhatsApp lane.
                    newMsg = newMsg.copy(lane = if (wa.shown) lane else MessageLane.TEXTS)
                    newToError = null
                    show(Opened.NewMessage)
                }) else null,
            )
        },
        searchResults = if (searching) {
            {
                SearchResults(
                    state = searchState,
                    onOpen = { row -> openPerson(row.contactId, row.number, fromList = true) },
                    onCall = { row -> place(row.number) },
                    onOpenCall = { row ->
                        val n = row.callBack
                        val t = row.transcriptCallIds.firstOrNull()
                        if (n != null) openPerson(null, n, fromList = true) else if (t != null) show(Opened.Transcript(t))
                    },
                    onOpenText = { row ->
                        lane = MessageLane.TEXTS
                        openConversation(row.peer, fromList = true)
                    },
                    onOpenConversation = { row -> show(Opened.Transcript(row.callId)) },
                    onOpenWhatsApp = { row ->
                        row.chatId?.let { id ->
                            lane = MessageLane.WHATSAPP
                            // A chat older than the list's first page opens from the hit itself.
                            whatsApp.openSearchHit(id)
                            show(Opened.WaChat(id))
                        }
                    },
                    onMoreConversations = conversationSearch::more,
                    onRetryConversations = conversationSearch::retry,
                )
            }
        } else {
            null
        },
        contacts = {
            ContactsScreen(
                state = contactsState,
                onOpenContact = { c -> openPerson(c.id, c.defaultNumber.callable ?: ContactNumber.dialable(c.defaultNumber.number), fromList = true) },
                onAllowContacts = ::askForContacts,
                onNotNow = {
                    graph.prefs.contactsCardDismissed = true
                    cardDismissed = true
                },
                onLineBanner = { openSettings(Opened.Local.CONNECTION) },
            )
        },
        messages = {
            val texts = @Composable {
                MessagesScreen(
                    state = inboxState,
                    onOpen = { row -> openConversation(row.peer, fromList = true) },
                    onRefresh = messages::pullToRefresh,
                    onLongPress = { row -> numberSheet(row.peer) },
                    onLineBanner = { openSettings(Opened.Local.CONNECTION) },
                    onDelete = { row ->
                        deletes.deleteConversation(row.peer)
                        // Unfolded, its conversation on the right closes with it.
                        stack = stack.filterNot { it == Opened.Conversation(row.peer) }
                    },
                    footer = if (wa.shown) TEXTS_LANE_FOOTER else null,
                    header = if (wa.shown) TEXTS_LANE_HEADER else null,
                )
            }
            if (wa.shown) {
                MessageLanes(
                    lane = lane,
                    whatsAppUnread = wa.unread,
                    textsUnread = unreadMessages,
                    onLane = { lane = it },
                    whatsAppWarn = WhatsAppView.laneWarn(wa.status, wa.offline, wa.disabled),
                    whatsApp = {
                        WhatsAppInbox(
                            state = waInbox,
                            onOpen = { row ->
                                // A first message without its chat yet opens as it is: no lookup, nothing sent.
                                whatsAppRowOpens(row, waAccount)?.let(::show)
                            },
                            onLaneAction = { a ->
                                when {
                                    a != WhatsAppLaneLine.Action.RESUME -> openSettings(Opened.WaPage, replace = true)
                                    home -> waGuard.resume(whatsApp) { whatsAppListStillShown }
                                    else -> notice = WhatsAppView.AWAY
                                }
                            },
                            onEmptyButton = { openSettings(Opened.WaPage, replace = true) },
                            onRefresh = { whatsApp.refresh() },
                            onMoreChats = whatsApp::loadMoreChats,
                        )
                    },
                    texts = texts,
                )
            } else {
                texts()
            }
        },
        keypad = { keypadScreen() },
        link = {
            LinkTabScreen(
                state = linkState,
                onHealth = { show(Opened.Status) },
                onSettings = openSettingsButton,
                activitySelected = twoPane && top == Opened.EventLog,
                activity = remember(activityState.events, activityState.notFound, today, line.device?.name) {
                    activitySetup(ActivityRules.rows(activityState.events, line.device?.name ?: credentials.deviceName, Instant.now(), zone), activityState.notFound)
                },
                onActivity = { show(Opened.EventLog) },
                setupFirst = twoPane,
            )
        },
        linkPane = { StatusRoute(status, zone, onBack = null) },
        calls = {
            RecentsScreen(
                state = recentsState,
                onFilter = { missedOnly = it },
                onRowClick = { row ->
                    if (twoPane) {
                        // Unfolded: the call's person on the right.
                        val n = row.callBack
                        val t = row.transcriptCallIds.firstOrNull()
                        if (n != null) {
                            selectedId = row.callId
                            openPerson(null, n, fromList = true)
                        } else if (t != null) {
                            // A withheld number has no person page: its transcript instead.
                            selectedId = row.callId
                            show(Opened.Transcript(t))
                        }
                    } else {
                        expandedId = if (expandedId == row.callId) null else row.callId
                    }
                },
                onCallBack = { row -> row.callBack?.let(::place) },
                onRefresh = { account.refreshRecentsSoon() },
                onMessage = { row -> row.callBack?.let { openConversation(it, fromList = true) } },
                onOpen = { row ->
                    row.callBack?.let {
                        selectedId = row.callId
                        openPerson(null, it, fromList = true)
                    }
                },
                onLongPress = { row -> row.callBack?.let(::numberSheet) },
                onTranscript = { push(Opened.Transcript(it)) },
                onLineBanner = { openSettings(Opened.Local.CONNECTION) },
                onDelete = { row ->
                    deletes.deleteCalls(row.callIds)
                    if (expandedId == row.callId) expandedId = null
                    if (selectedId == row.callId) {
                        // Unfolded, the person opened from this row closes with it.
                        selectedId = null
                        if (twoPane && top is Opened.Person) closeAll()
                    }
                },
                showFilter = !twoPane,
                header = {
                    assistantCall?.let { a ->
                        LiveCardEntry(
                            AssistantLiveUi(
                                who = a.who,
                                sinceMs = if (liveId == a.callId) liveSince else System.currentTimeMillis(),
                                suspectedSpam = a.suspectedSpam,
                            ),
                            onListen = { openAssistantCall(pickUp = false) },
                            onPickUp = { openAssistantCall(pickUp = true) },
                        )
                    }
                    FavouritesRow(
                        state = favouritesState,
                        onOpen = { t -> openPerson(t.contactId, t.number, fromList = true) },
                        onMenu = { sheet = Sheet.Favourite(it) },
                        onEdit = { if (fav.canEdit) show(Opened.EditFavourites) else notice = OFFLINE_NOTICE },
                        onAdd = { if (fav.canEdit) show(Opened.AddFavourite) else notice = OFFLINE_NOTICE },
                    )
                },
            )
        },
        overlay = when (overlayShown) {
            HomeOverlay.DIALOG -> when (dialog) {
                is HomeDialog.SignOut -> {
                    { SignOutDialog(busy = dialog.busy, onCancel = vm::dismissDialog, onSignOut = vm::signOut) }
                }
                is HomeDialog.Offline -> {
                    { OfflineSignOutDialog(deviceId = dialog.deviceId, onCancel = vm::dismissDialog, onSignOutHere = vm::signOutHere) }
                }
                HomeDialog.Licences -> {
                    { LicencesDialog(onClose = vm::dismissDialog) }
                }
                null -> null
            }
            HomeOverlay.ADDRESS -> addressChange?.let { a ->
                {
                    val changer = graph.addressChanger
                    ChangeAddressDialog(
                        state = a,
                        onInput = changer::setInput,
                        onUseAgain = changer::useAgain,
                        onCheck = changer::check,
                        onSwitch = changer::confirm,
                        onCancel = changer::cancel,
                    )
                }
            }
            HomeOverlay.UPDATE -> update.dialog
            HomeOverlay.GATEWAY_COMMAND -> gatewayState.commandAsked?.let { kind ->
                { CommandSheet(kind, onCancel = gateway::dismissCommand, onConfirm = { gateway.command(kind) }) }
            }
            HomeOverlay.RESTART -> serverPageState.restart.asked?.let { target ->
                { RestartSheet(target, onCancel = serverPage::dismiss, onRestart = serverPage::restart) }
            }
            HomeOverlay.VOICES -> sharedState.shownReceptionist?.let { r ->
                {
                    VoicePickerSheet(
                        voices = voicesState,
                        chosen = r.voice,
                        onChoose = { id ->
                            voices.pick(false)
                            if (id != r.voice) shared.changeReceptionist(ReceptionistPatch(voice = id))
                        },
                        onPlay = voices::toggle,
                    )
                }
            }
            HomeOverlay.REMOVE_GATEWAY -> {
                {
                    val st = gatewayState.status
                    RemoveGatewayDialog(
                        bothOff = st != null && !st.switches.calls && !st.switches.sms,
                        onCancel = gateway::dismissRemove,
                        onRemove = gateway::remove,
                    )
                }
            }
            HomeOverlay.QUIET_TIME -> quietPicker?.let { which ->
                {
                    val q = sharedState.shown
                    QuietTimeDialog(
                        which = which,
                        time = (if (which == QuietTime.FROM) q?.from else q?.until).orEmpty(),
                        onCancel = { quietPicker = null },
                        onSet = { time ->
                            quietPicker = null
                            shared.change(if (which == QuietTime.FROM) QuietHoursPatch(from = time) else QuietHoursPatch(until = time))
                        },
                    )
                }
            }
            HomeOverlay.PHONE_ASK -> phonesState.ask?.let { ask ->
                {
                    when (ask) {
                        is PhoneAsk.Remove -> RemovePhoneDialog(ask.phone, onCancel = phones::dismissAsk, onRemove = { phones.remove(ask.phone) })
                        is PhoneAsk.Rename -> PhoneNameDialog(
                            title = PhonesRules.RENAME_TITLE,
                            body = null,
                            initial = ask.phone.name,
                            confirm = "Rename",
                            onCancel = phones::dismissAsk,
                            onConfirm = { phones.rename(ask.phone, it) },
                        )
                        PhoneAsk.Add -> PhoneNameDialog(
                            title = PhonesRules.ADD_TITLE,
                            body = PhonesRules.ADD_BODY,
                            initial = "",
                            confirm = "Make code",
                            onCancel = phones::dismissAsk,
                            onConfirm = { phones.makeCode(it) },
                        )
                    }
                }
            }
            HomeOverlay.SUGGEST -> {
                {
                    SuggestRepliesDialog(onCancel = { confirmSuggest = false }, onConfirm = {
                        confirmSuggest = false
                        whatsApp.setSuggest(true)
                    })
                }
            }
            HomeOverlay.TILE_EDITOR -> {
                {
                    val offeredTiles = linkTiles(sharedState, gatewayState)
                    TileEditorSheet(
                        layout = tiles,
                        offered = offeredTiles.map { it.id }.toSet(),
                        onMove = { id, by ->
                            tiles = LinkTiles.move(tiles, id, by, among = offeredTiles.map { it.id }.toSet())
                            graph.prefs.linkTiles = LinkTiles.encode(tiles)
                        },
                        onToggle = { id ->
                            tiles = LinkTiles.toggle(tiles, id)
                            graph.prefs.linkTiles = LinkTiles.encode(tiles)
                        },
                    )
                }
            }
            HomeOverlay.TRANSCRIPT_EDIT -> transcriptView.edit?.let { edit ->
                val callId = transcriptView.callId
                val turn = transcriptView.transcript?.let { t -> callId?.let { TranscriptRules.turns(t, transcriptRemoteName(it)).getOrNull(edit.index) } }
                turn?.let {
                    {
                        TranscriptEditDialog(
                            turn = it,
                            sending = edit.sending,
                            error = edit.error,
                            onCancel = transcripts::cancelEdit,
                            onSave = transcripts::saveEdit,
                        )
                    }
                }
            }
            HomeOverlay.SUMMARY_ASK -> summaryAsk?.let { ask ->
                {
                    when (ask) {
                        is SummaryAsk.CallBack -> CallBackDialog(
                            callBack = ask.callBack,
                            name = ask.name,
                            onCancel = { summaryAsk = null },
                            onCall = {
                                summaryAsk = null
                                place(ask.callBack.number)
                            },
                        )
                        is SummaryAsk.Plan -> SummaryActionDialog(
                            draft = ask.draft,
                            now = ZonedDateTime.now(zone),
                            error = ask.error,
                            onCancel = { summaryAsk = null },
                            onConfirm = { d ->
                                val (begin, end) = SummaryActionRules.times(d, zone)
                                val notes = SummaryActionRules.notes(d, summaryForActions)
                                val chooser = if (d.kind == SummaryActionRules.Kind.REMINDER) SummaryActionRules.REMINDER_TITLE else SummaryActionRules.EVENT_TITLE
                                summaryAsk = null
                                // The chooser lets the owner pick the app (and says so when none can take it).
                                activity.open(SystemAccess.calendarIntent(d.title, begin, end, notes, chooser))
                            },
                        )
                    }
                }
            }
            HomeOverlay.RETENTION -> retentionAsk?.let { days ->
                {
                    RetentionDialog(
                        days = days,
                        onCancel = { retentionAsk = null },
                        onConfirm = {
                            retentionAsk = null
                            shared.changeAi(AiSettingsPatch(retentionDays = days))
                        },
                    )
                }
            }
            HomeOverlay.SHEET -> sheet?.let { s -> { sheetFor(s) } }
            null -> null
        },
        // Back and a tap on the scrim close the overlay that shows, never one waiting under another page.
        onDismissOverlay = {
            when (overlayShown) {
                HomeOverlay.DIALOG -> vm.dismissDialog()
                HomeOverlay.ADDRESS -> graph.addressChanger.cancel()
                HomeOverlay.UPDATE -> update.closeDialog()
                HomeOverlay.GATEWAY_COMMAND -> gateway.dismissCommand()
                HomeOverlay.RESTART -> serverPage.dismiss()
                HomeOverlay.VOICES -> voices.pick(false)
                HomeOverlay.REMOVE_GATEWAY -> gateway.dismissRemove()
                HomeOverlay.QUIET_TIME -> quietPicker = null
                HomeOverlay.PHONE_ASK -> phones.dismissAsk()
                HomeOverlay.TRANSCRIPT_EDIT -> transcripts.cancelEdit()
                HomeOverlay.SUMMARY_ASK -> summaryAsk = null
                HomeOverlay.RETENTION -> retentionAsk = null
                HomeOverlay.SUGGEST -> confirmSuggest = false
                HomeOverlay.TILE_EDITOR -> tileEditor = false
                HomeOverlay.SHEET, null -> sheet = null
            }
        },
    )
}

/** The Assistant and Transcripts pages list this many recent calls. */
private const val PAGE_ROWS = 8

/** The assistant's live card, with its own clock: the time ticks here, not in the whole home. */
@Composable
private fun LiveCardEntry(live: AssistantLiveUi, onListen: () -> Unit, onPickUp: () -> Unit) {
    val now = rememberClock(ticking = true)
    LiveAssistantCard(live, now, onListen, onPickUp)
}

/**
 * The Link tab as HomeRoute shows it: the head line, the health card, the tiles in this phone's
 * order ([layout]) and the setup rows. [home]: this phone uses the server's home address.
 */
internal fun linkTabState(
    status: StatusState,
    shared: SettingsState,
    gateway: GatewayState,
    layout: LinkTiles.Layout,
    home: Boolean,
    paused: Boolean,
    phonesOffered: Boolean,
    nowMs: Long,
    zone: ZoneId,
): LinkTabUiState {
    val health = status.status
    val offered = linkTiles(shared, gateway)
    return LinkTabUiState(
        headLine = LinkHealth.headLine(if (home) "At home" else "Through Tailscale", status.answeredAtMs, nowMs),
        card = LinkHealth.card(
            health,
            status.notFound,
            status.unreachable,
            status.paused || paused,
            status.stale(nowMs),
            status.serverNow(nowMs),
            zone,
        ),
        tiles = layout.shown.mapNotNull { id -> offered.firstOrNull { it.id == id } },
        server = SetupUi(
            line = when {
                health != null -> "${LinkHealth.serverCaption(health.server, health.line)} · Link ${health.server.version}"
                status.unreachable -> "Can't reach the Link server"
                status.notFound -> "Status unavailable"
                else -> "Checking…"
            },
            facts = health?.let(::serverFacts).orEmpty(),
        ),
        // Hidden on an older Link without the Gateway (its line is null then).
        gateway = (if (paused) gateway.copy(paused = true) else gateway).settingsLine(nowMs, zone)?.let { l ->
            val g = health?.gateway?.takeIf { StatusRules.paired(it.state) && it.online }
            SetupUi(
                line = l.text,
                facts = g?.battery?.let { b ->
                    val temp = StatusRules.temperature(b)
                    listOf(
                        StatusRules.battery(b).value to StatusRules.Tone.NONE,
                        temp.value to (if (temp.tone == StatusRules.Tone.GOOD) StatusRules.Tone.NONE else temp.tone),
                    )
                }.orEmpty(),
                bars = if (g != null) status.bars(nowMs) else null,
            )
        },
        phones = if (phonesOffered) SetupUi(health?.let { LinkHealth.phonesCaption(it.phones) } ?: "Not checked") else null,
    )
}

/** The status tiles available on this server, before local visibility and order are applied. */
internal fun linkTiles(shared: SettingsState, gateway: GatewayState): List<TileUi> = buildList {
    shared.shown?.takeIf { shared.available }?.let { q ->
        val zone = QuietHoursRules.zone(shared.settings?.timeZone)
        add(TileUi(LinkTiles.Id.QUIET_HOURS, QuietHoursRules.summary(q), on = q.active,
            note = QuietHoursRules.statusLine(q, zone), pending = shared.sending != null))
    }
    shared.shownReceptionist?.let { r ->
        add(
            TileUi(
                LinkTiles.Id.ASSISTANT,
                if (r.enabled) "After ${ReceptionistRules.seconds(r.answerAfterS)}" else "Off",
                on = r.enabled,
                pending = shared.sendingReceptionist != null,
            ),
        )
    }
    shared.shownTranscripts?.let { t ->
        add(
            TileUi(
                LinkTiles.Id.TRANSCRIPTS,
                if (t.enabled) "On" else "Off",
                on = t.enabled,
                pending = shared.sendingTranscripts != null,
            ),
        )
    }
    gateway.status?.takeIf { StatusRules.paired(it.state) }?.let {
        val calls = gateway.switchOn(true)
        val texts = gateway.switchOn(false)
        add(TileUi(LinkTiles.Id.PIXEL_CALLS, if (calls) "On" else "Off", on = calls, pending = gateway.pending(true)))
        add(TileUi(LinkTiles.Id.PIXEL_TEXTS, if (texts) "On" else "Off", on = texts, pending = gateway.pending(false)))
    }
}

/**
 * A conversation with its composer's text held here, not in [HomeRoute]: a character
 * typed recomposes this pane only. The text is written to [drafts] as it changes, so
 * it is back when the conversation opens again (also after a fold or a restart).
 * [onSend] sends a checked body and says whether it went.
 */
@Composable
private fun ConversationPane(
    peer: String,
    drafts: Drafts,
    maxChars: Int,
    title: String,
    subtitle: String?,
    items: List<ThreadItem>,
    callable: Boolean,
    banner: String?,
    blocked: String?,
    onBack: (() -> Unit)?,
    onKeypad: (() -> Unit)?,
    onCall: () -> Unit,
    onSend: (String) -> Boolean,
    onAction: (ThreadItem.Bubble, BubbleAction) -> Unit,
    onTitle: (() -> Unit)?,
    onDeleteBubble: (ThreadItem.Bubble) -> Unit,
    lanes: (@Composable () -> Unit)? = null,
    route: String? = null,
) {
    var text by remember(peer, drafts) { mutableStateOf(drafts[peer]) }
    val check = remember(text, maxChars) { SmsRules.checkBody(text, maxChars) }
    ConversationScreen(
        state = ConversationUiState(
            title = title,
            subtitle = subtitle,
            items = items,
            callable = callable,
            banner = banner,
            composer = ComposerState(text = text, check = check, blocked = blocked, route = route),
            avatar = remember(peer, title) { conversationAvatar(peer, title) },
        ),
        onBack = onBack,
        onKeypad = onKeypad,
        onCall = onCall,
        onText = { next ->
            text = next
            drafts[peer] = next
        },
        onSend = {
            if (check.ok && onSend(check.normalized)) {
                text = ""
                drafts[peer] = ""
            }
        },
        onAction = onAction,
        onTitle = onTitle,
        onDeleteBubble = onDeleteBubble,
        lanes = lanes,
    )
}

/** A call's detail: what the assistant did on it (contract 4.16), from its history entry. */
internal fun assistantDetail(a: HistoryAssistant): AssistantDetail {
    val m = a.message?.takeIf { a.outcome == AssistantOutcome.MESSAGE }
    val number = m?.callbackNumber?.takeIf { it.isNotBlank() }
    return AssistantDetail(
        title = ReceptionistRules.outcomeTitle(a.outcome),
        message = m != null,
        urgent = m?.urgent == true,
        name = m?.callerName?.takeIf { it.isNotBlank() },
        reason = m?.reason?.takeIf { it.isNotBlank() },
        callbackNumber = number,
        callbackDisplay = number?.let(ReceptionistRules::callbackDisplay),
        callbackRefused = CallbackRules.refusal(number),
    )
}

/**
 * Board 3's page for a contact, or for a number that isn't one: the actions on the
 * default number, the numbers, and their calls and texts (20, then “Show all”).
 * Null when there is nothing left to show (the contact went and no number is known).
 */
internal fun personState(
    page: Opened.Person,
    contact: Contact?,
    favourites: List<String>,
    canEdit: Boolean,
    history: List<HistoryEntry>,
    sms: Collection<SmsMessage>,
    selfDeviceId: String?,
    zone: ZoneId,
    today: LocalDate,
    all: Boolean,
    compact: Boolean,
): PersonUiState? {
    val favouriteKeys = People.favouriteKeys(favourites)
    fun isFavourite(n: String?) = n != null && FavouritesRules.normalize(n)?.let { it in favouriteKeys } == true
    if (contact != null) {
        val default = contact.defaultNumber
        val number = default.shown
        val timeline = People.timeline(
            contact.keys,
            contact.numbers.filter { it.key != null }.associate { it.key!! to it.label },
            history, sms, selfDeviceId, zone, today,
        )
        return PersonUiState(
            title = contact.name,
            avatar = contact.avatar,
            contact = true,
            contactId = contact.id,
            numbers = contact.numbers.map {
                val callable = it.callable
                PersonNumberRow(
                    number = it.shown,
                    display = it.shownDisplay,
                    label = it.label,
                    favourite = isFavourite(callable),
                    callable = callable != null,
                )
            },
            number = number,
            callable = default.callable != null,
            favourite = isFavourite(default.callable),
            canStar = canEdit,
            refusal = (NumberRules.normalizeOutbound(number) as? NumberCheck.Refused)?.reason,
            timeline = if (all) timeline else timeline.take(People.TIMELINE_FIRST),
            hasMore = !all && timeline.size > People.TIMELINE_FIRST,
            compact = compact,
        )
    }
    val raw = page.number ?: return null
    val check = NumberRules.normalizeOutbound(raw)
    val number = (check as? NumberCheck.Allowed)?.e164 ?: raw
    val key = ContactNumber.key(number)
    val timeline = People.timeline(setOfNotNull(key), emptyMap(), history, sms, selfDeviceId, zone, today)
    return PersonUiState(
        title = PhoneFormat.display(number),
        subtitle = PhoneFormat.kindLabel(number),
        avatar = if (number == NumberRules.VOICEMAIL) AvatarSpec.of(PhoneFormat.VOICEMAIL_NAME) else AvatarSpec.NUMBER,
        contact = false,
        number = number,
        callable = check is NumberCheck.Allowed,
        favourite = isFavourite(number),
        canStar = canEdit,
        refusal = (check as? NumberCheck.Refused)?.reason,
        timeline = if (all) timeline else timeline.take(People.TIMELINE_FIRST),
        hasMore = !all && timeline.size > People.TIMELINE_FIRST,
        compact = compact,
    )
}

/**
 * Add favourite (board 2): with nothing typed, the suggestions and then every
 * contact; typing filters the contacts by name or number ([ContactSearch]) and
 * offers a whole typed number on its own. One star per number.
 *
 * [favouriteKeys] ([People.favouriteKeys] of [favourites]) answers “is it starred”
 * with one set lookup per number; the contacts' rows come from what the index
 * worked out once (formatted numbers, avatars, folded names).
 */
internal fun addFavouriteState(
    query: String,
    favourites: List<String>,
    suggested: List<SuggestedFavourite>,
    index: ContactIndex,
    canEdit: Boolean,
    favouriteKeys: Set<String> = People.favouriteKeys(favourites),
): AddFavouriteUiState {
    fun starred(n: String) = FavouritesRules.normalize(n)?.let { it in favouriteKeys } ?: false
    val q = query.trim()
    val suggestedRows = if (q.isNotEmpty()) {
        emptyList()
    } else {
        suggested.map { s ->
            val c = index.contactFor(s.number)
            StarRow(
                number = s.number,
                title = c?.name ?: PhoneFormat.display(s.number),
                subtitle = listOfNotNull(if (c != null) PhoneFormat.display(s.number) else PhoneFormat.kindLabel(s.number), s.line).joinToString(" · "),
                avatar = c?.avatar ?: AvatarSpec.NUMBER,
                starred = starred(s.number),
            )
        }
    }
    val search = if (q.isEmpty()) null else ContactSearch.Query(q)
    val folded = search?.folded?.takeIf { it.isNotEmpty() }
    val hits = search?.digits?.let(index::numberHits)
    val groups = ArrayList<StarGroup>()
    for (i in index.contacts.indices) {
        val c = index.contacts[i]
        val byName = search == null || (folded != null && index.nameAt(i, folded) >= 0)
        val numbers = when {
            byName -> c.numbers
            hits == null -> continue
            else -> {
                val list = ArrayList<ContactNumberEntry>(2)
                for (e in index.firstEntry(i) until index.firstEntry(i + 1)) if (hits[e]) list += index.entry(e)
                list
            }
        }
        if (numbers.isEmpty()) continue
        val single = numbers.size == 1
        groups += StarGroup(
            title = c.name,
            avatar = c.avatar,
            rows = numbers.map { n ->
                val callable = n.callable
                val shown = n.shown
                StarRow(
                    number = shown,
                    title = n.shownDisplay,
                    subtitle = if (single) n.shownLine else n.label ?: PhoneFormat.kindLabel(shown),
                    avatar = null,
                    // A callable number is normalized already: its own form is what the set holds.
                    starred = callable != null && callable in favouriteKeys,
                    callable = callable != null,
                )
            },
        )
    }
    val typedNumber = q.takeIf { t -> t.none { it.isLetter() } }?.let { FavouritesRules.normalize(it) }
    val typed = typedNumber?.takeIf { n -> groups.none { g -> g.rows.any { it.number == n } } }?.let { n ->
        StarRow(n, PhoneFormat.display(n), PhoneFormat.kindLabel(n), AvatarSpec.NUMBER, starred(n))
    }
    return AddFavouriteUiState(
        query = query,
        suggested = suggestedRows,
        contacts = groups,
        typed = typed,
        canEdit = canEdit,
        full = favourites.size >= FavouritesRules.MAX,
    )
}

/**
 * Runs [lock] when the app really stops: it goes to the background or the phone locks. A
 * rotation or a fold recreates the activity and stops it too; that keeps access, so an open
 * code stays and the check doesn't ask again.
 */
@Composable
internal fun LockOnStop(activity: Activity, lock: () -> Unit) {
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (!activity.isChangingConfigurations) lock() }
}

/**
 * Runs [end] when its page is no longer on top ([onPage] turns false) and when the app really
 * stops ([LockOnStop]): what a check allowed (the restart's confirm sheet) lasts only while the
 * page stays in front. A rotation or a fold keeps it.
 */
@Composable
internal fun EndsWithThePage(activity: Activity, onPage: Boolean, end: () -> Unit) {
    LockOnStop(activity, end)
    LaunchedEffect(onPage) { if (!onPage) end() }
}
