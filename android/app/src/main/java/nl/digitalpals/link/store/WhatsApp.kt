package nl.digitalpals.link.store

import android.util.Log
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.SendWhatsAppPhotoRequest
import nl.digitalpals.link.api.SendWhatsAppRequest
import nl.digitalpals.link.api.WhatsAppChanges
import nl.digitalpals.link.api.WhatsAppChat
import nl.digitalpals.link.api.WhatsAppChatsResponse
import nl.digitalpals.link.api.WhatsAppEvent
import nl.digitalpals.link.api.WhatsAppEventKind
import nl.digitalpals.link.api.WhatsAppLinkCode
import nl.digitalpals.link.api.WhatsAppLookupResponse
import nl.digitalpals.link.api.WhatsAppMessage
import nl.digitalpals.link.api.WhatsAppMessageStatus
import nl.digitalpals.link.api.WhatsAppMessagesResponse
import nl.digitalpals.link.api.WhatsAppPhoto
import nl.digitalpals.link.api.WhatsAppSearchHit
import nl.digitalpals.link.api.WhatsAppSearchRequest
import nl.digitalpals.link.api.WhatsAppSearchResponse
import nl.digitalpals.link.api.WhatsAppSettingsPatch
import nl.digitalpals.link.api.WhatsAppState
import nl.digitalpals.link.api.WhatsAppStatus
import nl.digitalpals.link.api.WhatsAppSuggestions
import nl.digitalpals.link.api.WhatsAppTypingEvent
import nl.digitalpals.link.api.WhatsAppTypingRequest
import nl.digitalpals.link.api.WhatsAppTypingState
import nl.digitalpals.link.api.WhatsAppUnlinkResponse
import nl.digitalpals.link.domain.Timestamps
import nl.digitalpals.link.domain.WhatsAppAttachment
import nl.digitalpals.link.domain.WhatsAppPending
import nl.digitalpals.link.domain.WhatsAppPhotoLoad
import nl.digitalpals.link.domain.WhatsAppPhotoRules
import nl.digitalpals.link.domain.WhatsAppPush
import nl.digitalpals.link.domain.WhatsAppReplyRules
import nl.digitalpals.link.domain.WhatsAppRules
import nl.digitalpals.link.domain.WhatsAppSuggestion
import nl.digitalpals.link.domain.WhatsAppTyping
import nl.digitalpals.link.domain.WhatsAppView

/** The WhatsApp part of the device API (contract 4.20), behind an interface for tests. */
interface WhatsAppBackend {
    val deviceId: String
    suspend fun status(): WhatsAppStatus
    suspend fun settings(patch: WhatsAppSettingsPatch): WhatsAppStatus
    suspend fun link(): WhatsAppLinkCode
    suspend fun unlink(): WhatsAppUnlinkResponse
    suspend fun chats(limit: Int, before: String?): WhatsAppChatsResponse
    suspend fun messages(chatId: String, limit: Int, before: String?): WhatsAppMessagesResponse
    suspend fun read(chatId: String, through: String, throughSeq: Long?): WhatsAppChat
    suspend fun typing(chatId: String, state: String)
    suspend fun send(request: SendWhatsAppRequest, idempotencyKey: String): WhatsAppMessage
    suspend fun message(messageId: String): WhatsAppMessage
    suspend fun sendLookup(idempotencyKey: String): WhatsAppMessage
    suspend fun search(query: String, before: String?): WhatsAppSearchResponse
    suspend fun lookup(to: String): WhatsAppLookupResponse
    suspend fun changes(since: String, limit: Int): WhatsAppChanges

    /** POST /v1/whatsapp/photos: one photo, sent and answered like [send]. */
    suspend fun sendPhoto(request: SendWhatsAppPhotoRequest, idempotencyKey: String): WhatsAppMessage

    /** GET /v1/whatsapp/messages/{id}/photo: the JPEG, base64. */
    suspend fun photo(messageId: String): WhatsAppPhoto

    /** POST /v1/whatsapp/chats/{chat_id}/suggestions: the server asks OpenAI. */
    suspend fun suggestions(chatId: String, messageId: String): WhatsAppSuggestions
}

/**
 * [read] for everything but the send; [write] has a longer read timeout, because the server
 * answers a send once WhatsApp acknowledged it or after its own 10 s: a slow answer isn't a lost one.
 */
class ApiWhatsAppBackend(override val deviceId: String, private val read: LinkApi, private val write: LinkApi) : WhatsAppBackend {
    override suspend fun status() = read.whatsAppStatus()
    override suspend fun settings(patch: WhatsAppSettingsPatch) = write.whatsAppSettings(patch)
    override suspend fun link() = read.whatsAppLink()
    override suspend fun unlink() = write.whatsAppUnlink()
    override suspend fun chats(limit: Int, before: String?) = read.whatsAppChats(limit, before)
    override suspend fun messages(chatId: String, limit: Int, before: String?) = read.whatsAppMessages(chatId, limit, before)
    override suspend fun read(chatId: String, through: String, throughSeq: Long?) = read.whatsAppRead(chatId, through, throughSeq).chat
    override suspend fun typing(chatId: String, state: String) = read.whatsAppTyping(chatId, state)
    override suspend fun send(request: SendWhatsAppRequest, idempotencyKey: String) = write.whatsAppSend(request, idempotencyKey).message
    override suspend fun message(messageId: String) = read.whatsAppMessage(messageId).message
    override suspend fun sendLookup(idempotencyKey: String) = read.whatsAppSendLookup(idempotencyKey).message
    override suspend fun search(query: String, before: String?) = read.whatsAppSearch(WhatsAppSearchRequest(query, before))
    override suspend fun lookup(to: String) = read.whatsAppLookup(to)
    override suspend fun changes(since: String, limit: Int) = read.whatsAppChanges(since, limit)
    override suspend fun sendPhoto(request: SendWhatsAppPhotoRequest, idempotencyKey: String) = write.whatsAppSendPhoto(request, idempotencyKey).message
    // The server may fetch the photo from WhatsApp first (up to about 32 s): the longer timeout.
    override suspend fun photo(messageId: String) = write.whatsAppPhoto(messageId)
    override suspend fun suggestions(chatId: String, messageId: String) = read.whatsAppSuggestions(chatId, messageId)
}

/** WhatsApp's notifications: a chat's name and “New WhatsApp message”, never a text or a number. No-op in tests. */
interface WhatsAppNotifier {
    fun show(chatId: String, title: String, count: Int) {}

    /** The push came but the chat couldn't be read: “New WhatsApp message”, opening the lane. */
    fun showUnknown() {}
    fun cancel(chatId: String) {}
    fun cancelAll() {}

    companion object {
        val NONE = object : WhatsAppNotifier {}
    }
}

/** Whether this server has WhatsApp: unknown until `GET /v1/whatsapp/status` answered. */
enum class WhatsAppSupport { UNKNOWN, ABSENT, PRESENT }

/**
 * Whether this enrollment's server answered WhatsApp's status `200` (and didn't refuse
 * `whatsapp_alerts` since): kept across starts in [AppPrefs], gone at sign-out and at a new
 * enrollment. Until a start's own status answers, the push registration goes by it.
 */
interface WhatsAppSeen {
    var seen: Boolean

    /** In memory only (tests). */
    class Memory(override var seen: Boolean = false) : WhatsAppSeen
}

/** One chat's messages as far as they were read, newest pages first. */
data class WhatsAppThread(
    val messages: Map<String, WhatsAppMessage> = emptyMap(),
    val nextBefore: String? = null,
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val historyBefore: String? = null,
    val retryOlder: Boolean = false,
    // A slow history response must not restore a message removed while it was in flight.
    val removedDuringLoad: Set<String> = emptySet(),
) {
    val complete: Boolean get() = loaded && nextBefore == null && historyBefore == null

    override fun toString(): String = "WhatsAppThread(messages=${messages.size}, loaded=$loaded)"
}

data class WhatsAppSearch(
    val query: String = "",
    val hits: List<WhatsAppSearchHit> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
) {
    override fun toString(): String = "WhatsAppSearch(query=${query.length}, hits=${hits.size})"
}

/** An explicit lookup of one number (5 a minute): only on the person's tap. */
data class WhatsAppLookup(
    val to: String,
    val busy: Boolean = true,
    val onWhatsApp: Boolean? = null,
    val chat: WhatsAppChat? = null,
    val error: String? = null,
) {
    override fun toString(): String = "WhatsAppLookup(busy=$busy, onWhatsApp=$onWhatsApp)"
}

/** The WhatsApp page's requests: one at a time, each after the local unlock. */
data class WhatsAppManage(
    val busy: Boolean = false,
    val error: String? = null,
    /** The QR code, in memory only while the page shows it after an explicit request. */
    val code: WhatsAppLinkCode? = null,
    val linking: Boolean = false,
    /** After an unlink WhatsApp didn't confirm: remove Link on the primary too. */
    val removeOnPrimary: Boolean = false,
    /** The codes ran out without a scan: the person asks for a new one. */
    val expired: Boolean = false,
) {
    override fun toString(): String = "WhatsAppManage(busy=$busy, code=${code != null}, linking=$linking)"
}

data class WhatsAppUiState(
    val support: WhatsAppSupport = WhatsAppSupport.UNKNOWN,
    val status: WhatsAppStatus? = null,
    /** The last request found no Link server. */
    val offline: Boolean = false,
    val chats: Map<String, WhatsAppChat> = emptyMap(),
    val chatsLoaded: Boolean = false,
    /** Older chats can be read (`next_before` of the chat list). */
    val moreChats: Boolean = false,
    val refreshing: Boolean = false,
    val threads: Map<String, WhatsAppThread> = emptyMap(),
    val typing: Map<String, WhatsAppTyping> = emptyMap(),
    val pending: List<WhatsAppPending> = emptyList(),
    val outboxDamaged: Boolean = false,
    /** Message ids and pending keys being looked up. */
    val checking: Set<String> = emptySet(),
    val notes: Map<String, String> = emptyMap(),
    /**
     * Bumped when the controller itself changes a draft (Edit of a send that wasn't made, a new
     * account): an open composer reads its text again. Typing never changes the state.
     */
    val draftsChanged: Int = 0,
    /** The keys that hold a draft: a lane's dot. */
    val draftKeys: Set<String> = emptySet(),
    val search: WhatsAppSearch? = null,
    val lookup: WhatsAppLookup? = null,
    val manage: WhatsAppManage = WhatsAppManage(),
    /** This phone shows WhatsApp notifications (Settings › WhatsApp). */
    val notify: Boolean = true,
    /** The server answered `403 device_disabled`: no WhatsApp on this phone until it is enabled again. */
    val disabled: Boolean = false,
    /**
     * Photos in memory by [nl.digitalpals.link.domain.WhatsAppPhotoSlot.key]: received ones as
     * they are read, and this phone's own while their send has no outcome. Never on disk.
     */
    val photos: Map<String, WhatsAppPhotoLoad> = emptyMap(),
    /** Photos picked for a chat, with their captions, not sent yet: in memory only. */
    val attachments: Map<String, List<WhatsAppAttachment>> = emptyMap(),
    /** This phone's Reply suggestions (off unless turned on): a chat's recent text goes to OpenAI. */
    val suggestOn: Boolean = false,
    /** Reply suggestions were on for Google Gemini: off now, and the setting asks to agree again for OpenAI. */
    val suggestRenew: Boolean = false,
    /** The last suggestions, shown only while they are for the open chat's newest message. */
    val suggestion: WhatsAppSuggestion? = null,
) {
    /** WhatsApp shows: the server has it. */
    val shown: Boolean get() = support == WhatsAppSupport.PRESENT

    /** The WhatsApp badge, apart from the SMS badge. */
    val unread: Int get() = status?.unreadMessages?.coerceAtLeast(0) ?: 0

    override fun toString(): String = "WhatsAppUiState(support=$support, state=${status?.state}, chats=${chats.size}, pending=${pending.size}, photos=${photos.size})"
}

/**
 * WhatsApp on this phone (contract 4.20, docs/android-app.md): the status, the chats and their
 * messages kept up through the changes feed, events and pushes; sends with one durable key and
 * no automatic resend; the explicit lookups and the WhatsApp page's requests.
 * Nothing here logs a text, a name, a number, a query or a QR code.
 */
class WhatsAppController(
    private val scope: CoroutineScope,
    private val backend: () -> WhatsAppBackend?,
    private val outbox: WhatsAppOutbox,
    private val notifier: WhatsAppNotifier = WhatsAppNotifier.NONE,
    /** A chat's name for its notification (the phone's contact for its number first). */
    private val titleOf: (WhatsAppChat) -> String = { it.name ?: "WhatsApp" },
    private val onUnauthorized: () -> Unit = {},
    /** The server has WhatsApp now, or not: the push registration's `whatsapp_alerts` follows. */
    private val onSupportChanged: () -> Unit = {},
    notifyAtStart: Boolean = true,
    private val saveNotify: (Boolean) -> Unit = {},
    /** The server's last answer about WhatsApp, for the push registration until this start's status answers. */
    private val seen: WhatsAppSeen = WhatsAppSeen.Memory(),
    suggestAtStart: Boolean = false,
    private val saveSuggest: (Boolean) -> Unit = {},
    suggestRenewAtStart: Boolean = false,
    private val now: () -> Instant = Instant::now,
    private val newKey: () -> String = { UUID.randomUUID().toString().lowercase(Locale.ROOT) },
) {
    // A send that was in progress when the app stopped may have arrived.
    private fun loadPending() = runCatching { outbox.load() }.getOrDefault(emptyList()).map {
        if (it.state == WhatsAppPending.State.SENDING || it.state == WhatsAppPending.State.CHECKING) it.copy(state = WhatsAppPending.State.UNSURE) else it
    }

    private val _state = MutableStateFlow(
        WhatsAppUiState(
            notify = notifyAtStart,
            suggestOn = suggestAtStart,
            suggestRenew = suggestRenewAtStart && !suggestAtStart,
            pending = loadPending(),
            outboxDamaged = outbox.damaged,
        ),
    )
    val state: StateFlow<WhatsAppUiState> = _state

    /**
     * Bumped by [clear], a new linked account and a disabled phone: answers to requests from
     * before are dropped, and a request not yet out never goes.
     */
    private var generation = 0L

    /**
     * Bumped when this phone loses access, including a temporary pause. No previous
     * answer can restore access. A fresh status read checks access again on resume.
     */
    private var session = 0L

    /** Bumped whenever the QR code goes ([hideLinkCode], [clear]): a late code is never shown. */
    private var linkRun = 0L
    private var cursor: String? = null
    private var chatsBefore: String? = null
    private var catchUpJob: Job? = null
    private var catchUpAgain = false
    private var searchJob: Job? = null
    private var linkJob: Job? = null
    private var lookupJob: Job? = null

    /** The account the history belongs to (`linked_at`): a 404 for another one proves nothing. */
    private var epoch: String? = null

    /** Keys of sends whose POST is out right now: never looked up while it is. */
    private val posting = HashSet<String>()

    /** In memory only, never saved: by chat id, or `to:` and a number for a first message. */
    private val drafts = HashMap<String, String>()
    private val readThrough = HashMap<String, String>()
    private val messageOrder = compareBy<WhatsAppMessage> { Timestamps.parse(it.createdAt) ?: Instant.EPOCH }
        .thenBy { it.createdSeq ?: 0L }.thenBy { it.messageId }
    private val typingSentAt = HashMap<String, Instant>()

    /** The pictures of this phone's photo sends without an outcome, by key: in memory only, never saved. */
    private val pendingPhotos = HashMap<String, ByteArray>()
    private var suggestJob: Job? = null

    /** The chat, message and its version the running suggestions request is for, and the last one asked. */
    private var suggestFor: SuggestKey? = null
    private var suggestAsked: SuggestKey? = null

    private data class SuggestKey(val chatId: String, val messageId: String, val version: Long)
    private var visibleChat: String? = null
    private var foreground = false

    // ---- keeping up -----------------------------------------------------------------------

    /**
     * On launch, foreground, a stream (re)connect and a push: the status, then the changes since
     * the saved cursor. One at a time; a request while one runs makes it run once more, so a
     * flood of events costs two reads.
     */
    fun refresh(): Job {
        catchUpJob?.let { running ->
            if (running.isActive) {
                catchUpAgain = true
                return running
            }
        }
        val job = scope.launch {
            do {
                catchUpAgain = false
                // Read each round: a new linked account (generation) starts the next round afresh.
                catchUp(generation)
            } while (catchUpAgain)
            _state.update { it.copy(refreshing = false) }
        }
        catchUpJob = job
        return job
    }

    fun setForeground(on: Boolean) {
        foreground = on
        if (on) {
            refresh()
        } else {
            visibleChat?.let(::stopTyping)
            hideLinkCode()
        }
    }

    fun onStreamHello() {
        refresh()
    }

    /** The backend for a request of [gen]: none once that is over (a clear, another account), so nothing goes out. */
    private fun backendFor(gen: Long): WhatsAppBackend? = if (gen == generation) backend() else null

    /** A refusal on any request can be the first indication this phone lost access. */
    private fun checkAccess(e: Exception, gen: Long) {
        if (gen != generation || e !is ApiException) return
        when {
            e.httpStatus == 401 -> onUnauthorized()
            e.code == DEVICE_DISABLED -> disabled()
        }
    }

    private fun held(key: String): Boolean = _state.value.pending.any { it.key == key }

    private suspend fun catchUp(gen: Long) {
        val b = backendFor(gen) ?: return
        _state.update { it.copy(refreshing = true) }
        try {
            val status = try {
                b.status()
            } catch (e: ApiException) {
                if (e.httpStatus == 404 && gen == generation) {
                    // An older server: WhatsApp stays hidden and the push registration leaves it out.
                    setSupport(WhatsAppSupport.ABSENT)
                    _state.update { it.copy(offline = false, status = null) }
                    return
                }
                throw e
            }
            if (gen != generation) return
            setSupport(WhatsAppSupport.PRESENT)
            applyStatus(status)
            // Another account now: this round ends; the next one (already asked for) reads it afresh.
            if (gen != generation) return
            if (!status.stateValue.canRead) {
                if (status.stateValue != WhatsAppState.UNAVAILABLE) _state.update { it.copy(chatsLoaded = true) }
                return
            }
            var resynced = false
            while (true) {
                try {
                    readChanges(b, gen)
                    break
                } catch (e: ApiException) {
                    if (e.httpStatus != 410 || resynced || gen != generation) throw e
                    // Linked again, or a cursor too old: drop everything held of WhatsApp and start over.
                    Log.i(TAG, "whatsapp resync")
                    resynced = true
                    dropHistory()
                }
            }
            if (gen != generation) return
            recoverPending()
            visibleChat?.let { markRead(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (gen != generation) return
            _state.update { it.copy(offline = false, chatsLoaded = true) }
            when {
                e.httpStatus == 401 -> onUnauthorized()
                e.code == DEVICE_DISABLED -> disabled()
                e.code == "whatsapp_not_linked" -> Unit
                else -> Log.i(TAG, "whatsapp catch-up refused: ${e.httpStatus}")
            }
        } catch (e: Exception) {
            if (gen != generation) return
            _state.update { it.copy(offline = true) }
            Log.i(TAG, "whatsapp catch-up: no answer (${e.javaClass.simpleName})")
        }
    }

    /** The chat list's first page for a cursor, then the changes since it until no `more`. */
    private suspend fun readChanges(b: WhatsAppBackend, gen: Long) {
        if (cursor == null) {
            val page = b.chats(CHAT_PAGE, null)
            if (gen != generation) return
            cursor = page.cursor
            chatsBefore = page.nextBefore
            _state.update { s ->
                s.copy(
                    chats = mergeChats(emptyMap(), page.chats),
                    chatsLoaded = true,
                    moreChats = page.nextBefore != null,
                    offline = false,
                )
            }
        }
        var rounds = 0
        while (true) {
            val since = cursor ?: return
            val c = b.changes(since, CHANGES_PAGE)
            if (gen != generation) return
            apply(c)
            if (!c.more) {
                cursor = c.cursor
                break
            }
            if (c.cursor.isBlank() || c.cursor == since) {
                // More, but a cursor that doesn't move: asking again would loop. The next hint reads on.
                if (c.cursor.isNotBlank()) cursor = c.cursor
                Log.w(TAG, "whatsapp changes: the cursor didn't move")
                break
            }
            cursor = c.cursor
            if (++rounds >= MAX_CHANGE_ROUNDS) {
                // A long way behind: the rest comes in the next round, after the status again.
                catchUpAgain = true
                break
            }
        }
        _state.update { it.copy(chatsLoaded = true, offline = false) }
    }

    /** Keeps the copy with the higher version, drops the removed ids. */
    private fun apply(c: WhatsAppChanges) {
        val removedChats = c.removedChatIds.toHashSet()
        val removedMessages = c.removedMessageIds.toHashSet()
        _state.update { s ->
            var chats = mergeChats(s.chats - removedChats, c.chats)
            var threads = s.threads - removedChats
            if (c.messages.isNotEmpty() || removedMessages.isNotEmpty()) {
                threads = threads.mapValues { (id, t) ->
                    if (!t.loaded && !t.loading) return@mapValues t
                    val incoming = c.messages.filter { it.chatId == id && it.messageId !in removedMessages }
                    val kept = if (removedMessages.isEmpty()) t.messages else t.messages - removedMessages
                    val removed = if (t.loading && removedMessages.isNotEmpty()) t.removedDuringLoad + removedMessages else t.removedDuringLoad
                    if (incoming.isEmpty() && kept.size == t.messages.size && removed == t.removedDuringLoad) t
                    else t.copy(messages = mergeMessages(kept, incoming), removedDuringLoad = removed)
                }
            }
            // A newer message than a chat's last one updates its row until the chat itself arrives.
            if (c.messages.isNotEmpty()) {
                chats = chats.mapValues { (id, chat) ->
                    val newest = c.messages.filter { it.chatId == id }.maxWithOrNull(messageOrder)
                    val last = chat.lastMessage
                    when {
                        newest == null -> chat
                        last != null && last.messageId == newest.messageId && newest.version > last.version -> chat.copy(lastMessage = newest)
                        else -> chat
                    }
                }
            }
            val revoked = c.messages.filter { it.revoked == true || !WhatsAppView.showsPhoto(it) }.map { it.messageId }
            val inRemovedChats = removedChats.flatMap { s.threads[it]?.messages?.keys.orEmpty() }
            val gonePhotos = removedMessages + revoked + inRemovedChats
            s.copy(
                chats = chats,
                threads = threads,
                photos = if (gonePhotos.isEmpty() || s.photos.isEmpty()) s.photos else s.photos - gonePhotos.toSet(),
                typing = s.typing - removedChats,
                notes = if (removedMessages.isEmpty()) s.notes else s.notes - removedMessages,
                search = s.search?.let { prune(it, removedChats, removedMessages, c.messages) },
            )
        }
        if (removedChats.isNotEmpty()) removedChats.forEach(notifier::cancel)
        adoptFirstChats()
    }

    /** A search's hits without what was removed or deleted for everyone since: no stale text stays on screen. */
    private fun prune(search: WhatsAppSearch, removedChats: Set<String>, removedMessages: Set<String>, changed: List<WhatsAppMessage>): WhatsAppSearch {
        val revoked = changed.filter { it.revoked == true }.mapTo(HashSet()) { it.messageId }
        if (removedChats.isEmpty() && removedMessages.isEmpty() && revoked.isEmpty()) return search
        val hits = search.hits.filterNot { h ->
            h.chat.chatId in removedChats || h.message?.messageId?.let { it in removedMessages || it in revoked } == true
        }
        return if (hits.size == search.hits.size) search else search.copy(hits = hits)
    }

    /**
     * A first message to a number has its chat now (the send's, a lookup's or one WhatsApp
     * gave): the draft and the sends without an outcome written for that number go with the chat,
     * so the person's follow-up and a Check now are where they look. Only that number's own chat.
     */
    private fun adoptFirstChats() {
        val s = _state.value
        val numbers = drafts.keys.filter { it.startsWith(TO_PREFIX) }.map { it.removePrefix(TO_PREFIX) } +
            s.pending.filter { it.chatId == null }.mapNotNull { it.to }
        if (numbers.isEmpty()) return
        val adopted = HashMap<String, String>()
        for (to in numbers.toSet()) {
            val chat = WhatsAppView.chatForPeer(to, s.chats.values) ?: continue
            adopted[to] = chat.chatId
        }
        if (adopted.isEmpty()) return
        var draftsMoved = false
        for ((to, chatId) in adopted) {
            val moved = drafts.remove(toKey(to)) ?: continue
            val there = drafts[chatId].orEmpty()
            drafts[chatId] = if (there.isBlank()) moved else there.trimEnd() + " " + moved.trimStart()
            draftsMoved = true
        }
        // Only where it shows: the key and what was sent stay as they were, so it is still only looked up.
        fun adopt(p: WhatsAppPending) = p.to?.takeIf { p.chatId == null }?.let(adopted::get)?.let { p.copy(chatId = it) } ?: p
        val pendingMoved = s.pending.any { adopt(it) !== it }
        _state.update { st ->
            st.copy(
                pending = if (pendingMoved) st.pending.map(::adopt) else st.pending,
                draftKeys = drafts.keys.toSet(),
                draftsChanged = if (draftsMoved) st.draftsChanged + 1 else st.draftsChanged,
            )
        }
        if (pendingMoved) saveOutbox()
    }

    /** Older chats, when the list scrolls to its end. */
    fun loadMoreChats() {
        val before = chatsBefore ?: return
        val gen = generation
        scope.launch {
            val b = backendFor(gen) ?: return@launch
            try {
                val page = b.chats(CHAT_PAGE, before)
                if (gen != generation || chatsBefore != before) return@launch
                chatsBefore = page.nextBefore
                _state.update { s -> s.copy(chats = mergeChats(s.chats, page.chats), moreChats = page.nextBefore != null) }
                adoptFirstChats()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkAccess(e, gen)
            }
        }
    }

    /** Local only. Confirming never sends anything. Restore usable keys for lookup. */
    fun recoverOutbox() {
        val s = _state.value
        val linked = s.status?.account?.linkedAt ?: return
        if (!s.outboxDamaged || s.disabled || linked != epoch || s.status.stateValue.linked.not()) return
        val failed = runCatching { outbox.setAside() }.isFailure
        val recovered = loadPending()
        val keep = recovered.filter { it.epoch == linked }
        _state.update {
            val error = if (failed || outbox.needsReload) "Couldn’t open the outbox. Try again later." else null
            it.copy(pending = keep, outboxDamaged = outbox.damaged, manage = it.manage.copy(error = error))
        }
        if (keep.size != recovered.size) saveOutbox()
        if (!outbox.needsReload) refresh()
    }

    private fun applyStatus(status: WhatsAppStatus) {
        val state = status.stateValue
        val next = status.account?.linkedAt
        // `unavailable` says nothing about the account: what is held stays.
        if (state != WhatsAppState.UNAVAILABLE) {
            val was = epoch
            if (was != null && was != next) {
                Log.i(TAG, "whatsapp account changed or unlinked")
                dropAccount()
                epoch = next
                // A catch-up under way stops at its next answer and runs again for this account.
                if (next != null) refresh()
            } else if (outbox.needsReload && state.linked && next != null) {
                // Retry a failed startup read only for a verified link. Don't publish another
                // account's pending text even for one frame while recovering the saved keys.
                val recovered = loadPending()
                val keep = recovered.filter { it.epoch == next }
                _state.update { it.copy(pending = keep, outboxDamaged = outbox.damaged) }
                if (keep.size != recovered.size) saveOutbox()
            } else if (was == null) {
                // The first status since the start: sends of another account can't be looked up.
                dropOtherAccounts(next)
            }
            epoch = next
        }
        // Invalidate the request itself too. A response can arrive even after cancellation.
        if (state.linked && _state.value.manage.linking) hideLinkCode()
        _state.update { it.copy(status = status, offline = false, disabled = false) }
    }

    private fun setSupport(support: WhatsAppSupport) {
        if (_state.value.support == support) return
        _state.update { it.copy(support = support) }
        // Kept for the next start: a cold start, a timeout or a new FCM token in the background
        // then keeps what this answer settled, until that start's own status answers.
        seen.seen = support == WhatsAppSupport.PRESENT
        onSupportChanged()
    }

    // ---- events and pushes ----------------------------------------------------------------

    /** A `whatsapp` event of the stream: a hint to read the changes; typing and status at once. */
    fun onEvent(e: WhatsAppEvent) {
        // A buffered WhatsApp event cannot override a newer device_disabled.
        if (_state.value.disabled) return
        when (e.kindValue) {
            WhatsAppEventKind.STATUS -> e.status?.let {
                // Before this phone's own status read (just after a start or a sign-out) an event
                // may still be the old stream's: it only asks for the status.
                if (_state.value.support != WhatsAppSupport.PRESENT) {
                    refresh()
                    return
                }
                val wasLinked = _state.value.status?.stateValue?.canRead == true
                applyStatus(it)
                if (it.stateValue.canRead && !wasLinked) refresh()
            }
            WhatsAppEventKind.TYPING -> e.typing?.takeIf { _state.value.support == WhatsAppSupport.PRESENT && !_state.value.disabled }?.let(::onTyping)
            WhatsAppEventKind.REMOVED -> {
                apply(WhatsAppChanges(removedChatIds = e.removedChatIds.orEmpty(), removedMessageIds = e.removedMessageIds.orEmpty(), cursor = "", more = false))
                refresh()
            }
            WhatsAppEventKind.CHAT, WhatsAppEventKind.MESSAGE -> refresh()
            WhatsAppEventKind.UNKNOWN -> Unit
        }
    }

    private fun onTyping(t: WhatsAppTypingEvent) {
        if (!WhatsAppRules.isChatId(t.chatId)) return
        val expires = Timestamps.parse(t.expiresAt) ?: return
        val state = t.stateValue
        if (state == WhatsAppTypingState.STOPPED || state == WhatsAppTypingState.UNKNOWN || !expires.isAfter(now())) {
            _state.update { it.copy(typing = it.typing - t.chatId) }
            return
        }
        val typing = WhatsAppTyping(t.chatId, state, t.senderName, expires)
        _state.update { it.copy(typing = it.typing + (t.chatId to typing)) }
        val gen = generation
        scope.launch {
            delay(Duration.between(now(), expires).toMillis().coerceIn(0, 60_000) + 50)
            if (gen == generation) _state.update { s -> if (s.typing[t.chatId] == typing) s.copy(typing = s.typing - t.chatId) else s }
        }
    }

    /**
     * A `whatsapp.received` push (already parsed and deduplicated): the changes are read, then a
     * notification for the chat unless it is open on screen. One past its `expires_at` only reads.
     */
    fun onPush(push: WhatsAppPush) {
        if (_state.value.support == WhatsAppSupport.ABSENT) return
        val gen = generation
        scope.launch {
            refresh().join()
            if (gen != generation) return@launch
            val s = _state.value
            if (s.disabled || !s.notify || now().epochSecond > push.expiresAtS) return@launch
            if (foreground && visibleChat == push.chatId) return@launch
            val chat = s.chats[push.chatId]
            when {
                chat == null -> if (s.offline || !s.chatsLoaded) notifier.showUnknown()
                chat.muted == true || chat.unread <= 0 -> Unit
                else -> notifier.show(chat.chatId, titleOf(chat), chat.unread)
            }
        }
    }

    // ---- one chat -------------------------------------------------------------------------

    /** The chat shows (or none): it is read, marked read and its notification goes. */
    fun setVisibleChat(chatId: String?) {
        val was = visibleChat
        if (was != null && was != chatId) stopTyping(was)
        visibleChat = chatId
        if (chatId == null) return
        notifier.cancel(chatId)
        // The newest page again: what changed while it was closed (how far back it was read stays).
        loadMessages(chatId, older = false)
        markRead(chatId)
    }

    /** The first page of a chat, or the next older one. */
    fun loadMessages(chatId: String, older: Boolean) {
        if (!WhatsAppRules.isChatId(chatId)) return
        val t = _state.value.threads[chatId]
        if (t?.loading == true) return
        val before = if (older) t?.nextBefore ?: t?.historyBefore ?: return else null
        if (older && t?.nextBefore == null && _state.value.status?.stateValue != WhatsAppState.CONNECTED) return
        val gen = generation
        scope.launch {
            val b = backendFor(gen) ?: return@launch
            _state.update { s -> s.copy(threads = s.threads + (chatId to (s.threads[chatId] ?: WhatsAppThread()).copy(loading = true, failed = false))) }
            try {
                val page = b.messages(chatId, MESSAGE_PAGE, before)
                if (gen != generation) return@launch
                _state.update { s ->
                    val cur = s.threads[chatId] ?: return@update s
                    val merged = mergeMessages(cur.messages, page.messages.filter { it.messageId !in cur.removedDuringLoad })
                    // Preserve the boundary on refresh. An empty response from the primary phone stops
                    // automatic loading but allows another try after a late sync.
                    val advance = older || !cur.loaded || cur.complete
                    val retry = older && cur.historyBefore != null && page.messages.isEmpty()
                    val thread = cur.copy(
                        messages = merged,
                        nextBefore = if (advance) page.nextBefore else cur.nextBefore,
                        historyBefore = if (advance && !retry) page.historyBefore else cur.historyBefore,
                        retryOlder = if (advance) retry else cur.retryOlder,
                        removedDuringLoad = emptySet(),
                        loaded = true,
                        loading = false,
                    )
                    s.copy(threads = s.threads + (chatId to thread), chats = mergeChats(s.chats, listOf(page.chat)), offline = false)
                }
                adoptFirstChats()
                if (visibleChat == chatId) markRead(chatId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen != generation) return@launch
                _state.update { s ->
                    val cur = s.threads[chatId] ?: return@update s
                    s.copy(threads = s.threads + (chatId to cur.copy(loading = false, failed = true, removedDuringLoad = emptySet())))
                }
                when {
                    e is ApiException && e.httpStatus == 401 -> onUnauthorized()
                    e is ApiException && e.code == DEVICE_DISABLED -> disabled()
                    e is ApiException && e.httpStatus == 404 -> {
                        // The chat is gone: it leaves the list.
                        _state.update { s -> s.copy(chats = s.chats - chatId, threads = s.threads - chatId) }
                    }
                    e !is ApiException -> _state.update { it.copy(offline = true) }
                }
            }
        }
    }

    /** Marks the chat read through its newest inbound message, once per message. */
    fun markRead(chatId: String) {
        val s = _state.value
        val chat = s.chats[chatId] ?: return
        if (chat.unread <= 0 || !foreground || visibleChat != chatId) return
        if (s.status?.stateValue == WhatsAppState.PAUSED) return
        // A read reply can preview an arrival not yet loaded into the open thread.
        val thread = s.threads[chatId]?.takeIf { it.loaded } ?: return
        val inbound = thread.messages.values
            .filter { it.directionValue == Direction.INBOUND && it.chatId == chatId }
            .maxWithOrNull(messageOrder) ?: return
        if (readThrough[chatId] == inbound.messageId) return
        readThrough[chatId] = inbound.messageId
        val gen = generation
        scope.launch {
            val b = backendFor(gen) ?: return@launch
            try {
                val updated = b.read(chatId, inbound.messageId, inbound.createdSeq)
                if (gen != generation) return@launch
                _state.update { st -> st.copy(chats = mergeChats(st.chats, listOf(updated))) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen != generation) return@launch
                readThrough.remove(chatId)
                checkAccess(e, gen)
            }
        }
    }

    // ---- drafts and typing ----------------------------------------------------------------

    fun draft(key: String): String = drafts[key].orEmpty()

    /** Kept in memory only; typing goes out at most every 5 s while connected. */
    fun setDraft(key: String, text: String) {
        val had = key in drafts
        if (text.isEmpty()) drafts.remove(key) else drafts[key] = text
        if (had != (key in drafts)) _state.update { it.copy(draftKeys = drafts.keys.toSet()) }
        if (!WhatsAppRules.isChatId(key)) return
        if (had != (key in drafts)) considerSuggestions(key)
        if (text.isBlank()) stopTyping(key) else typing(key)
    }

    private fun typing(chatId: String) {
        if (_state.value.status?.stateValue != WhatsAppState.CONNECTED) return
        val t = now()
        val last = typingSentAt[chatId]
        if (last != null && Duration.between(last, t) < TYPING_EVERY) return
        typingSentAt[chatId] = t
        putTyping(chatId, WhatsAppTypingRequest.TYPING)
    }

    private fun stopTyping(chatId: String) {
        val last = typingSentAt.remove(chatId) ?: return
        // Link stops by itself 15 s after the last one.
        if (Duration.between(last, now()) >= TYPING_LASTS) return
        putTyping(chatId, WhatsAppTypingRequest.STOPPED)
    }

    private fun putTyping(chatId: String, state: String) {
        val gen = generation
        scope.launch {
            val b = backendFor(gen) ?: return@launch
            try {
                b.typing(chatId, state)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Typing is best effort, but an access refusal still applies.
                checkAccess(e, gen)
            }
        }
    }

    // ---- sending --------------------------------------------------------------------------

    /**
     * Sends [raw] to an existing chat or, with [to], a first message to a number. Only while
     * connected, with a text WhatsApp takes. The key is kept on disk before the request goes;
     * returns it, or null when nothing was sent. Never retried: an unclear answer is looked up.
     */
    fun send(chatId: String?, to: String?, raw: String): String? {
        val s = _state.value
        val chat = chatId?.let { s.chats[it] }
        if ((chatId == null) == (to == null)) return null
        if (chatId != null && (chat == null || !WhatsAppRules.isChatId(chatId))) return null
        if (to != null && !WhatsAppRules.validE164(to)) return null
        val check = WhatsAppView.checkText(raw, s.status?.limits?.maxTextChars ?: WhatsAppRules.MAX_TEXT_CHARS)
        if (!WhatsAppView.canSend(s.status, chat, s.offline, check)) return null
        val text = check.text ?: return null
        val key = newKey()
        val p = WhatsAppPending(key, chatId, to, text, now(), WhatsAppPending.State.SENDING, epoch = s.status?.account?.linkedAt)
        val records = s.pending + p
        try {
            outbox.save(records)
        } catch (e: Exception) {
            Log.w(TAG, "whatsapp send not kept: ${e.javaClass.simpleName}")
            return null
        }
        val draftKey = chatId ?: toKey(to!!)
        drafts.remove(draftKey)
        _state.update { st -> st.copy(pending = st.pending + p, draftKeys = drafts.keys.toSet(), draftsChanged = st.draftsChanged + 1) }
        if (chatId != null) stopTyping(chatId)
        posting += key
        val gen = generation
        val ses = session
        scope.launch { post(p, gen, ses) }
        return key
    }

    /**
     * The one POST of [p]. It goes only while what it was written for still holds ([gen]); its
     * answer lands on the record if that is still held and nothing was cleared since ([ses]).
     */
    private suspend fun post(p: WhatsAppPending, gen: Long, ses: Long) {
        val b = backendFor(gen)
        if (b == null) {
            posting -= p.key
            if (ses == session && held(p.key)) setPending(p.key, WhatsAppPending.State.UNSURE, null)
            return
        }
        try {
            val m = if (p.photo) {
                val jpeg = pendingPhotos[p.key]
                val chatId = p.chatId
                if (jpeg == null || chatId == null) {
                    // Never sent: the picture went from memory before its request could go.
                    if (ses == session && held(p.key)) setPending(p.key, WhatsAppPending.State.NOT_SENT, PHOTO_GONE)
                    return
                }
                b.sendPhoto(SendWhatsAppPhotoRequest(chatId = chatId, text = p.text, jpeg = WhatsAppPhotoRules.encode(jpeg)), p.key)
            } else {
                b.send(SendWhatsAppRequest(chatId = p.chatId, to = if (p.chatId == null) p.to else null, text = p.text), p.key)
            }
            if (ses != session || !held(p.key)) return
            settled(p.key, m)
            Log.i(TAG, "whatsapp send answered ${m.statusValue}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (ses != session || !held(p.key)) return
            when {
                // Access is checked again after dispatch. Losing it is not proof of failure.
                e.httpStatus == 401 || e.code == DEVICE_DISABLED -> {
                    setPending(p.key, WhatsAppPending.State.UNSURE, null)
                    checkAccess(e, gen)
                }
                e.httpStatus == 410 || e.code == RESYNC -> lost(p.key)
                e.httpStatus !in 400..499 || WhatsAppView.ambiguous(e.httpStatus) ->
                    setPending(p.key, WhatsAppPending.State.UNSURE, null)
                // An older Link server has no photo route: nothing was sent.
                p.photo && (e.httpStatus == 404 || e.httpStatus == 405) && !e.code.startsWith("whatsapp_") ->
                    setPending(p.key, WhatsAppPending.State.NOT_SENT, NO_PHOTOS)
                else -> {
                    setPending(p.key, WhatsAppPending.State.NOT_SENT, WhatsAppView.errorText(e.code, e.retryAfterS))
                    if (e.code == "whatsapp_paused" || e.code == "whatsapp_cannot_send" || e.code == "whatsapp_not_linked") refresh()
                }
            }
            Log.i(TAG, "whatsapp send answered ${e.httpStatus}")
        } catch (e: Exception) {
            if (ses != session || !held(p.key)) return
            // No answer (or a key change in flight): it may have arrived. Looked up, never sent again.
            setPending(p.key, WhatsAppPending.State.UNSURE, null)
            _state.update { it.copy(offline = true) }
            Log.i(TAG, "whatsapp send: no answer (${e.javaClass.simpleName})")
        } finally {
            posting -= p.key
        }
    }

    /**
     * `410 whatsapp_resync_required` on a send or its lookup: Link holds no record of it any more
     * (linked again, deleted or expired). That proves nothing: it may have arrived. It stays
     * unsure with “Check your primary phone”, is never sent or looked up again by itself, and the inbox is read again.
     */
    private fun lost(key: String) {
        setPending(key, WhatsAppPending.State.UNSURE, null, LOST)
        refresh()
    }

    /** The send's message is known: it replaces the pending bubble. */
    private fun settled(key: String, m: WhatsAppMessage) {
        val jpeg = pendingPhotos.remove(key)
        _state.update { s ->
            val t = s.threads[m.chatId]
            val threads = if (t != null && t.loaded) s.threads + (m.chatId to t.copy(messages = mergeMessages(t.messages, listOf(m)))) else s.threads
            // The picture this phone sent shows at once under the message's own id: never read back.
            val mine = s.photos[pendingSlot(key)]
            var photos = s.photos - pendingSlot(key)
            if (mine is WhatsAppPhotoLoad.Ready && WhatsAppView.showsPhoto(m) && jpeg != null && m.messageId !in photos) photos = photos + (m.messageId to mine)
            s.copy(
                pending = s.pending.filterNot { it.key == key },
                // Within the memory budget: a run of sent photos counts like received ones once settled.
                photos = trimPhotos(photos),
                threads = threads,
                checking = s.checking - key,
                notes = s.notes - key,
                offline = false,
            )
        }
        saveOutbox()
        // A first message's chat, or the chat's new last message, comes with the changes.
        refresh()
    }

    private fun setPending(key: String, state: WhatsAppPending.State, reason: String?, note: String? = null) {
        _state.update { s ->
            s.copy(
                pending = s.pending.map { if (it.key == key) it.copy(state = state, reason = reason) else it },
                checking = s.checking - key,
                notes = if (note == null) s.notes - key else s.notes + (key to note),
            )
        }
        saveOutbox()
    }

    private fun saveOutbox() {
        runCatching { outbox.save(_state.value.pending) }
            .onFailure { Log.w(TAG, "whatsapp outbox not saved: ${it.javaClass.simpleName}") }
    }

    /**
     * Check now on a send without an answer: `GET /v1/whatsapp/sends/{key}`, which never sends.
     * Only a `404 not_found` for a well-formed key in the first six days proves nothing was sent, and
     * only while this server's WhatsApp is still the account linked when it was sent, on a fresh
     * status read. A `410`, another account, an unavailable service or an older server prove nothing.
     */
    fun checkSend(key: String) {
        val p = _state.value.pending.firstOrNull { it.key == key } ?: return
        if (key in _state.value.checking || key in posting) return
        if (p.state != WhatsAppPending.State.UNSURE) return
        if (!WhatsAppView.withinCheckWindow(p, now())) return
        if (!WhatsAppView.isSendKey(key)) {
            // A key Link can't ask about (a damaged record): only your primary phone can tell.
            setPending(key, WhatsAppPending.State.UNSURE, null, CANT_TELL)
            return
        }
        val gen = generation
        val ses = session
        _state.update { s -> s.copy(checking = s.checking + key, notes = s.notes - key) }
        scope.launch {
            val b = backendFor(gen)
            if (b == null) {
                if (ses == session) _state.update { s -> s.copy(checking = s.checking - key) }
                return@launch
            }
            try {
                val m = b.sendLookup(key)
                if (ses != session || !held(key)) return@launch
                settled(key, m)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (ses != session || !held(key)) return@launch
                when {
                    e.httpStatus == 401 -> {
                        _state.update { s -> s.copy(checking = s.checking - key) }
                        onUnauthorized()
                    }
                    e.code == DEVICE_DISABLED -> {
                        setPending(key, WhatsAppPending.State.UNSURE, null, WhatsAppView.errorText(e.code) + ".")
                        disabled()
                    }
                    e.httpStatus == 410 || e.code == RESYNC -> lost(key)
                    e.httpStatus == 404 && e.code == "not_found" && fenceProves(p) -> fenced(b, p, ses)
                    e.httpStatus == 404 -> setPending(key, WhatsAppPending.State.UNSURE, null, CANT_TELL)
                    else -> setPending(key, WhatsAppPending.State.UNSURE, null, WhatsAppView.errorText(e.code, e.retryAfterS) + ".")
                }
            } catch (e: Exception) {
                if (ses != session || !held(key)) return@launch
                setPending(key, WhatsAppPending.State.UNSURE, null, OFFLINE_NOTE)
                _state.update { it.copy(offline = true) }
            }
        }
    }

    /**
     * A fenced key: nothing was sent, if WhatsApp on Link is still the account [p] was sent
     * from. Asked once more, so a relink or a service gone in between never reads as “not sent”.
     */
    private suspend fun fenced(b: WhatsAppBackend, p: WhatsAppPending, ses: Long) {
        var refused: ApiException? = null
        val fresh = try {
            b.status()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            refused = e
            null
        } catch (e: Exception) {
            null
        }
        if (ses != session || !held(p.key)) return
        val linkedAt = fresh?.account?.linkedAt
        when {
            refused?.httpStatus == 401 -> {
                _state.update { it.copy(checking = it.checking - p.key) }
                onUnauthorized()
            }
            refused?.code == DEVICE_DISABLED -> disabled()
            // A server without WhatsApp now (older): its 404 was never the fence's.
            refused?.httpStatus == 404 -> setPending(p.key, WhatsAppPending.State.UNSURE, null, CANT_TELL)
            refused != null -> setPending(p.key, WhatsAppPending.State.UNSURE, null, WhatsAppView.errorText(refused.code, refused.retryAfterS) + ".")
            // The key stays fenced on the server: the next Check now asks again.
            fresh == null -> setPending(p.key, WhatsAppPending.State.UNSURE, null, OFFLINE_NOTE)
            fresh.stateValue.linked && linkedAt != null && linkedAt == p.epoch && fenceProves(p) ->
                setPending(p.key, WhatsAppPending.State.NOT_SENT, WhatsAppView.errorText("whatsapp_send_abandoned"))
            fresh.stateValue == WhatsAppState.UNAVAILABLE ->
                setPending(p.key, WhatsAppPending.State.UNSURE, null, WhatsAppView.errorText("whatsapp_unavailable") + ".")
            else -> {
                setPending(p.key, WhatsAppPending.State.UNSURE, null, CANT_TELL)
                if (linkedAt != _state.value.status?.account?.linkedAt) refresh()
            }
        }
    }

    private fun fenceProves(p: WhatsAppPending): Boolean {
        val s = _state.value
        return s.support == WhatsAppSupport.PRESENT &&
            p.epoch != null && p.epoch == s.status?.account?.linkedAt &&
            WhatsAppView.isSendKey(p.key) &&
            WhatsAppView.withinCheckWindow(p, now())
    }

    /** Sends without an answer are looked up (never sent) on foreground and a reconnect. */
    private fun recoverPending() {
        val s = _state.value
        if (s.status?.account == null) return
        s.pending.filter { it.state == WhatsAppPending.State.UNSURE && it.key !in s.checking && it.key !in posting && s.notes[it.key] !in SETTLED_NOTES }
            .forEach { checkSend(it.key) }
    }

    /** Check now on a message the server marks uncertain: `GET /v1/whatsapp/messages/{id}`. Never sends. */
    fun checkMessage(messageId: String) {
        if (!WhatsAppRules.isMessageId(messageId) || messageId in _state.value.checking) return
        val gen = generation
        _state.update { s -> s.copy(checking = s.checking + messageId, notes = s.notes - messageId) }
        scope.launch {
            val b = backendFor(gen)
            if (b == null) {
                if (gen == generation) _state.update { s -> s.copy(checking = s.checking - messageId) }
                return@launch
            }
            val note = try {
                val m = b.message(messageId)
                if (gen != generation) return@launch
                upsert(m)
                if (m.statusValue == WhatsAppMessageStatus.UNCERTAIN) "Still not confirmed. WhatsApp may confirm it later." else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation) return@launch
                if (e.httpStatus == 401) onUnauthorized()
                if (e.code == DEVICE_DISABLED) {
                    disabled()
                    return@launch
                }
                WhatsAppView.errorText(e.code, e.retryAfterS) + "."
            } catch (e: Exception) {
                if (gen != generation) return@launch
                OFFLINE_NOTE
            }
            _state.update { s -> s.copy(checking = s.checking - messageId, notes = if (note == null) s.notes - messageId else s.notes + (messageId to note)) }
        }
    }

    private fun upsert(m: WhatsAppMessage) {
        _state.update { s ->
            val t = s.threads[m.chatId]
            val threads = if (t != null && t.loaded) s.threads + (m.chatId to t.copy(messages = mergeMessages(t.messages, listOf(m)))) else s.threads
            val chats = s.chats[m.chatId]?.let { c ->
                if (c.lastMessage?.messageId == m.messageId && m.version > c.lastMessage.version) s.chats + (c.chatId to c.copy(lastMessage = m)) else s.chats
            } ?: s.chats
            s.copy(threads = threads, chats = chats)
        }
    }

    /** Edit on a send that wasn't made: its text goes back into the draft, after what is there. */
    fun editPending(key: String) {
        val p = _state.value.pending.firstOrNull { it.key == key && it.state == WhatsAppPending.State.NOT_SENT } ?: return
        val jpeg = pendingPhotos[key]
        val chatId = p.chatId
        if (p.photo && jpeg != null && chatId != null) {
            // The picture is still in memory: back among the chat's photos, with its caption.
            val size = WhatsAppPhotoRules.jpegSize(jpeg) ?: (1 to 1)
            val back = WhatsAppAttachment(newKey(), jpeg, size.first, size.second, p.text)
            pendingPhotos.remove(key)
            _state.update { s ->
                val list = s.attachments[chatId].orEmpty()
                s.copy(
                    pending = s.pending.filterNot { it.key == key },
                    notes = s.notes - key,
                    photos = s.photos - pendingSlot(key),
                    attachments = s.attachments + (chatId to list + back),
                    draftsChanged = s.draftsChanged + 1,
                )
            }
            saveOutbox()
            return
        }
        pendingPhotos.remove(key)
        _state.update { s -> s.copy(photos = s.photos - pendingSlot(key)) }
        val draftKey = p.chatId ?: p.to?.let(::toKey) ?: return
        drafts[draftKey] = WhatsAppView.moveToSms(p.text, drafts[draftKey].orEmpty())
        _state.update { s ->
            s.copy(pending = s.pending.filterNot { it.key == key }, notes = s.notes - key, draftKeys = drafts.keys.toSet(), draftsChanged = s.draftsChanged + 1)
        }
        saveOutbox()
    }

    /** Delete on a send that wasn't made, or one too old to look up. */
    fun deletePending(key: String) {
        val p = _state.value.pending.firstOrNull { it.key == key } ?: return
        if (p.state != WhatsAppPending.State.NOT_SENT &&
            (p.state != WhatsAppPending.State.UNSURE || WhatsAppView.withinCheckWindow(p, now()))) return
        pendingPhotos.remove(key)
        _state.update { s -> s.copy(pending = s.pending.filterNot { it.key == key }, notes = s.notes - key, photos = s.photos - pendingSlot(key)) }
        saveOutbox()
    }

    // ---- photos ---------------------------------------------------------------------------

    /** The photos picked for [chatId] and not sent yet. */
    fun attachments(chatId: String): List<WhatsAppAttachment> = _state.value.attachments[chatId].orEmpty()

    /**
     * Photos picked or taken for [chatId] (made ready to send: in every limit), after any already
     * there, up to [WhatsAppPhotoRules.MAX_PICK]. The first one picked takes the draft as its caption.
     * Returns how many were left out.
     */
    fun addAttachments(chatId: String, picked: List<WhatsAppAttachment>): Int {
        if (!WhatsAppRules.isChatId(chatId)) return picked.size
        val ok = picked.filter { WhatsAppPhotoRules.sendable(it.jpeg) }
        val had = attachments(chatId)
        val room = (WhatsAppPhotoRules.MAX_PICK - had.size).coerceAtLeast(0)
        var add = ok.take(room)
        if (add.isEmpty()) return picked.size
        if (had.isEmpty()) {
            val draft = drafts.remove(chatId).orEmpty()
            if (draft.isNotEmpty()) add = listOf(add.first().withCaption(draft)) + add.drop(1)
            stopTyping(chatId)
        }
        _state.update { s -> s.copy(attachments = s.attachments + (chatId to had + add), draftKeys = drafts.keys.toSet(), draftsChanged = s.draftsChanged + 1) }
        return picked.size - add.size
    }

    fun setCaption(chatId: String, id: String, caption: String) {
        _state.update { s ->
            val list = s.attachments[chatId] ?: return@update s
            s.copy(attachments = s.attachments + (chatId to list.map { if (it.id == id) it.withCaption(caption) else it }))
        }
    }

    /** One photo out of the picked ones; when none is left, its caption goes back into the draft. */
    fun removeAttachment(chatId: String, id: String) {
        val list = attachments(chatId)
        val gone = list.firstOrNull { it.id == id } ?: return
        val rest = list - gone
        var changed = false
        if (rest.isEmpty() && gone.caption.isNotBlank()) {
            drafts[chatId] = WhatsAppView.moveToSms(gone.caption, drafts[chatId].orEmpty())
            changed = true
        }
        _state.update { s ->
            s.copy(
                attachments = if (rest.isEmpty()) s.attachments - chatId else s.attachments + (chatId to rest),
                draftKeys = drafts.keys.toSet(),
                draftsChanged = if (changed) s.draftsChanged + 1 else s.draftsChanged,
            )
        }
    }

    /**
     * Sends every photo picked for [chatId], each as its own message with its own key kept on disk
     * (its caption, never the picture) before its request goes, one after another in the order
     * picked. Only while the chat can send and every caption is one WhatsApp takes. Returns how
     * many went; those that couldn't be kept stay picked. Never retried: an unclear answer is looked up.
     */
    fun sendPhotos(chatId: String): Int {
        val s = _state.value
        val chat = s.chats[chatId] ?: return 0
        val picked = s.attachments[chatId].orEmpty()
        if (picked.isEmpty() || WhatsAppView.sendBlock(s.status, chat, s.offline) != null) return 0
        val max = s.status?.limits?.maxTextChars ?: WhatsAppRules.MAX_TEXT_CHARS
        val captions = picked.map { WhatsAppPhotoRules.caption(it.caption, max) }
        if (captions.any { !it.ok } || picked.any { !WhatsAppPhotoRules.sendable(it.jpeg) }) return 0
        val start = now()
        val sent = ArrayList<WhatsAppPending>()
        for ((i, a) in picked.withIndex()) {
            val p = WhatsAppPending(newKey(), chatId, null, captions[i].text.orEmpty(), start.plusMillis(i.toLong()), WhatsAppPending.State.SENDING, epoch = s.status?.account?.linkedAt, photo = true)
            try {
                outbox.save(_state.value.pending + sent + p)
            } catch (e: Exception) {
                Log.w(TAG, "whatsapp photo not kept: ${e.javaClass.simpleName}")
                break
            }
            pendingPhotos[p.key] = a.jpeg
            sent += p
        }
        if (sent.isEmpty()) return 0
        val left = picked.drop(sent.size)
        _state.update { st ->
            st.copy(
                pending = st.pending + sent,
                photos = st.photos + sent.mapIndexed { i, p -> pendingSlot(p.key) to WhatsAppPhotoLoad.Ready(picked[i].jpeg, picked[i].width, picked[i].height) },
                attachments = if (left.isEmpty()) st.attachments - chatId else st.attachments + (chatId to left),
                draftsChanged = st.draftsChanged + 1,
            )
        }
        stopTyping(chatId)
        sent.forEach { posting += it.key }
        val gen = generation
        val ses = session
        // One after another, so they arrive in the order picked.
        scope.launch { for (p in sent) post(p, gen, ses) }
        return sent.size
    }

    /**
     * A received photo, read into memory when its bubble shows (or again after a failure, with
     * [retry]). Only for a message Link still holds as a photo it serves; a `404` means Link
     * doesn't hold it any more. A picture outside the limits is never drawn.
     */
    fun loadPhoto(messageId: String, retry: Boolean = false) {
        if (!WhatsAppRules.isMessageId(messageId)) return
        val s = _state.value
        when (s.photos[messageId]) {
            null -> Unit
            WhatsAppPhotoLoad.Failed -> if (!retry) return
            else -> return
        }
        if (s.disabled || !photoHeld(messageId)) return
        val gen = generation
        _state.update { st -> st.copy(photos = st.photos + (messageId to WhatsAppPhotoLoad.Loading)) }
        scope.launch {
            val b = backendFor(gen)
            val load: WhatsAppPhotoLoad = if (b == null) {
                WhatsAppPhotoLoad.Failed
            } else {
                try {
                    val bytes = WhatsAppPhotoRules.decode(b.photo(messageId).jpeg)
                    val size = bytes?.let(WhatsAppPhotoRules::checkReceived)
                    if (bytes == null || size == null) {
                        Log.i(TAG, "whatsapp photo refused: not a JPEG Link shows")
                        WhatsAppPhotoLoad.Failed
                    } else {
                        WhatsAppPhotoLoad.Ready(bytes, size.first, size.second)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    checkAccess(e, gen)
                    if (e.httpStatus == 404 || e.httpStatus == 410) WhatsAppPhotoLoad.Gone else WhatsAppPhotoLoad.Failed
                } catch (e: Exception) {
                    WhatsAppPhotoLoad.Failed
                }
            }
            if (gen != generation) return@launch
            _state.update { st ->
                // Removed or deleted for everyone while it was read: it never shows.
                if (st.photos[messageId] != WhatsAppPhotoLoad.Loading) return@update st
                if (!photoHeld(messageId, st)) return@update st.copy(photos = st.photos - messageId)
                st.copy(photos = trimPhotos(st.photos + (messageId to load)))
            }
        }
    }

    /** The message is still held as a photo Link serves (in a loaded chat, or as a chat's last message). */
    private fun photoHeld(messageId: String, s: WhatsAppUiState = _state.value): Boolean {
        val m = s.threads.values.firstNotNullOfOrNull { it.messages[messageId] }
            ?: s.chats.values.firstOrNull { it.lastMessage?.messageId == messageId }?.lastMessage
            ?: s.search?.hits?.firstOrNull { it.message?.messageId == messageId }?.message
            ?: return false
        return WhatsAppView.showsPhoto(m)
    }

    /** Received photos kept in memory: the oldest read go first past [PHOTO_MEMORY]; this phone's own sends stay. */
    private fun trimPhotos(photos: Map<String, WhatsAppPhotoLoad>): Map<String, WhatsAppPhotoLoad> {
        var total = photos.values.sumOf { (it as? WhatsAppPhotoLoad.Ready)?.jpeg?.size?.toLong() ?: 0L }
        if (total <= PHOTO_MEMORY) return photos
        val out = LinkedHashMap(photos)
        for ((k, v) in photos) {
            if (total <= PHOTO_MEMORY) break
            if (k.startsWith(PENDING_PREFIX) || v !is WhatsAppPhotoLoad.Ready) continue
            out.remove(k)
            total -= v.jpeg.size
        }
        return out
    }

    private fun pendingSlot(key: String) = PENDING_PREFIX + key

    // ---- reply suggestions ----------------------------------------------------------------

    /**
     * This phone's Reply suggestions: off unless turned on (the WhatsApp page says the chat's
     * recent text goes to OpenAI). Off drops what was asked and any answer on its way.
     */
    fun setSuggest(on: Boolean) {
        _state.update { it.copy(suggestOn = on, suggestRenew = false, suggestion = if (on) it.suggestion else null) }
        saveSuggest(on)
        if (!on) {
            suggestJob?.cancel()
            suggestFor = null
            suggestAsked = null
        }
    }

    /** The message of [chatId] suggestions may be asked for now ([WhatsAppView.suggestionTarget]), with this phone's own draft. */
    private fun suggestTarget(chatId: String, s: WhatsAppUiState = _state.value): WhatsAppMessage? {
        if (!s.suggestOn || s.disabled || !foreground || visibleChat != chatId) return null
        val thread = s.threads[chatId]?.takeIf { it.loaded } ?: return null
        return WhatsAppView.suggestionTarget(
            s.status, s.chats[chatId], thread.messages.values, s.pending, s.offline,
            drafts[chatId].orEmpty(), s.attachments[chatId].orEmpty().isNotEmpty(),
        )
    }

    /**
     * The open chat changed (a new message, the draft emptied, a send settled, the link
     * connected): ask for suggestions for its newest inbound text once it stays that way a moment,
     * once per message. An answer for anything but what the chat still shows is dropped.
     */
    fun considerSuggestions(chatId: String) {
        val target = suggestTarget(chatId)
        val want = target?.let { SuggestKey(chatId, it.messageId, it.version) }
        val running = suggestJob?.isActive == true
        if (want == null) {
            // Still waiting out the pause: nothing goes. A request already out finishes, and its answer is checked.
            if (running && !suggestOut) suggestJob?.cancel()
            return
        }
        if (want == suggestAsked || (running && want == suggestFor)) return
        suggestJob?.cancel()
        suggestFor = want
        suggestOut = false
        val gen = generation
        suggestJob = scope.launch {
            delay(WhatsAppReplyRules.PAUSE_MS)
            if (gen != generation || !stillTarget(want)) return@launch
            val b = backendFor(gen) ?: return@launch
            suggestOut = true
            suggestAsked = want
            val replies = try {
                b.suggestions(chatId, want.messageId).replies
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing to show: no chips, and no second request for this message.
                if (e is ApiException) Log.i(TAG, "whatsapp suggestions refused: ${e.httpStatus}") else Log.i(TAG, "whatsapp suggestions: no answer")
                checkAccess(e, gen)
                return@launch
            } finally {
                suggestOut = false
            }
            if (gen != generation) return@launch
            // Stale: another message arrived, it was edited, a draft was started or the chat closed meanwhile.
            if (!stillTarget(want)) return@launch
            val max = _state.value.status?.limits?.maxTextChars ?: WhatsAppRules.MAX_TEXT_CHARS
            _state.update { it.copy(suggestion = WhatsAppSuggestion(chatId, want.messageId, want.version, WhatsAppReplyRules.clean(replies, max))) }
        }
    }

    private fun stillTarget(want: SuggestKey): Boolean =
        suggestTarget(want.chatId)?.let { it.messageId == want.messageId && it.version == want.version } == true

    /** A request for suggestions is out (past its pause): it isn't cancelled when the chat changes, only its answer dropped. */
    private var suggestOut = false

    private fun dropSuggestions() {
        suggestJob?.cancel()
        suggestFor = null
        suggestAsked = null
        suggestOut = false
        _state.update { if (it.suggestion == null) it else it.copy(suggestion = null) }
    }

    // ---- search and lookup ----------------------------------------------------------------

    /** The search's WhatsApp part (`POST /v1/whatsapp/search`, the query in the body), after a short pause. */
    fun search(query: String) {
        val q = query.trim()
        searchJob?.cancel()
        if (q.isEmpty() || !_state.value.shown || _state.value.status?.stateValue?.canRead != true) {
            _state.update { it.copy(search = null) }
            return
        }
        _state.update { s ->
            val keep = s.search?.takeIf { it.query == q }?.hits.orEmpty()
            s.copy(search = WhatsAppSearch(q, keep, loading = true))
        }
        val gen = generation
        searchJob = scope.launch {
            delay(SEARCH_PAUSE_MS)
            val b = backendFor(gen) ?: return@launch
            val result = try {
                WhatsAppSearch(q, b.search(q, null).hits)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation) return@launch
                if (e.httpStatus == 401) onUnauthorized()
                if (e.code == DEVICE_DISABLED) {
                    disabled()
                    return@launch
                }
                WhatsAppSearch(q, error = WhatsAppView.errorText(e.code, e.retryAfterS))
            } catch (e: Exception) {
                WhatsAppSearch(q, error = "Can't reach the Link server")
            }
            if (gen != generation) return@launch
            _state.update { s -> if (s.search?.query == q) s.copy(search = result) else s }
        }
    }

    fun closeSearch() {
        searchJob?.cancel()
        _state.update { it.copy(search = null) }
    }

    /**
     * A search hit opens: its chat is held from the hit when the list hasn't read it yet (a chat
     * older than the first page), so it opens at once and its messages are read.
     */
    fun openSearchHit(chatId: String) {
        val hit = _state.value.search?.hits?.firstOrNull { it.chat.chatId == chatId } ?: return
        if (chatId in _state.value.chats) return
        _state.update { s -> s.copy(chats = mergeChats(s.chats, listOf(hit.chat))) }
        adoptFirstChats()
    }

    /** One number the person picked or typed, on their tap only (5 a minute). */
    fun lookup(to: String) {
        if (!WhatsAppRules.validE164(to)) return
        val cur = _state.value.lookup
        if (cur != null && cur.to == to && (cur.busy || cur.onWhatsApp != null)) return
        val local = WhatsAppView.chatForPeer(to, _state.value.chats.values)
        if (local != null) {
            _state.update { it.copy(lookup = WhatsAppLookup(to, busy = false, onWhatsApp = true, chat = local)) }
            return
        }
        lookupJob?.cancel()
        _state.update { it.copy(lookup = WhatsAppLookup(to)) }
        val gen = generation
        lookupJob = scope.launch {
            val b = backendFor(gen) ?: return@launch
            val result = try {
                val r = b.lookup(to)
                // Answered for an account or a phone that has gone since: it never comes back.
                if (gen != generation) return@launch
                r.chat?.let { chat ->
                    _state.update { s -> s.copy(chats = mergeChats(s.chats, listOf(chat))) }
                    adoptFirstChats()
                }
                WhatsAppLookup(to, busy = false, onWhatsApp = r.onWhatsapp, chat = r.chat)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation) return@launch
                if (e.httpStatus == 401) onUnauthorized()
                if (e.code == DEVICE_DISABLED) {
                    disabled()
                    return@launch
                }
                if (e.code == "whatsapp_not_on_whatsapp") WhatsAppLookup(to, busy = false, onWhatsApp = false)
                else WhatsAppLookup(to, busy = false, error = WhatsAppView.errorText(e.code, e.retryAfterS))
            } catch (e: Exception) {
                WhatsAppLookup(to, busy = false, error = "Can't reach the Link server")
            }
            if (gen != generation) return@launch
            _state.update { s -> if (s.lookup?.to == to) s.copy(lookup = result) else s }
        }
    }

    fun clearLookup() {
        lookupJob?.cancel()
        _state.update { it.copy(lookup = null) }
    }

    // ---- the WhatsApp page ----------------------------------------------------------------

    fun setNotify(on: Boolean) {
        _state.update { it.copy(notify = on) }
        saveNotify(on)
        if (!on) notifier.cancelAll()
        onSupportChanged()
    }

    /**
     * Whether the push registration asks for `whatsapp.received` (contract 5.8): only with this
     * phone's notifications on, and only from a server whose status answered `200` for this
     * enrollment. Until this start's status answers (a cold start, no network, a timeout, a new FCM
     * token in the background) the last answer kept counts, so confirmed alerts aren't dropped and
     * a server that answered `404` isn't asked. [alertsRefused] leaves them out until the status
     * answers `200` again at a later start.
     */
    fun alertsWanted(): Boolean {
        val s = _state.value
        return s.notify && s.support != WhatsAppSupport.ABSENT && seen.seen
    }

    /** The server refused `whatsapp_alerts` (an older one, rolled back): the registration leaves it out. */
    fun alertsRefused() {
        seen.seen = false
    }

    fun setPaused(paused: Boolean) = patch(WhatsAppSettingsPatch(paused = paused))

    fun setReadReceipts(on: Boolean) = patch(WhatsAppSettingsPatch(readReceipts = on))

    private fun patch(p: WhatsAppSettingsPatch) {
        val now = _state.value
        if (now.manage.busy) return
        // Pause, resume and read receipts are a linked session's (contract 4.20): a link WhatsApp
        // removed (`logged_out`), none, or a phone paused in Link has nothing to change.
        if (now.disabled || now.status?.stateValue?.linked != true) return
        val gen = generation
        val ses = session
        _state.update { it.copy(manage = it.manage.copy(busy = true, error = null)) }
        scope.launch {
            val b = backendFor(gen)
            if (b == null) {
                if (ses == session) _state.update { it.copy(manage = it.manage.copy(busy = false)) }
                return@launch
            }
            try {
                val status = b.settings(p)
                // A late result must not restore a link that disappeared during the request.
                if (ses != session || gen != generation) return@launch
                applyStatus(status)
                _state.update { it.copy(manage = it.manage.copy(busy = false)) }
                if (p.paused == false) refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ses != session || gen != generation) return@launch
                manageFailed(e, changes = true)
            }
        }
    }

    /** Link the primary: the QR code, asked for again shortly before it expires while the page shows it. */
    fun requestLinkCode() {
        if (_state.value.manage.busy || linkJob?.isActive == true) return
        val gen = generation
        val run = ++linkRun
        // Still the request the page shows: not cancelled, put in the background, signed out or another account.
        fun current() = gen == generation && run == linkRun
        _state.update { it.copy(manage = it.manage.copy(busy = true, error = null, linking = true, removeOnPrimary = false, expired = false)) }
        linkJob = scope.launch {
            try {
                // 30 codes a phone an hour: a few in a row, then the person asks again.
                repeat(MAX_CODES) {
                    val b = (if (current()) backend() else null) ?: run {
                        if (current()) _state.update { it.copy(manage = it.manage.copy(code = null, linking = false, busy = false)) }
                        return@launch
                    }
                    val code = b.link()
                    if (!current()) return@launch
                    _state.update { it.copy(manage = it.manage.copy(busy = false, code = code, linking = true)) }
                    val expires = Timestamps.parse(code.expiresAt) ?: now().plusSeconds(20)
                    // The server answers the same code while it has more than 5 s left; the status shows the scan.
                    val until = expires.minusSeconds(4)
                    while (now().isBefore(until) && current()) {
                        delay(LINK_POLL_MS)
                        val status = try {
                            b.status()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ApiException) {
                            if (e.httpStatus == 401 || e.code == DEVICE_DISABLED) throw e
                            continue
                        } catch (e: Exception) {
                            continue
                        }
                        if (!current()) return@launch
                        applyStatus(status)
                        if (status.stateValue.linked) {
                            refresh()
                            return@launch
                        }
                    }
                }
                if (current()) _state.update { it.copy(manage = it.manage.copy(code = null, linking = false, busy = false, expired = true)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!current()) return@launch
                _state.update { it.copy(manage = it.manage.copy(code = null, linking = false)) }
                if (e is ApiException && e.code == "whatsapp_already_linked") refresh()
                manageFailed(e, changes = false)
            }
        }
    }

    /** Cancel, leaving the page, the background or the lock: the code is dropped, never kept. */
    fun hideLinkCode() {
        val running = linkJob?.isActive == true
        linkRun++
        linkJob?.cancel()
        linkJob = null
        _state.update { s ->
            if (!running && s.manage.code == null && !s.manage.linking) s
            else s.copy(manage = s.manage.copy(code = null, linking = false, busy = false))
        }
    }

    /**
     * Unlink, after the person confirmed: Link deletes its WhatsApp store; this phone drops what
     * it held. The answer counts even when a status event about the unlink came first (that
     * already dropped the account): only it says whether to remove Link on the primary too.
     */
    fun unlink() {
        if (_state.value.manage.busy) return
        val gen = generation
        val ses = session
        _state.update { it.copy(manage = it.manage.copy(busy = true, error = null)) }
        scope.launch {
            val b = backendFor(gen)
            if (b == null) {
                if (ses == session) _state.update { it.copy(manage = it.manage.copy(busy = false)) }
                return@launch
            }
            try {
                val r = b.unlink()
                if (ses != session || (gen != generation && epoch != null)) return@launch
                Log.i(TAG, "whatsapp unlinked (remote removed: ${r.remoteRemoved})")
                dropAccount()
                epoch = r.status.account?.linkedAt
                _state.update { it.copy(status = r.status, manage = WhatsAppManage(removeOnPrimary = !r.remoteRemoved)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ses != session) return@launch
                manageFailed(e, changes = true)
            }
        }
    }

    fun dismissManageError() {
        _state.update { it.copy(manage = it.manage.copy(error = null, removeOnPrimary = false, expired = false)) }
    }

    /**
     * A page request without its answer: a refusal ([ApiException] 4xx) changed nothing; no
     * answer or a 5xx may have, for a setting or an unlink ([changes]): the page says so and
     * reads the status again, rather than claim nothing changed.
     */
    private fun manageFailed(e: Exception, changes: Boolean) {
        val unclear = e !is ApiException || e.httpStatus !in 400..499 || WhatsAppView.ambiguous(e.httpStatus)
        val text = when {
            e is ApiException && e.httpStatus == 401 -> {
                onUnauthorized()
                null
            }
            unclear && changes -> MAYBE_CHANGED
            e is ApiException -> WhatsAppView.errorText(e.code, e.retryAfterS) + "."
            else -> OFFLINE_NOTE
        }
        _state.update { it.copy(manage = it.manage.copy(busy = false, error = text)) }
        if (e is ApiException) Log.i(TAG, "whatsapp page request refused: ${e.httpStatus}")
        if (e is ApiException && e.code == DEVICE_DISABLED) disabled() else if (unclear && changes) refresh()
    }

    // ---- clearing -------------------------------------------------------------------------

    /** History held of the account (a resync): chats, messages, typing, search; drafts and sends stay. */
    private fun dropHistory() {
        cursor = null
        chatsBefore = null
        readThrough.clear()
        dropSuggestions()
        _state.update {
            it.copy(
                chats = emptyMap(), threads = emptyMap(), typing = emptyMap(), search = null, lookup = null, chatsLoaded = false, moreChats = false,
                // This phone's own sends keep their pictures; received ones go with the history.
                photos = it.photos.filterKeys { k -> k.startsWith(PENDING_PREFIX) },
            )
        }
    }

    /** Another linked account, or none: everything of the old one goes, drafts and sends included. */
    private fun dropAccount() {
        generation++
        hideLinkCode()
        searchJob?.cancel()
        lookupJob?.cancel()
        dropHistory()
        posting.clear()
        typingSentAt.clear()
        runCatching { outbox.clear() }
        drafts.clear()
        pendingPhotos.clear()
        _state.update { it.copy(draftKeys = emptySet(), draftsChanged = it.draftsChanged + 1, pending = emptyList(), outboxDamaged = false, checking = emptySet(), notes = emptyMap(), manage = WhatsAppManage(), photos = emptyMap(), attachments = emptyMap()) }
        notifier.cancelAll()
    }

    /**
     * `403 device_disabled`: this phone was paused in Link, so it has no WhatsApp until it is
     * enabled again: the history, the status (its counts) and the QR code go now. Drafts and the
     * sends without an outcome stay, to be looked up (never sent) once the phone is back.
     */
    private fun disabled() {
        if (_state.value.disabled) return
        Log.i(TAG, "whatsapp: this phone is disabled")
        generation++
        session++
        posting.clear()
        catchUpAgain = false
        searchJob?.cancel()
        lookupJob?.cancel()
        linkRun++
        linkJob?.cancel()
        linkJob = null
        dropHistory()
        typingSentAt.clear()
        _state.update { s ->
            s.copy(
                status = null,
                disabled = true,
                manage = WhatsAppManage(),
                checking = emptySet(),
                // What was out has no answer now: it may have arrived.
                pending = s.pending.map { if (it.state == WhatsAppPending.State.SENDING || it.state == WhatsAppPending.State.CHECKING) it.copy(state = WhatsAppPending.State.UNSURE) else it },
            )
        }
        saveOutbox()
        notifier.cancelAll()
    }

    private fun dropOtherAccounts(current: String?) {
        val keep = _state.value.pending.filter { it.epoch != null && it.epoch == current }
        if (keep.size == _state.value.pending.size) return
        _state.update { it.copy(pending = keep) }
        saveOutbox()
    }

    /** The phone was disabled in Link (its `device` event): as a `403 device_disabled` answer. */
    fun onDeviceDisabled() = disabled()

    /** Sign-out, a revoked phone or another server: every bit of WhatsApp on this phone goes. */
    fun clear() {
        generation++
        session++
        linkRun++
        catchUpJob?.cancel()
        searchJob?.cancel()
        linkJob?.cancel()
        lookupJob?.cancel()
        cursor = null
        chatsBefore = null
        epoch = null
        posting.clear()
        readThrough.clear()
        typingSentAt.clear()
        visibleChat = null
        runCatching { outbox.clear() }
        drafts.clear()
        pendingPhotos.clear()
        suggestJob?.cancel()
        suggestFor = null
        suggestAsked = null
        suggestOut = false
        notifier.cancelAll()
        // The next enrollment asks for WhatsApp alerts only after its own server's status.
        seen.seen = false
        // Reply suggestions were turned on for this sign-in's server: another one asks again.
        if (_state.value.suggestOn) saveSuggest(false)
        _state.value = WhatsAppUiState(notify = _state.value.notify, draftsChanged = _state.value.draftsChanged + 1)
    }

    private fun toKey(to: String) = TO_PREFIX + to

    companion object {
        private const val TAG = "LinkWhatsApp"
        const val TO_PREFIX = "to:"
        const val CHAT_PAGE = 50
        const val MESSAGE_PAGE = 50
        const val CHANGES_PAGE = 200
        private const val MAX_CHANGE_ROUNDS = 50
        private const val SEARCH_PAUSE_MS = 300L
        private const val LINK_POLL_MS = 3_000L
        private const val MAX_CODES = 6
        private val TYPING_EVERY: Duration = Duration.ofSeconds(5)
        private val TYPING_LASTS: Duration = Duration.ofSeconds(15)
        const val OFFLINE_NOTE = "Can't reach the Link server. Try again in a moment."

        /** A photo send whose picture left memory before its request went: nothing was sent. */
        const val PHOTO_GONE = "The photo is no longer on this phone"

        /** An older Link server without POST /v1/whatsapp/photos. */
        const val NO_PHOTOS = "This Link server can't send photos yet"

        /** Received photos held in memory at most (bytes of JPEG). */
        const val PHOTO_MEMORY = 48L * 1024 * 1024
        const val PENDING_PREFIX = "pending:"
        const val CANT_TELL = "Link can't tell any more. Look on your primary phone."

        /** After `410 whatsapp_resync_required`: Link holds no record of the send any more. */
        const val LOST = "Link can't check it any more. Check your primary phone."

        /** A setting or an unlink whose answer was lost: it may have been made. */
        const val MAYBE_CHANGED = "The Link server didn't answer, so this may have changed. Link is checking."
        private val SETTLED_NOTES = setOf(CANT_TELL, LOST)
        private const val DEVICE_DISABLED = "device_disabled"
        private const val RESYNC = "whatsapp_resync_required"

        /** The draft key of a first message to [to]. */
        fun draftKeyFor(to: String) = TO_PREFIX + to

        fun mergeChats(held: Map<String, WhatsAppChat>, incoming: List<WhatsAppChat>): Map<String, WhatsAppChat> {
            if (incoming.isEmpty()) return held
            val out = HashMap(held)
            for (c in incoming) {
                if (!WhatsAppRules.isChatId(c.chatId)) continue
                val cur = out[c.chatId]
                if (cur == null || c.version >= cur.version) out[c.chatId] = c
            }
            return out
        }

        fun mergeMessages(held: Map<String, WhatsAppMessage>, incoming: List<WhatsAppMessage>): Map<String, WhatsAppMessage> {
            if (incoming.isEmpty()) return held
            val out = HashMap(held)
            for (m in incoming) {
                if (!WhatsAppRules.isMessageId(m.messageId)) continue
                val cur = out[m.messageId]
                if (cur == null || m.version >= cur.version) out[m.messageId] = m
            }
            return out
        }
    }
}
