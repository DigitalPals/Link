package nl.digitalpals.link.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.digitalpals.link.api.WhatsAppChat
import nl.digitalpals.link.api.WhatsAppChatKind
import nl.digitalpals.link.api.WhatsAppSearchHit
import nl.digitalpals.link.api.WhatsAppState
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.NumberCheck
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.domain.Tone
import nl.digitalpals.link.domain.WhatsAppAction
import nl.digitalpals.link.domain.WhatsAppAttachment
import nl.digitalpals.link.domain.WhatsAppChatRow
import nl.digitalpals.link.domain.WhatsAppItem
import nl.digitalpals.link.domain.WhatsAppPhotoLoad
import nl.digitalpals.link.domain.WhatsAppPhotoRules
import nl.digitalpals.link.domain.WhatsAppPhotoSlot
import nl.digitalpals.link.domain.WhatsAppRules
import nl.digitalpals.link.domain.WhatsAppTick
import nl.digitalpals.link.domain.WhatsAppView
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.store.PhotoProvider
import nl.digitalpals.link.store.WhatsAppController
import nl.digitalpals.link.store.WhatsAppUiState

/*
 * From the WhatsApp controller's state to the screens' plain state, and the screens' taps back
 * to the controller (docs/android-app.md, WhatsApp). The composer's text lives in the pane, so a
 * character typed recomposes only the chat.
 */

/**
 * The WhatsApp lane's list. [selected] is the row open beside it unfolded ([WhatsAppChatRow.key]);
 * [account] is the linked account WhatsApp on this phone belongs to ([whatsAppAccount]): its own
 * first messages without a chat yet show as rows, also offline, never on a paused phone.
 */
internal fun whatsAppInboxUi(s: WhatsAppUiState, contacts: ContactLookup, now: Instant, zone: ZoneId, today: LocalDate, selected: String?, account: String? = null): WhatsAppInboxUi {
    val rows = WhatsAppView.rows(s.chats.values, contacts, s.typing, s.pending, now, zone, today, account.takeUnless { s.disabled })
    return WhatsAppInboxUi(
        rows = rows,
        lane = if (s.disabled) WhatsAppView.DISABLED_LANE else WhatsAppView.laneLine(s.status, s.offline),
        empty = if (s.disabled) WhatsAppView.DISABLED else WhatsAppView.empty(s.status, s.offline),
        // A first message shows while the chats are still on their way (or can't come, offline).
        loading = s.status?.stateValue?.canRead == true && !s.chatsLoaded && rows.isEmpty(),
        refreshing = s.refreshing,
        selected = selected,
        moreChats = s.moreChats,
    )
}

/**
 * The linked account (`linked_at`) WhatsApp on this phone belongs to after [s], with [was] the one
 * before: its own while linked; [was] while that can't be told (no status yet, a phone paused in
 * Link, the service unavailable); null once nothing is linked or the server has no WhatsApp (an
 * older server, a sign-out, another server). A first message's page and New message's WhatsApp
 * number belong to one account: when this changes they go.
 */
internal fun whatsAppAccount(was: String?, s: WhatsAppUiState): String? {
    if (!s.shown) return null
    val status = s.status
    if (s.disabled || status == null || status.stateValue == WhatsAppState.UNAVAILABLE) return was
    return if (status.stateValue.linked) status.account?.linkedAt else null
}

/**
 * What a change to WhatsApp on Link is asked for: the linked account (its `linked_at`), "" while
 * none is linked, or null while this phone can't change it (no WhatsApp on the server, a phone
 * paused in Link, no status yet, the service unavailable, a link without its account).
 */
internal fun whatsAppScope(s: WhatsAppUiState): String? {
    val status = s.status ?: return null
    if (!s.shown || s.disabled) return null
    val state = status.stateValue
    return when {
        state == WhatsAppState.UNAVAILABLE -> null
        state.linked -> status.account?.linkedAt
        else -> ""
    }
}

/** An approval asked for in [asked] ([whatsAppScope]) still counts in [now]: the same WhatsApp, still one this phone may change. */
internal fun whatsAppStill(asked: String?, now: WhatsAppUiState): Boolean = asked != null && whatsAppScope(now) == asked

/** Search hits as rows: a chat that matched by name or number, or one of its messages that matched. */
internal fun whatsAppSearchRows(hits: List<WhatsAppSearchHit>, contacts: ContactLookup, zone: ZoneId, today: LocalDate): List<WhatsAppChatRow> =
    hits.map { h ->
        val row = WhatsAppView.row(h.chat, contacts, null, emptyList(), zone, today)
        val m = h.message ?: return@map row
        val at = nl.digitalpals.link.domain.Timestamps.parse(m.createdAt) ?: row.lastAt
        val text = when {
            m.revoked == true -> "This message was deleted"
            m.text.isNullOrBlank() -> WhatsAppView.mediaWord(m.kindValue, m.durationS)
            else -> m.text.replace('\n', ' ')
        }
        row.copy(preview = text, previewTone = Tone.NORMAL, tick = WhatsAppTick.NONE, media = null, typing = false, unread = 0, time = SmsRules.rowTime(at, zone, today), lastAt = at)
    }

/** Where the chat's route line says the message goes, and whether that is a warning. */
private fun routeLine(s: WhatsAppUiState): Pair<String, Boolean> = when {
    s.offline -> "WhatsApp · can't reach the Link server" to true
    else -> when (s.status?.stateValue) {
        WhatsAppState.CONNECTED -> WhatsAppView.LINKED_ROUTE to false
        WhatsAppState.CONNECTING -> "WhatsApp · connecting" to false
        WhatsAppState.PAUSED -> "WhatsApp · paused on Link" to true
        WhatsAppState.DISCONNECTED, WhatsAppState.BLOCKED -> "WhatsApp · not connected" to true
        null -> "WhatsApp" to false
        else -> "WhatsApp · not linked" to true
    }
}

/** The bar over the composer while it can't send: why, and what the person may do about it. */
private fun offlineBar(s: WhatsAppUiState, chat: WhatsAppChat?, smsPeer: String?, smsReady: Boolean, firstName: String): WhatsAppOffline? {
    val block = WhatsAppView.sendBlock(s.status, chat, s.offline) ?: return null
    if (s.offline || s.status == null) return WhatsAppOffline(block, warn = s.offline)
    if (chat != null && !chat.canSend) return WhatsAppOffline(block, warn = false)
    val instead = if (smsPeer != null && smsReady) "Text $firstName instead" else null
    return when (s.status.stateValue) {
        WhatsAppState.PAUSED -> WhatsAppOffline(block, primary = "Resume", textInstead = instead)
        WhatsAppState.UNLINKED, WhatsAppState.LINKING, WhatsAppState.LOGGED_OUT, WhatsAppState.ACCOUNT_MISMATCH ->
            WhatsAppOffline(block, primary = WhatsAppView.LINK_WHATSAPP, textInstead = instead)
        WhatsAppState.CONNECTING -> WhatsAppOffline(block, textInstead = instead, warn = false)
        else -> WhatsAppOffline(block, textInstead = instead)
    }
}

/**
 * One chat's screen state: the controller's [s] for [chat], with the composer's [text] and
 * whether the person's Texts lane has something new ([textsDot]).
 */
internal fun whatsAppChatUi(
    s: WhatsAppUiState,
    chat: WhatsAppChat,
    contacts: ContactLookup,
    selfDeviceId: String?,
    text: String,
    smsReady: Boolean,
    textsDot: Boolean,
    now: Instant,
    zone: ZoneId,
    today: LocalDate,
    /** The photo whose caption the composer edits, of those picked for this chat. */
    selected: String? = null,
): WhatsAppChatUi {
    val chatId = chat.chatId
    val attachments = s.attachments[chatId].orEmpty()
    val chosen = attachments.firstOrNull { it.id == selected } ?: attachments.firstOrNull()
    val title = WhatsAppView.title(chat, contacts)
    val thread = s.threads[chatId]
    val items = WhatsAppView.thread(
        chat = chat,
        messages = thread?.messages?.values.orEmpty(),
        pending = s.pending,
        typing = s.typing[chatId],
        selfDeviceId = selfDeviceId,
        checking = s.checking,
        notes = s.notes,
        historyComplete = thread?.complete == true,
        historySince = s.status?.historySince,
        contacts = contacts,
        now = now,
        zone = zone,
        today = today,
    ).let { list -> if (thread?.loaded != true) list.filterNot { it is WhatsAppItem.Start || it == WhatsAppItem.More } else list }
    val smsPeer = WhatsAppView.smsPeer(chat)
    val max = s.status?.limits?.maxTextChars ?: WhatsAppRules.MAX_TEXT_CHARS
    // With photos picked the composer is the chosen one's caption, and Send sends them all.
    val shown = chosen?.caption ?: text
    val check = if (chosen != null) WhatsAppPhotoRules.caption(shown, max) else WhatsAppView.checkText(text, max)
    val sendable = if (chosen != null) {
        WhatsAppView.sendBlock(s.status, chat, s.offline) == null && attachments.all { WhatsAppPhotoRules.caption(it.caption, max).ok }
    } else {
        WhatsAppView.canSend(s.status, chat, s.offline, check)
    }
    val target = if (s.suggestOn && thread?.loaded == true) {
        WhatsAppView.suggestionTarget(s.status, chat, thread.messages.values, s.pending, s.offline, text, attachments.isNotEmpty())
    } else {
        null
    }
    val (route, routeWarn) = routeLine(s)
    val group = chat.kindValue == WhatsAppChatKind.GROUP
    return WhatsAppChatUi(
        chatId = chatId,
        title = title,
        avatar = WhatsAppView.avatar(chat, title),
        items = items,
        tag = if (group) chat.members?.let { "WhatsApp group · $it" } ?: "WhatsApp group" else "WhatsApp",
        lanes = smsPeer != null,
        textsDot = smsPeer != null && textsDot,
        callable = smsPeer?.let(SmsRules::callable) != null,
        text = shown,
        check = check,
        sendEnabled = sendable,
        canCompose = chat.canSend,
        suggestions = WhatsAppView.suggestedReplies(chat, target, s.suggestion),
        photos = s.photos,
        attachments = attachments,
        selected = chosen?.id,
        canAttach = chat.canSend,
        offline = offlineBar(s, chat, smsPeer, smsReady, firstName(title)),
        route = route,
        routeWarn = routeWarn,
        routePaused = !s.offline && s.status?.stateValue == WhatsAppState.PAUSED,
        loadingOlder = thread?.loading == true,
        olderCursor = thread?.nextBefore ?: thread?.historyBefore,
        retryOlder = thread?.retryOlder == true || thread?.failed == true,
        needsFold = thread?.historyBefore != null,
        foldConnected = s.status?.stateValue == WhatsAppState.CONNECTED,
    )
}

/** The WhatsApp page's state; [qr] is the code drawn from the controller's, only while it shows. */
internal fun whatsAppPageUi(s: WhatsAppUiState, home: Boolean, zone: ZoneId, qr: InvitationQr.Code?): WhatsAppPageUi {
    val status = s.status
    val state = status?.stateValue
    // No answer from the Link server: the page says so, rather than the last status as if current.
    val unreachable = s.offline && !s.disabled
    return WhatsAppPageUi(
        hero = when {
            s.disabled -> WhatsAppView.DISABLED_HERO
            unreachable -> WhatsAppView.UNREACHABLE_HERO
            else -> WhatsAppView.hero(status)
        },
        route = WhatsAppView.route(status, offline = unreachable),
        linked = state?.linked == true,
        outboxDamaged = s.outboxDamaged && state?.linked == true && !s.disabled,
        canLink = state?.canLink == true,
        canUnlink = state?.canUnlink == true,
        number = status?.account?.numberRedacted?.let(WhatsAppView::numberShown),
        shownAs = status?.account?.shownAs?.takeIf { it.isNotBlank() },
        linkedSince = WhatsAppView.date(status?.account?.linkedAt, zone),
        historySince = WhatsAppView.date(status?.historySince, zone),
        readReceipts = status?.readReceipts ?: true,
        paused = state == WhatsAppState.PAUSED,
        home = home,
        busy = s.manage.busy,
        // A code that arrived but can't be drawn (never a WhatsApp code): say so, don't wait forever.
        error = s.manage.error ?: if (s.manage.code != null && qr == null) "Link couldn't show this code. Try again." else null,
        code = qr,
        linking = s.manage.linking,
        expired = s.manage.expired,
        removeOnPrimary = s.manage.removeOnPrimary,
        offline = s.offline,
        known = status != null,
    )
}

private fun firstName(title: String): String = title.trim().split(' ').firstOrNull { it.isNotEmpty() }?.takeIf { it.any(Char::isLetter) } ?: "them"

/**
 * The management check (home network and the phone's own unlock): the WhatsApp page asks once
 * per visit, a chat's Resume every time. Nothing is changed when the check fails, and an approval
 * counts only for what it was asked for: one that comes after [end] (the page left, the app went
 * to the background, another account, an unlink, a phone paused in Link) or once its `still`
 * check fails does nothing.
 */
internal class WhatsAppGuard(private val gate: PhonesGate) {
    /** The page's check this visit: its next change asks no more. */
    var unlocked by mutableStateOf(false)
        private set

    /** Bumped by [end]: approvals asked for before it never act. */
    private var round = 0L

    /**
     * [action] after the phone's unlock ([once]: once per visit), only while [still] holds, both
     * when it is asked and when the unlock comes back, and nothing [end]ed in between.
     */
    fun run(once: Boolean, still: () -> Boolean, action: () -> Unit) {
        if (!still()) return
        if (once && unlocked) {
            action()
            return
        }
        // A second prompt replaces the first. Only the newest request can authorize an action.
        val asked = ++round
        gate.ask { r ->
            if (asked != round) return@ask
            round++
            if (r != GateResult.OK || !still()) return@ask
            if (once) unlocked = true
            action()
        }
    }

    /** The check ends: the next change asks again, and an unlock still on its way does nothing. */
    fun end() {
        round++
        unlocked = false
    }
}

@Composable
internal fun rememberWhatsAppGuard(activity: Activity): WhatsAppGuard {
    val guard = remember(activity) { WhatsAppGuard(BiometricPhonesGate(activity, WhatsAppView.MANAGE_TITLE, WhatsAppView.MANAGE_SUBTITLE)) }
    DisposableEffect(guard) { onDispose { guard.end() } }
    return guard
}

/**
 * Resume, from a chat or the lane: after the phone's unlock each time, and only while [shown]
 * (the chat or the lane still in front) and the same account is still paused.
 */
internal fun WhatsAppGuard.resume(controller: WhatsAppController, shown: () -> Boolean) {
    val asked = whatsAppScope(controller.state.value)
    run(
        once = false,
        still = { shown() && whatsAppStill(asked, controller.state.value) && controller.state.value.status?.stateValue == WhatsAppState.PAUSED },
    ) { controller.setPaused(false) }
}

/**
 * One WhatsApp chat, from the controller: [visible] while it is on screen in front (it is then
 * read, marked read and its notification goes). [onTexts] switches to the person's Texts lane,
 * with the WhatsApp draft to move there only after the person's explicit tap.
 */
@Composable
internal fun WhatsAppChatPane(
    controller: WhatsAppController,
    chatId: String,
    contacts: ContactLookup,
    selfDeviceId: String,
    visible: Boolean,
    home: Boolean,
    smsReady: Boolean,
    textsDot: (String) -> Boolean,
    guard: WhatsAppGuard,
    zone: ZoneId,
    today: LocalDate,
    onBack: (() -> Unit)?,
    onKeypad: (() -> Unit)?,
    onTexts: (peer: String, moved: String?) -> Unit,
    onCall: (String) -> Unit,
    onPage: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val s by controller.state.collectAsStateWithLifecycle()
    // Resume's unlock counts only while this chat is still in front when it comes back.
    val stillVisible by rememberUpdatedState(visible)
    // Disposing a pane need not recompose it with visible=false (e.g. swapping chats unfolded).
    DisposableEffect(guard, chatId) { onDispose { guard.end() } }
    DisposableEffect(chatId, visible) {
        if (visible) controller.setVisibleChat(chatId)
        onDispose { if (visible) controller.setVisibleChat(null) }
    }
    val chat = s.chats[chatId]
    if (chat == null) {
        Column(Modifier.fillMaxSize()) {
            NavRow(onBack = onBack ?: onKeypad)
            when {
                s.disabled -> EmptyState(Icons.Rounded.ChatBubble, WhatsAppView.DISABLED.title, body = WhatsAppView.DISABLED.body)
                s.chatsLoaded -> EmptyState(Icons.Rounded.ChatBubble, "This chat isn't on Link any more", body = "It may have been removed, or WhatsApp was linked again.")
            }
        }
        return
    }
    var text by remember(chatId, s.draftsChanged) { mutableStateOf(controller.draft(chatId)) }
    var confirmCall by remember(chatId) { mutableStateOf(false) }
    var selected by remember(chatId) { mutableStateOf<String?>(null) }
    var viewing by remember(chatId) { mutableStateOf<WhatsAppPhotoSlot?>(null) }
    val smsPeer = WhatsAppView.smsPeer(chat)
    val callable = smsPeer?.let(SmsRules::callable)
    val dot = smsPeer?.let(textsDot) == true
    val ui = whatsAppChatUi(s, chat, contacts, selfDeviceId, text, smsReady, dot, Instant.now(), zone, today, selected)
    val title = ui.title
    val photoActions = rememberWhatsAppPhotoActions(controller, chatId, onNotice, onView = { viewing = it }, onSelect = { selected = it })
    // Reply suggestions: asked for (after a pause) only while this chat is in front, for its newest
    // inbound text as it is now; an edit (same id, a higher version) asks again.
    val thread = s.threads[chatId]
    val newest = (thread?.messages?.values.orEmpty() + listOfNotNull(chat.lastMessage)).maxWithOrNull(WhatsAppView.ORDER)
    LaunchedEffect(
        chatId, visible, thread?.loaded, chat.canSend, newest?.messageId, newest?.version, text.isEmpty(),
        ui.attachments.isEmpty(), s.suggestOn, s.status?.state, s.offline, s.pending.count { it.chatId == chatId },
    ) {
        if (visible) controller.considerSuggestions(chatId)
    }
    val open = viewing?.let { v -> (s.photos[v.key] as? WhatsAppPhotoLoad.Ready)?.let { v to it } }
    if (open != null) {
        val context = LocalContext.current
        val saving = rememberCoroutineScope()
        val caption = ui.items.firstNotNullOfOrNull { (it as? WhatsAppItem.Bubble)?.takeIf { b -> b.photo == open.first }?.text }
        WhatsAppPhotoViewer(
            open.second,
            title,
            caption,
            onClose = { viewing = null },
            onSave = {
                val jpeg = open.second.jpeg
                saving.launch {
                    val saved = withContext(Dispatchers.IO) { PhotoProvider.saveToPictures(context, jpeg) }
                    // The home's notice is behind the full-screen viewer.
                    val result = if (saved) "Saved to Pictures › Link." else "Couldn't save the photo."
                    Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
                }
            },
            onShare = { sharePhoto(context, open.second.jpeg) },
        )
    }
    OverlayHost(
        overlay = if (confirmCall && callable != null) {
            {
                CallFromWhatsAppDialog(title, onCancel = { confirmCall = false }, onCall = {
                    confirmCall = false
                    onCall(callable)
                })
            }
        } else {
            null
        },
        onDismiss = { confirmCall = false },
    ) {
        WhatsAppChatScreen(
            state = ui,
            onBack = onBack,
            onKeypad = onKeypad,
            onCall = { confirmCall = true },
            onLane = { lane -> if (lane == MessageLane.TEXTS && smsPeer != null) onTexts(smsPeer, null) },
            onText = { next ->
                val chosen = ui.selected
                if (ui.attachments.isNotEmpty() && chosen != null) {
                    controller.setCaption(chatId, chosen, next)
                } else {
                    text = next
                    controller.setDraft(chatId, next)
                }
            },
            onSend = {
                if (ui.attachments.isNotEmpty()) {
                    val count = ui.attachments.size
                    val sent = controller.sendPhotos(chatId)
                    if (sent == 0 && ui.sendEnabled) {
                        onNotice(if (controller.state.value.outboxDamaged) "Nothing sent. Recover sending in Settings › WhatsApp." else "Couldn't keep the photos safely on this phone. Nothing was sent.")
                    } else if (sent in 1 until count) {
                        onNotice("Sent $sent of $count photos. The others are still here.")
                    }
                    selected = null
                } else if (controller.send(chatId, null, text) != null) {
                    text = ""
                } else if (ui.sendEnabled) {
                    onNotice(if (controller.state.value.outboxDamaged) "Nothing sent. Recover sending in Settings › WhatsApp." else "Couldn't keep the message safely on this phone. Nothing was sent.")
                }
            },
            onAction = { bubble, action ->
                when (action) {
                    WhatsAppAction.CHECK_MESSAGE -> bubble.messageId?.let(controller::checkMessage)
                    WhatsAppAction.CHECK_SEND -> bubble.pendingKey?.let(controller::checkSend)
                    WhatsAppAction.EDIT_PENDING -> bubble.pendingKey?.let(controller::editPending)
                    WhatsAppAction.DELETE_PENDING -> bubble.pendingKey?.let(controller::deletePending)
                }
            },
            onOlder = { controller.loadMessages(chatId, older = true) },
            onPrimary = {
                when (ui.offline?.primary) {
                    "Resume" -> if (home) guard.resume(controller) { stillVisible } else onNotice(WhatsAppView.AWAY)
                    else -> onPage()
                }
            },
            onTextInstead = {
                val peer = smsPeer ?: return@WhatsAppChatScreen
                val moved = text.trim().takeIf { it.isNotEmpty() }
                text = ""
                controller.setDraft(chatId, "")
                onTexts(peer, moved ?: "")
            },
            onRoute = onPage,
            photos = photoActions,
        )
    }
}

/**
 * The chat's photo actions: the camera app (one file in Link's cache, read into memory and
 * deleted at once) and the system's photo picker (several at once, no permission), each picture
 * made ready to send off the main thread; a received photo read when it shows, opened full screen.
 */
@Composable
private fun rememberWhatsAppPhotoActions(
    controller: WhatsAppController,
    chatId: String,
    onNotice: (String) -> Unit,
    onView: (WhatsAppPhotoSlot) -> Unit,
    onSelect: (String?) -> Unit,
): WhatsAppPhotoActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notice by rememberUpdatedState(onNotice)
    fun add(uris: List<Uri>, camera: Uri? = null) {
        if (uris.isEmpty()) {
            camera?.let { PhotoProvider.dropCamera(context, it) }
            return
        }
        scope.launch {
            val ready: List<WhatsAppAttachment> = withContext(Dispatchers.IO) {
                try {
                    uris.take(WhatsAppPhotoRules.MAX_PICK).mapNotNull { PhotoProvider.prepare(context, it) }
                } finally {
                    camera?.let { PhotoProvider.dropCamera(context, it) }
                }
            }
            val unreadable = uris.size.coerceAtMost(WhatsAppPhotoRules.MAX_PICK) - ready.size
            val left = controller.addAttachments(chatId, ready)
            ready.firstOrNull()?.let { first -> if (controller.attachments(chatId).firstOrNull()?.id == first.id) onSelect(first.id) }
            when {
                uris.size > WhatsAppPhotoRules.MAX_PICK || left > 0 -> notice("Up to ${WhatsAppPhotoRules.MAX_PICK} photos at once.")
                unreadable > 0 -> notice(if (ready.isEmpty()) "Link couldn't read that picture." else "Link couldn't read $unreadable of the pictures.")
            }
        }
    }
    var cameraUri by remember(chatId) { mutableStateOf<Uri?>(null) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(WhatsAppPhotoRules.MAX_PICK)) { uris -> add(uris) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri
        cameraUri = null
        if (uri != null) add(if (ok) listOf(uri) else emptyList(), camera = uri)
    }
    return remember(controller, chatId) {
        WhatsAppPhotoActions(
            needed = { id -> controller.loadPhoto(id) },
            open = onView,
            retry = { id -> controller.loadPhoto(id, retry = true) },
            camera = {
                val uri = PhotoProvider.cameraUri(context)
                if (uri == null) {
                    notice("Link couldn't get ready for the camera. Try again.")
                } else {
                    cameraUri = uri
                    try {
                        camera.launch(uri)
                    } catch (e: Exception) {
                        // No camera app, or it refused the request.
                        PhotoProvider.dropCamera(context, uri)
                        cameraUri = null
                        notice("No camera app on this phone.")
                    }
                }
            },
            gallery = {
                try {
                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (e: Exception) {
                    notice("Link couldn't open your photos.")
                }
            },
            select = { id -> onSelect(id) },
            remove = { id ->
                controller.removeAttachment(chatId, id)
                onSelect(null)
            },
        )
    }
}

/** Share: another app gets the photo from memory, for a while, through Link's provider; nothing is written. */
private fun sharePhoto(context: android.content.Context, jpeg: ByteArray) {
    val uri = PhotoProvider.share(context, jpeg)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(Intent.createChooser(send, "Share the photo").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
}

/** What a first message's page shows. */
internal sealed interface WhatsAppFirstView {
    /** This phone is paused in Link: no sends, no composer, nothing of WhatsApp. */
    data object Disabled : WhatsAppFirstView

    /** WhatsApp on Link isn't the account the first message was written for any more (unlinked, or another link). */
    data object Gone : WhatsAppFirstView

    data class Open(val ui: WhatsAppChatUi) : WhatsAppFirstView
}

/** Why a first message's page is gone: the words of a chat that went. */
internal const val FIRST_GONE_TITLE = "This chat isn't on Link any more"
internal const val FIRST_GONE_BODY = "WhatsApp was unlinked or linked again."

/**
 * A first message's page for [to], written for the linked account [account], while WhatsApp on
 * this phone belongs to [current] ([whatsAppAccount]): this phone's own sends to that number from
 * that account and the composer with [text]; nothing on a paused phone or for another account.
 */
internal fun whatsAppFirstView(
    s: WhatsAppUiState,
    to: String,
    account: String,
    current: String?,
    contacts: ContactLookup,
    text: String,
    now: Instant,
    zone: ZoneId,
    today: LocalDate,
    /** Texts can be written now (SMS set up and working): the bar may offer Text … instead. */
    smsReady: Boolean = false,
): WhatsAppFirstView {
    if (s.disabled) return WhatsAppFirstView.Disabled
    if (current != account) return WhatsAppFirstView.Gone
    val name = contacts.find(to)?.name
    val title = name ?: PhoneFormat.format(PhoneFormat.toNational(to))
    val check = WhatsAppView.checkText(text, s.status?.limits?.maxTextChars ?: WhatsAppRules.MAX_TEXT_CHARS)
    val (route, routeWarn) = routeLine(s)
    return WhatsAppFirstView.Open(
        WhatsAppChatUi(
            chatId = WhatsAppView.firstKey(to),
            title = title,
            avatar = if (name != null) AvatarSpec.of(name) else AvatarSpec.NUMBER,
            // Only this phone's own first sends: nothing else is known of the chat until it exists.
            items = WhatsAppView.firstThread(WhatsAppView.firstSends(s.pending, to, account), s.checking, s.notes, now, zone, today),
            tag = "New WhatsApp chat",
            lanes = false,
            text = text,
            check = check,
            sendEnabled = WhatsAppView.canSend(s.status, null, s.offline, check),
            // The number the person typed or picked, as SMS accepts it: the same handoff as a direct chat's.
            offline = offlineBar(s, null, firstSmsPeer(to), smsReady, firstName(title)),
            route = route,
            routeWarn = routeWarn,
            routePaused = !s.offline && s.status?.stateValue == WhatsAppState.PAUSED,
        ),
    )
}

/** A first message's number as Texts would have it: one SMS accepts, else none (no Text … instead). */
internal fun firstSmsPeer(to: String): String? = (SmsRules.recipient(to) as? NumberCheck.Allowed)?.e164

/**
 * A first WhatsApp message to [to], for the linked account [account]: opened after a lookup the
 * person asked for, or from its row in the lane (no lookup, no send). The composer sends with
 * `to`; its sends without an outcome can be checked, edited or deleted. Once the chat exists (the
 * lookup's, or the send's through the changes) it opens instead. On a phone paused in Link, or
 * once WhatsApp on Link is another account or none ([current]), it shows neither sends nor composer.
 */
@Composable
internal fun WhatsAppNewChatPane(
    controller: WhatsAppController,
    to: String,
    account: String,
    current: String?,
    contacts: ContactLookup,
    zone: ZoneId,
    today: LocalDate,
    onBack: (() -> Unit)?,
    onKeypad: (() -> Unit)?,
    onOpened: (String) -> Unit,
    onPage: () -> Unit,
    onNotice: (String) -> Unit,
    smsReady: Boolean = false,
    /** Text … instead: the person's texts, with the WhatsApp draft to move there (as a chat's). */
    onTexts: (peer: String, moved: String) -> Unit = { _, _ -> },
) {
    val s by controller.state.collectAsStateWithLifecycle()
    val holds = !s.disabled && current == account
    val existing = remember(s.chats, to, holds) { if (holds) WhatsAppView.chatForPeer(to, s.chats.values) else null }
    LaunchedEffect(existing?.chatId) { existing?.let { onOpened(it.chatId) } }
    val key = WhatsAppController.draftKeyFor(to)
    var text by remember(to, s.draftsChanged) { mutableStateOf(controller.draft(key)) }
    when (val view = whatsAppFirstView(s, to, account, current, contacts, text, Instant.now(), zone, today, smsReady)) {
        WhatsAppFirstView.Disabled -> Column(Modifier.fillMaxSize()) {
            NavRow(onBack = onBack ?: onKeypad)
            EmptyState(Icons.Rounded.ChatBubble, WhatsAppView.DISABLED.title, body = WhatsAppView.DISABLED.body)
        }
        WhatsAppFirstView.Gone -> Column(Modifier.fillMaxSize()) {
            NavRow(onBack = onBack ?: onKeypad)
            EmptyState(Icons.Rounded.ChatBubble, FIRST_GONE_TITLE, body = FIRST_GONE_BODY)
        }
        is WhatsAppFirstView.Open -> {
            val ui = view.ui
            WhatsAppChatScreen(
                state = ui,
                onBack = onBack,
                onKeypad = onKeypad,
                onCall = {},
                onLane = {},
                onText = { next ->
                    text = next
                    controller.setDraft(key, next)
                },
                onSend = {
                    // Only to the account it was written for: never to this number on another link.
                    val same = controller.state.value.let { now -> !now.disabled && now.status?.account?.linkedAt == account }
                    if (same && controller.send(null, to, text) != null) {
                        text = ""
                    } else if (same && ui.sendEnabled) {
                        onNotice(if (controller.state.value.outboxDamaged) "Nothing sent. Recover sending in Settings › WhatsApp." else "Couldn't keep the message safely on this phone. Nothing was sent.")
                    }
                },
                onAction = { bubble, action ->
                    when (action) {
                        WhatsAppAction.CHECK_SEND -> bubble.pendingKey?.let(controller::checkSend)
                        WhatsAppAction.EDIT_PENDING -> bubble.pendingKey?.let(controller::editPending)
                        WhatsAppAction.DELETE_PENDING -> bubble.pendingKey?.let(controller::deletePending)
                        WhatsAppAction.CHECK_MESSAGE -> Unit
                    }
                },
                onOlder = {},
                onPrimary = onPage,
                onTextInstead = {
                    // Only when the bar offered it: a number SMS accepts, and texts that work now.
                    val peer = firstSmsPeer(to)?.takeIf { ui.offline?.textInstead != null } ?: return@WhatsAppChatScreen
                    val moved = text.trim()
                    text = ""
                    controller.setDraft(key, "")
                    onTexts(peer, moved)
                },
                onRoute = onPage,
            )
        }
    }
}

/**
 * Settings › WhatsApp: read when it opens; every change asks for the phone's unlock first (once
 * per visit), only at home, and acts only for the WhatsApp it was asked for while the page is
 * still in front ([onTop]). The QR code shows only after Link WhatsApp, and goes in the
 * background, on Cancel and when the page closes or is covered. Unlink's confirmation belongs to
 * the account it was opened for: another account, an unlink elsewhere, a paused phone or the
 * background closes it.
 */
@Composable
internal fun WhatsAppPageRoute(
    activity: Activity,
    controller: WhatsAppController,
    guard: WhatsAppGuard,
    home: Boolean,
    onTop: Boolean,
    zone: ZoneId,
    onBack: (() -> Unit)?,
    onKeypad: (() -> Unit)?,
) {
    val s by controller.state.collectAsStateWithLifecycle()
    // The WhatsApp the confirmation was opened for ([whatsAppScope]); null while it is closed.
    var recoverFor by remember { mutableStateOf<String?>(null) }
    var unlinkFor by remember { mutableStateOf<String?>(null) }
    val scope = whatsAppScope(s)
    LaunchedEffect(scope, s.outboxDamaged) { if (recoverFor != scope || !s.outboxDamaged) recoverFor = null }
    LaunchedEffect(scope) { if (unlinkFor != null && unlinkFor != scope) unlinkFor = null }
    LaunchedEffect(Unit) { controller.refresh() }
    val stillOnTop by rememberUpdatedState(onTop)
    // The check, the code and the confirmation end in the background and when the page is no
    // longer in front (a rotation or a fold keeps them); an unlock on its way then does nothing.
    EndsWithThePage(activity, onTop) {
        guard.end()
        unlinkFor = null
        recoverFor = null
        controller.hideLinkCode()
    }
    DisposableEffect(Unit) {
        onDispose {
            if (!activity.isChangingConfigurations) {
                guard.end()
                controller.hideLinkCode()
            }
        }
    }

    /** A change after the unlock, for the WhatsApp it is asked for now ([asked]), only at home. */
    fun change(asked: String? = whatsAppScope(controller.state.value), action: () -> Unit) {
        if (!home) return
        guard.run(once = true, still = { stillOnTop && whatsAppStill(asked, controller.state.value) }, action = action)
    }
    val code = s.manage.code
    val qr = remember(code?.code) { code?.code?.let(InvitationQr::encode) }
    val ui = whatsAppPageUi(s, home, zone, qr)
    val confirming = unlinkFor
    val recovering = recoverFor
    OverlayHost(
        overlay = if (recovering != null && recovering == scope && ui.outboxDamaged) {
            {
                RecoverOutboxDialog(onCancel = { recoverFor = null }, onConfirm = {
                    recoverFor = null
                    guard.run(once = true, still = {
                        stillOnTop && whatsAppStill(recovering, controller.state.value) && controller.state.value.outboxDamaged
                    }, action = controller::recoverOutbox)
                })
            }
        } else if (confirming != null) {
            {
                UnlinkWhatsAppDialog(onCancel = { unlinkFor = null }, onUnlink = {
                    unlinkFor = null
                    change(asked = confirming) { controller.unlink() }
                })
            }
        } else {
            null
        },
        onDismiss = { unlinkFor = null; recoverFor = null },
    ) {
        WhatsAppPage(
            ui,
            WhatsAppPageActions(
                back = onBack,
                keypad = onKeypad,
                link = { change { controller.requestLinkCode() } },
                cancelLink = controller::hideLinkCode,
                unlink = { if (home) unlinkFor = whatsAppScope(controller.state.value) },
                paused = { on -> change { controller.setPaused(on) } },
                readReceipts = { on -> change { controller.setReadReceipts(on) } },
                dismissError = controller::dismissManageError,
                recoverOutbox = { recoverFor = whatsAppScope(controller.state.value) },
            ),
        )
    }
}
