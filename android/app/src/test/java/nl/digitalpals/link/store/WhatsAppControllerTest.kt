package nl.digitalpals.link.store

import java.io.IOException
import java.time.Duration
import java.time.Instant
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.SendWhatsAppPhotoRequest
import nl.digitalpals.link.api.SendWhatsAppRequest
import nl.digitalpals.link.api.WhatsAppAccount
import nl.digitalpals.link.api.WhatsAppChanges
import nl.digitalpals.link.api.WhatsAppChat
import nl.digitalpals.link.api.WhatsAppChatsResponse
import nl.digitalpals.link.api.WhatsAppEvent
import nl.digitalpals.link.api.WhatsAppLinkCode
import nl.digitalpals.link.api.WhatsAppLookupResponse
import nl.digitalpals.link.api.WhatsAppMessage
import nl.digitalpals.link.api.WhatsAppMessagesResponse
import nl.digitalpals.link.api.WhatsAppPhoto
import nl.digitalpals.link.api.WhatsAppSearchHit
import nl.digitalpals.link.api.WhatsAppSearchResponse
import nl.digitalpals.link.api.WhatsAppSettingsPatch
import nl.digitalpals.link.api.WhatsAppStatus
import nl.digitalpals.link.api.WhatsAppSuggestions
import nl.digitalpals.link.api.WhatsAppTypingEvent
import nl.digitalpals.link.api.WhatsAppUnlinkResponse
import nl.digitalpals.link.domain.WhatsAppAttachment
import nl.digitalpals.link.domain.WhatsAppPending
import nl.digitalpals.link.domain.WhatsAppPhotoLoad
import nl.digitalpals.link.domain.WhatsAppPhotoRules
import nl.digitalpals.link.domain.WhatsAppPush
import nl.digitalpals.link.domain.WhatsAppView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WhatsApp on this phone (contract 4.20) against a fake server: catch-up, events and pushes,
 * sends with one durable key and no automatic resend, the uncertain-send lookup and its fence,
 * and what goes when the account, the server or the phone's sign-in changes. Time is virtual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WhatsAppControllerTest {
    private val anna = "wc_" + "1".padStart(32, '0')
    private val texel = "wc_" + "2".padStart(32, '0')
    private val annaPhone = "+31612345678"
    private val now = Instant.parse("2026-12-10T08:45:00Z")
    private val linkedAt = "2026-11-02T10:15:00Z"

    private fun account(at: String = linkedAt) = WhatsAppAccount("+31*******78", at, "Link server")

    private fun status(state: String = "connected", at: String? = linkedAt, unread: Int = 1) =
        WhatsAppStatus(state = state, readReceipts = true, account = at?.let(::account), unreadChats = if (unread > 0) 1 else 0, unreadMessages = unread)

    private var n = 0
    private fun msg(chat: String = anna, text: String = "Hi", out: Boolean = false, status: String = if (out) "sent" else "received", version: Long = 1, id: String = "wm_" + (++n).toString(16).padStart(32, '0')) =
        WhatsAppMessage(
            messageId = id,
            chatId = chat,
            version = version,
            direction = if (out) "outbound" else "inbound",
            kind = "text",
            text = text,
            status = status,
            origin = if (out) "link" else null,
            createdAt = "2026-12-10T08:4${n % 10}:00Z",
        )

    private fun chat(id: String = anna, unread: Int = 1, muted: Boolean = false, last: WhatsAppMessage? = msg(id), kind: String = "direct", version: Long = 1) =
        WhatsAppChat(
            chatId = id,
            version = version,
            kind = kind,
            name = if (kind == "group") "Texel weekend" else "Anna",
            phone = if (kind == "group") null else annaPhone,
            unread = unread,
            muted = muted,
            canSend = true,
            lastActivityAt = last?.createdAt ?: "2026-12-10T08:00:00Z",
            lastMessage = last,
        )

    private fun api(code: Int, error: String, retryAfter: Int? = null) = ApiException(code, error, retryAfterS = retryAfter)

    class FakeBackend : WhatsAppBackend {
        override val deviceId = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"
        val log = mutableListOf<String>()
        val sendKeys = mutableListOf<String>()
        var statusAnswer: suspend () -> WhatsAppStatus = { throw IOException("offline") }
        var chatsAnswer: suspend (String?) -> WhatsAppChatsResponse = { WhatsAppChatsResponse(cursor = "c0") }
        var changesAnswer: suspend (String) -> WhatsAppChanges = { WhatsAppChanges(cursor = it, more = false) }
        var messagesAnswer: suspend (String, String?) -> WhatsAppMessagesResponse = { _, _ -> throw IOException("offline") }
        var sendAnswer: suspend (SendWhatsAppRequest, String) -> WhatsAppMessage = { _, _ -> throw IOException("offline") }
        var sendLookupAnswer: suspend (String) -> WhatsAppMessage = { throw IOException("offline") }
        var readAnswer: suspend (String, String) -> WhatsAppChat = { _, _ -> throw IOException("offline") }
        var linkAnswer: suspend () -> WhatsAppLinkCode = { throw IOException("offline") }
        var unlinkAnswer: suspend () -> WhatsAppUnlinkResponse = { throw IOException("offline") }
        var settingsAnswer: suspend (WhatsAppSettingsPatch) -> WhatsAppStatus = { throw IOException("offline") }
        var searchAnswer: suspend (String) -> WhatsAppSearchResponse = { WhatsAppSearchResponse() }
        var lookupAnswer: suspend (String) -> WhatsAppLookupResponse = { WhatsAppLookupResponse(onWhatsapp = false) }
        var sendPhotoAnswer: suspend (SendWhatsAppPhotoRequest, String) -> WhatsAppMessage = { _, _ -> throw IOException("offline") }
        var photoAnswer: suspend (String) -> WhatsAppPhoto = { throw IOException("offline") }
        var suggestionsAnswer: suspend (String, String) -> WhatsAppSuggestions = { _, _ -> WhatsAppSuggestions() }
        val photoRequests = mutableListOf<SendWhatsAppPhotoRequest>()

        override suspend fun status(): WhatsAppStatus { log += "GET status"; return statusAnswer() }
        override suspend fun settings(patch: WhatsAppSettingsPatch): WhatsAppStatus { log += "PATCH settings"; return settingsAnswer(patch) }
        override suspend fun link(): WhatsAppLinkCode { log += "POST link"; return linkAnswer() }
        override suspend fun unlink(): WhatsAppUnlinkResponse { log += "POST unlink"; return unlinkAnswer() }
        override suspend fun chats(limit: Int, before: String?): WhatsAppChatsResponse { log += "GET chats before=$before"; return chatsAnswer(before) }
        override suspend fun messages(chatId: String, limit: Int, before: String?): WhatsAppMessagesResponse { log += "GET messages $chatId before=$before"; return messagesAnswer(chatId, before) }
        var lastReadSeq: Long? = null
        override suspend fun read(chatId: String, through: String, throughSeq: Long?): WhatsAppChat {
            log += "POST read $chatId $through"
            lastReadSeq = throughSeq
            return readAnswer(chatId, through)
        }
        override suspend fun typing(chatId: String, state: String) { log += "PUT typing $state" }
        override suspend fun send(request: SendWhatsAppRequest, idempotencyKey: String): WhatsAppMessage {
            log += "POST send"
            sendKeys += idempotencyKey
            return sendAnswer(request, idempotencyKey)
        }
        override suspend fun message(messageId: String): WhatsAppMessage { log += "GET message"; throw IOException("offline") }
        override suspend fun sendLookup(idempotencyKey: String): WhatsAppMessage { log += "GET sends $idempotencyKey"; return sendLookupAnswer(idempotencyKey) }
        override suspend fun search(query: String, before: String?): WhatsAppSearchResponse { log += "POST search"; return searchAnswer(query) }
        override suspend fun lookup(to: String): WhatsAppLookupResponse { log += "POST lookup"; return lookupAnswer(to) }
        override suspend fun changes(since: String, limit: Int): WhatsAppChanges { log += "GET changes since=$since"; return changesAnswer(since) }

        override suspend fun sendPhoto(request: SendWhatsAppPhotoRequest, idempotencyKey: String): WhatsAppMessage {
            log += "POST photo"
            sendKeys += idempotencyKey
            photoRequests += request
            return sendPhotoAnswer(request, idempotencyKey)
        }
        override suspend fun photo(messageId: String): WhatsAppPhoto { log += "GET photo $messageId"; return photoAnswer(messageId) }
        override suspend fun suggestions(chatId: String, messageId: String): WhatsAppSuggestions {
            log += "POST suggestions $chatId $messageId"
            return suggestionsAnswer(chatId, messageId)
        }

        fun posts() = log.count { it == "POST send" }
    }

    class FakeNotifier : WhatsAppNotifier {
        val shown = mutableListOf<String>()
        override fun show(chatId: String, title: String, count: Int) { shown += "show $chatId $title $count" }
        override fun showUnknown() { shown += "unknown" }
        override fun cancel(chatId: String) { shown += "cancel $chatId" }
        override fun cancelAll() { shown += "cancelAll" }
    }

    /** An outbox that can refuse to keep anything (a full disk, a lost Keystore key). */
    class Outbox(var failing: Boolean = false, start: List<WhatsAppPending> = emptyList(), var locked: Boolean = false) : WhatsAppOutbox {
        var held: List<WhatsAppPending> = start
        override var needsReload = false
        override var damaged = false
        override fun setAside() {
            check(damaged)
            locked = false
            damaged = false
            held = emptyList()
        }
        override fun load(): List<WhatsAppPending> {
            needsReload = locked
            return if (locked) emptyList() else held
        }
        override fun save(records: List<WhatsAppPending>) {
            check(!needsReload)
            if (failing) throw IOException("disk full")
            held = records
        }
        override fun clear() {
            held = emptyList()
            needsReload = false
        }
    }

    private inner class Rig(scope: TestScope, val outbox: Outbox = Outbox(), val seen: WhatsAppSeen = WhatsAppSeen.Memory(), suggest: Boolean = false, renew: Boolean = false) {
        val suggestSaved = mutableListOf<Boolean>()
        val backend = FakeBackend()
        val notifier = FakeNotifier()
        var unauthorized = 0
        var supportChanges = 0
        var keys = 0
        var clock = now
        val c = WhatsAppController(
            scope = scope,
            backend = { backend },
            outbox = outbox,
            notifier = notifier,
            onUnauthorized = { unauthorized++ },
            onSupportChanged = { supportChanges++ },
            seen = seen,
            suggestAtStart = suggest,
            saveSuggest = { suggestSaved += it },
            suggestRenewAtStart = renew,
            now = { clock },
            newKey = { "aaaaaaaa-0000-4000-8000-%012d".format(++keys) },
        )
        val s get() = c.state.value

        /** A connected server holding Anna's chat (and the group). */
        fun connected(chats: List<WhatsAppChat> = listOf(chat(), chat(texel, unread = 0, kind = "group")), st: WhatsAppStatus = status()) {
            backend.statusAnswer = { st }
            backend.chatsAnswer = { WhatsAppChatsResponse(chats = chats, cursor = "c0") }
        }
    }

    // ---- keeping up ----

    @Test
    fun catchUpReadsTheStatusThenTheChatsThenEveryChangePage() = runTest {
        val r = Rig(this)
        r.connected()
        r.backend.changesAnswer = { since -> if (since == "c0") WhatsAppChanges(messages = listOf(msg(text = "newer")), cursor = "c1", more = true) else WhatsAppChanges(cursor = "c2", more = false) }
        r.c.refresh()
        runCurrent()
        assertEquals(listOf("GET status", "GET chats before=null", "GET changes since=c0", "GET changes since=c1"), r.backend.log)
        assertEquals(WhatsAppSupport.PRESENT, r.s.support)
        assertEquals(setOf(anna, texel), r.s.chats.keys)
        assertTrue(r.s.chatsLoaded)
        assertFalse(r.s.refreshing)
        assertEquals(1, r.supportChanges)
        assertEquals(true, r.c.alertsWanted())

        // The next catch-up starts at the saved cursor, without the chat list.
        r.backend.log.clear()
        r.c.refresh()
        runCurrent()
        assertEquals(listOf("GET status", "GET changes since=c2"), r.backend.log)
    }

    @Test
    fun aFloodOfHintsCostsTwoCatchUps() = runTest {
        val r = Rig(this)
        r.connected()
        val gate = CompletableDeferred<Unit>()
        r.backend.statusAnswer = { gate.await(); status() }
        r.c.refresh()
        runCurrent()
        repeat(100) { r.c.onEvent(WhatsAppEvent(kind = "message", chatId = anna)) }
        repeat(20) { r.c.onStreamHello() }
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, r.backend.log.count { it == "GET status" })
    }

    @Test
    fun anOlderServerHidesWhatsAppAndLeavesItOutOfThePushRegistration() = runTest {
        val r = Rig(this)
        r.backend.statusAnswer = { throw api(404, "not_found") }
        r.c.refresh()
        runCurrent()
        assertEquals(WhatsAppSupport.ABSENT, r.s.support)
        assertFalse(r.s.shown)
        assertFalse(r.c.alertsWanted())
        assertEquals(listOf("GET status"), r.backend.log)
        // A push for it is ignored.
        r.c.onPush(WhatsAppPush(anna, now.epochSecond + 600, 1))
        runCurrent()
        assertEquals(listOf("GET status"), r.backend.log)
        assertTrue(r.notifier.shown.isEmpty())
    }

    @Test
    fun alertsKeepTheServersLastAnswerUntilThisStartsStatusAnswers() = runTest {
        // An earlier start's status answered 200.
        val seen = WhatsAppSeen.Memory(seen = true)
        val r = Rig(this, seen = seen)
        assertTrue("a cold start keeps them", r.c.alertsWanted())
        // No answer (offline, a timeout): still unknown, still kept.
        r.c.refresh()
        runCurrent()
        assertEquals(WhatsAppSupport.UNKNOWN, r.s.support)
        assertTrue(r.c.alertsWanted())
        // This phone's switch counts at once.
        r.c.setNotify(false)
        assertFalse(r.c.alertsWanted())
        r.c.setNotify(true)
        // A 404: gone now and at the next start.
        r.backend.statusAnswer = { throw api(404, "not_found") }
        r.c.refresh()
        runCurrent()
        assertFalse(r.c.alertsWanted())
        assertFalse(seen.seen)
        val next = Rig(this, seen = seen)
        assertFalse(next.c.alertsWanted())
        next.connected()
        next.c.refresh()
        runCurrent()
        assertTrue(next.c.alertsWanted())
        assertTrue(seen.seen)
        // Refused by the server: left out for the rest of this start, though the status still answers.
        next.c.alertsRefused()
        assertFalse(next.c.alertsWanted())
        next.c.refresh()
        runCurrent()
        assertFalse(next.c.alertsWanted())
        // Signed out: the next enrollment waits for its own status.
        seen.seen = true
        next.c.clear()
        assertFalse(seen.seen)
        assertFalse(next.c.alertsWanted())
    }

    @Test
    fun pauseAndReadReceiptsAreOnlyForALinkedWhatsApp() = runTest {
        val r = Rig(this)
        r.backend.settingsAnswer = { status("paused") }
        // WhatsApp removed Link (`logged_out`), not linked, linking, another account, not available:
        // nothing to pause, and nothing goes to the server.
        for (state in listOf("logged_out", "unlinked", "linking", "account_mismatch", "unavailable")) {
            r.connected(chats = emptyList(), st = status(state, at = null, unread = 0))
            r.c.refresh()
            runCurrent()
            r.backend.log.clear()
            r.c.setPaused(true)
            r.c.setReadReceipts(false)
            runCurrent()
            assertEquals(state, emptyList<String>(), r.backend.log)
            assertFalse(state, r.s.manage.busy)
        }
        // A phone paused in Link: none either.
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.onDeviceDisabled()
        r.backend.log.clear()
        r.c.setPaused(true)
        runCurrent()
        assertEquals(emptyList<String>(), r.backend.log)
        // Linked (disconnected included): it goes.
        val linked = Rig(this)
        linked.backend.settingsAnswer = { status("paused") }
        linked.connected(st = status("disconnected"))
        linked.c.refresh()
        runCurrent()
        linked.backend.log.clear()
        linked.c.setPaused(true)
        runCurrent()
        assertEquals("PATCH settings", linked.backend.log.first())
    }

    @Test
    fun aGoneCursorStartsOverOnce() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.log.clear()
        var gone = 0
        r.backend.changesAnswer = { since ->
            if (since == "c0" && gone++ == 0) throw api(410, "whatsapp_resync_required") else WhatsAppChanges(cursor = "c9", more = false)
        }
        r.c.refresh()
        runCurrent()
        assertEquals(listOf("GET status", "GET changes since=c0", "GET chats before=null", "GET changes since=c0"), r.backend.log)
        assertEquals(setOf(anna, texel), r.s.chats.keys)
    }

    @Test
    fun aNewerCopyWinsAndRemovedChatsLeave() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        // An older copy of Anna's chat (a late page) never replaces the newer one held.
        r.backend.changesAnswer = { WhatsAppChanges(chats = listOf(chat(unread = 5, version = 0), chat(texel, kind = "group", unread = 2, version = 5)), cursor = "c3", more = false) }
        r.c.refresh()
        runCurrent()
        assertEquals(1, r.s.chats.getValue(anna).unread)
        assertEquals(2, r.s.chats.getValue(texel).unread)

        r.backend.changesAnswer = { WhatsAppChanges(cursor = it, more = false) }
        r.c.onEvent(WhatsAppEvent(kind = "removed", removedChatIds = listOf(anna)))
        runCurrent()
        assertEquals(setOf(texel), r.s.chats.keys)
        assertTrue("its notification goes with it", "cancel $anna" in r.notifier.shown)
    }

    @Test
    fun typingEndsAtItsExpiry() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.onEvent(WhatsAppEvent(kind = "typing", typing = WhatsAppTypingEvent(texel, "typing", "Noor", now.plusSeconds(5).toString())))
        assertNotNull(r.s.typing[texel])
        advanceTimeBy(5_100)
        runCurrent()
        assertNull(r.s.typing[texel])
        // Expired already, or a state Link doesn't know: nothing shows.
        r.c.onEvent(WhatsAppEvent(kind = "typing", typing = WhatsAppTypingEvent(texel, "typing", "Noor", now.minusSeconds(1).toString())))
        r.c.onEvent(WhatsAppEvent(kind = "typing", typing = WhatsAppTypingEvent(texel, "waving", "Noor", now.plusSeconds(9).toString())))
        assertNull(r.s.typing[texel])
    }

    // ---- pushes ----

    @Test
    fun aPushReadsTheChangesThenNotifiesWithTheChatsNameOnly() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.onPush(WhatsAppPush(anna, now.epochSecond + 600, 1))
        runCurrent()
        assertEquals(listOf("show $anna Anna 1"), r.notifier.shown)
    }

    @Test
    fun noNotificationForAnOpenChatAMutedOneAnExpiredPushOrWithNotificationsOff() = runTest {
        val r = Rig(this)
        r.connected(listOf(chat(), chat(texel, unread = 3, muted = true, kind = "group")))
        r.c.setForeground(true)
        r.c.setVisibleChat(anna)
        runCurrent()
        r.notifier.shown.clear()
        r.c.onPush(WhatsAppPush(anna, now.epochSecond + 600, 1))
        r.c.onPush(WhatsAppPush(texel, now.epochSecond + 600, 2))
        r.c.onPush(WhatsAppPush(anna, now.epochSecond - 1, 3))
        runCurrent()
        assertTrue(r.notifier.shown.toString(), r.notifier.shown.none { it.startsWith("show") })

        r.c.setVisibleChat(null)
        r.c.setNotify(false)
        r.c.onPush(WhatsAppPush(anna, now.epochSecond + 600, 4))
        runCurrent()
        assertTrue(r.notifier.shown.none { it.startsWith("show") })
    }

    @Test
    fun aPushThatCantBeReadStillSaysSomethingArrived() = runTest {
        val r = Rig(this)
        r.c.onPush(WhatsAppPush(anna, now.epochSecond + 600, 1))
        runCurrent()
        assertTrue(r.s.offline)
        assertEquals(listOf("unknown"), r.notifier.shown)
    }

    // ---- reading ----

    @Test
    fun equalTimesReadThroughTheLaterArrivalEvenWhenItsIdSortsFirst() = runTest {
        val r = Rig(this)
        val first = msg().copy(messageId = "wm_" + "f".repeat(32), createdSeq = 10, version = 14)
        val last = first.copy(messageId = "wm_" + "0".repeat(32), createdSeq = 11, version = 11)
        r.connected(listOf(chat(last = first)))
        r.backend.messagesAnswer = { _, _ -> WhatsAppMessagesResponse(chat(last = first), listOf(first, last), null, "c0") }
        r.backend.readAnswer = { _, _ -> chat(last = last, unread = 0, version = 2) }
        r.c.refresh()
        runCurrent()
        r.c.setVisibleChat(anna)
        runCurrent()
        r.c.setForeground(true)
        r.c.setVisibleChat(anna)
        runCurrent()
        assertEquals(11L, r.backend.lastReadSeq)
        assertEquals(listOf("POST read $anna ${last.messageId}"), r.backend.log.filter { it.startsWith("POST read") })
    }

    @Test
    fun aReadResponsePreviewWaitsForTheMessageInTheThread() = runTest {
        val r = Rig(this)
        val first = msg().copy(createdSeq = 10)
        val last = msg().copy(createdSeq = 11)
        r.connected(listOf(chat(last = first)))
        r.backend.messagesAnswer = { _, _ -> WhatsAppMessagesResponse(chat(last = first), listOf(first), null, "c0") }
        r.backend.readAnswer = { _, _ -> chat(last = last, unread = 1, version = 2) }
        r.c.refresh()
        runCurrent()
        r.c.setForeground(true)
        r.c.setVisibleChat(anna)
        runCurrent()
        assertEquals(last, r.s.chats.getValue(anna).lastMessage)
        r.c.markRead(anna)
        runCurrent()
        assertEquals(10L, r.backend.lastReadSeq)
        r.backend.readAnswer = { _, _ -> chat(last = last, unread = 0, version = 3) }
        r.backend.changesAnswer = { WhatsAppChanges(messages = listOf(last), cursor = "c1", more = false) }
        r.c.refresh()
        runCurrent()
        assertEquals(11L, r.backend.lastReadSeq)
        assertEquals(2, r.backend.log.count { it.startsWith("POST read") })
        assertEquals(0, r.s.chats.getValue(anna).unread)
    }

    @Test
    fun aChatIsMarkedReadOnlyWhileItShowsOnScreenAndOncePerMessage() = runTest {
        val r = Rig(this)
        val last = msg(text = "I'm by the canal entrance")
        r.connected(listOf(chat(last = last)))
        r.backend.messagesAnswer = { id, _ -> WhatsAppMessagesResponse(chat(last = last), listOf(last), null, "c0") }
        r.backend.readAnswer = { _, _ -> chat(last = last, unread = 0, version = 2) }
        r.c.refresh()
        runCurrent()
        // In the background: read, not marked.
        r.c.setVisibleChat(anna)
        runCurrent()
        assertTrue(r.backend.log.none { it.startsWith("POST read") })
        r.c.setForeground(true)
        r.c.setVisibleChat(anna)
        runCurrent()
        assertEquals(1, r.backend.log.count { it == "POST read $anna ${last.messageId}" })
        assertEquals(0, r.s.chats.getValue(anna).unread)
    }

    @Test
    fun fetchesHistoryAfterLocalPagesAndAllowsRetryAfterAnEmptyReply() = runTest {
        val r = Rig(this)
        val old = msg(text = "Older")
        val last = msg()
        val chat = chat(last = last, unread = 0)
        r.connected(listOf(chat))
        r.c.refresh()
        runCurrent()
        var tries = 0
        r.backend.messagesAnswer = { _, before ->
            when (before) {
                null -> WhatsAppMessagesResponse(chat, listOf(last), "local", "c0")
                "local" -> WhatsAppMessagesResponse(chat, listOf(last), cursor = "c1", historyBefore = "fold")
                "fold" -> WhatsAppMessagesResponse(chat, if (++tries == 1) emptyList() else listOf(old, last), cursor = "c2")
                else -> error("unexpected boundary")
            }
        }
        r.c.setVisibleChat(anna)
        runCurrent()
        repeat(2) {
            r.c.loadMessages(anna, older = true)
            runCurrent()
        }
        assertEquals(1, tries)
        assertTrue(r.s.threads.getValue(anna).retryOlder)
        r.c.loadMessages(anna, older = true)
        runCurrent()
        val thread = r.s.threads.getValue(anna)
        assertTrue(thread.complete)
        assertFalse(thread.retryOlder)
        assertEquals(setOf(old.messageId, last.messageId), thread.messages.keys)
        assertTrue(r.backend.log.none { it.startsWith("POST read") })
    }

    @Test
    fun aLateHistoryPageRespectsDeletionsAndLiveArrivals() = runTest {
        val r = Rig(this)
        val old = msg()
        val last = msg()
        val live = msg()
        val chat = chat(last = last, unread = 0)
        val gate = CompletableDeferred<Unit>()
        r.connected(listOf(chat))
        r.c.refresh()
        runCurrent()
        r.backend.messagesAnswer = { _, before ->
            if (before == null) WhatsAppMessagesResponse(chat, listOf(last), cursor = "c0", historyBefore = "fold")
            else {
                gate.await()
                WhatsAppMessagesResponse(chat, listOf(old), cursor = "c1")
            }
        }
        r.c.setVisibleChat(anna)
        runCurrent()
        r.c.loadMessages(anna, older = true)
        runCurrent()
        r.backend.changesAnswer = { WhatsAppChanges(messages = listOf(live), removedMessageIds = listOf(old.messageId), cursor = "c2", more = false) }
        r.c.refresh()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf(last.messageId, live.messageId), r.s.threads.getValue(anna).messages.keys)
    }

    @Test
    fun aSlowPageForAClearedPhoneIsDropped() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.messagesAnswer = { _, _ -> gate.await(); WhatsAppMessagesResponse(chat(), listOf(msg(text = "late")), null, "c0") }
        r.c.loadMessages(anna, older = false)
        runCurrent()
        r.c.clear()
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.s.threads.isEmpty())
        assertTrue(r.s.chats.isEmpty())
    }

    // ---- sending ----

    @Test
    fun onlyAConnectedLinkSends() = runTest {
        for (state in listOf("paused", "connecting", "disconnected", "blocked", "unavailable", "unlinked")) {
            val r = Rig(this)
            r.connected(st = status(state))
            r.c.refresh()
            runCurrent()
            assertNull(state, r.c.send(anna, null, "Hello"))
            assertEquals(state, 0, r.backend.posts())
            assertTrue(r.outbox.held.isEmpty())
        }
    }

    @Test
    fun aSendKeepsItsKeyOnDiskBeforeItGoesAndSettlesOnTheAnswer() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.setDraft(anna, "On my way")
        var keptBeforePost: List<WhatsAppPending>? = null
        r.backend.sendAnswer = { req, key ->
            keptBeforePost = r.outbox.held
            msg(text = req.text, out = true, status = "acknowledged")
        }
        val key = r.c.send(anna, null, "On my way")
        assertEquals("aaaaaaaa-0000-4000-8000-000000000001", key)
        assertEquals("", r.c.draft(anna))
        runCurrent()
        assertEquals(listOf(key), keptBeforePost?.map { it.key })
        assertEquals("On my way", keptBeforePost?.single()?.text)
        assertEquals(linkedAt, keptBeforePost?.single()?.epoch)
        assertTrue("settled: nothing pending", r.s.pending.isEmpty())
        assertTrue(r.outbox.held.isEmpty())
        assertEquals(listOf(key), r.backend.sendKeys)
    }

    @Test
    fun nothingIsSentWhenTheKeyCantBeKept() = runTest {
        val r = Rig(this, Outbox())
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.setDraft(anna, "Hello")
        r.outbox.failing = true
        assertNull(r.c.send(anna, null, "Hello"))
        runCurrent()
        assertEquals(0, r.backend.posts())
        assertEquals("the draft stays", "Hello", r.c.draft(anna))
        assertTrue(r.s.pending.isEmpty())
    }

    @Test
    fun recoveryEnablesANewSendButDoesNotPostAnythingByItself() = runTest {
        val r = Rig(this, Outbox(locked = true).apply { damaged = true })
        r.connected()
        r.c.refresh()
        runCurrent()
        assertTrue(r.s.outboxDamaged)
        assertNull(r.c.send(anna, null, "Hello"))
        r.c.recoverOutbox()
        runCurrent()
        assertFalse(r.s.outboxDamaged)
        assertEquals(0, r.backend.posts())
        assertNotNull(r.c.send(anna, null, "Hello"))
        runCurrent()
        assertEquals(1, r.backend.posts())
    }

    @Test
    fun aLockedOutboxBlocksSendingUntilStatusCanRecoverOnlyThisAccountsKeys() = runTest {
        val key = "dddddddd-0000-4000-8000-000000000001"
        val first = WhatsAppPending(key, anna, null, "First", now.minusSeconds(30), WhatsAppPending.State.SENDING, epoch = linkedAt)
        val old = first.copy(key = "eeeeeeee-0000-4000-8000-000000000002", epoch = "2026-09-10T00:00:00Z")
        val r = Rig(this, Outbox(start = listOf(first, old), locked = true))
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.setDraft(anna, "Second")
        assertNull(r.c.send(anna, null, "Second"))
        runCurrent()
        assertEquals("Second", r.c.draft(anna))
        assertEquals(listOf(first, old), r.outbox.held)
        assertTrue(r.s.pending.isEmpty())
        r.outbox.locked = false
        r.backend.sendLookupAnswer = { throw IOException("no answer") }
        r.c.setForeground(true)
        runCurrent()
        assertEquals(listOf("GET sends $key"), r.backend.log.filter { it.startsWith("GET sends") })
        assertEquals(0, r.backend.posts())
        assertEquals(first.copy(state = WhatsAppPending.State.UNSURE), r.s.pending.single())
        assertEquals(r.s.pending, r.outbox.held)
        assertEquals("Second", r.c.draft(anna))
    }

    @Test
    fun noAnswerIsUnsureAndIsLookedUpNeverSentAgain() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw IOException("connection reset") }
        val key = r.c.send(anna, null, "Can you order me a tea?")!!
        runCurrent()
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertTrue(r.s.offline)

        // Back online: foreground, a stream (re)connect and a push only look it up.
        r.backend.sendLookupAnswer = { throw IOException("still offline") }
        r.c.setForeground(true)
        runCurrent()
        r.c.onStreamHello()
        runCurrent()
        r.c.checkSend(key)
        runCurrent()
        assertEquals("one POST, ever", 1, r.backend.posts())
        assertTrue(r.backend.log.count { it == "GET sends $key" } >= 2)
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)

        // The lookup finds it: it arrived.
        val arrived = msg(text = "Can you order me a tea?", out = true, status = "delivered")
        r.backend.sendLookupAnswer = { arrived }
        r.c.checkSend(key)
        runCurrent()
        assertTrue(r.s.pending.isEmpty())
        assertTrue(r.outbox.held.isEmpty())
        assertEquals(1, r.backend.posts())
    }

    @Test
    fun aServerErrorOrTimeoutIsUnsureOnlyA4xxIsNotSent() = runTest {
        for ((err, want) in listOf(
            api(503, "whatsapp_unavailable") to WhatsAppPending.State.UNSURE,
            api(500, "internal") to WhatsAppPending.State.UNSURE,
            api(408, "timeout") to WhatsAppPending.State.UNSURE,
            api(410, "http_410") to WhatsAppPending.State.UNSURE,
            api(307, "http_307") to WhatsAppPending.State.UNSURE,
            api(409, "whatsapp_paused") to WhatsAppPending.State.NOT_SENT,
            api(429, "rate_limited", retryAfter = 30) to WhatsAppPending.State.NOT_SENT,
        )) {
            val r = Rig(this)
            r.connected()
            r.c.refresh()
            runCurrent()
            r.backend.sendAnswer = { _, _ -> throw err }
            r.c.send(anna, null, "Hi")
            runCurrent()
            val p = r.s.pending.single()
            assertEquals("${err.httpStatus}", want, p.state)
            if (want == WhatsAppPending.State.NOT_SENT) assertNotNull(p.reason) else assertNull(p.reason)
            assertEquals(1, r.backend.posts())
        }
    }

    @Test
    fun aPinChangeDuringASendIsUnsureNotFailed() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw SSLPeerUnverifiedException("pin") }
        r.c.send(anna, null, "Hi")
        runCurrent()
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(1, r.backend.posts())
    }

    @Test
    fun aSignOutDuringASendDropsItsAnswer() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.sendAnswer = { req, _ -> gate.await(); msg(text = req.text, out = true) }
        r.c.send(anna, null, "Hi")
        runCurrent()
        r.c.clear()
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.s.pending.isEmpty())
        assertTrue(r.s.threads.isEmpty())
        assertTrue(r.outbox.held.isEmpty())
    }

    @Test
    fun aSendCommittedJustBeforeWhatsAppDisconnectsStaysSent() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { req, _ -> msg(text = req.text, out = true, status = "queued") }
        r.c.send(anna, null, "Hi")
        r.backend.statusAnswer = { status("disconnected") }
        runCurrent()
        assertTrue(r.s.pending.isEmpty())
        assertEquals("disconnected", r.s.status?.state)
        assertNull(r.c.send(anna, null, "And another"))
        assertEquals(1, r.backend.posts())
    }

    // ---- the lookup's fence ----

    @Test
    fun a404ProvesNothingWasSentOnlyForTheSameAccountWithinSixDays() = runTest {
        val key = "aaaaaaaa-0000-4000-8000-00000000abcd"
        fun pending(at: Instant, epoch: String?) = WhatsAppPending(key, anna, null, "Hi", at, WhatsAppPending.State.UNSURE, epoch = epoch)

        // Same account, just inside the safety margin: Link never got it.
        val cutoff = now.minus(Duration.ofDays(6))
        var r = Rig(this, Outbox(start = listOf(pending(cutoff.plusSeconds(1), linkedAt))))
        r.connected()
        r.backend.sendLookupAnswer = { throw api(404, "not_found") }
        r.c.refresh()
        runCurrent()
        assertEquals(WhatsAppPending.State.NOT_SENT, r.s.pending.single().state)
        assertEquals(WhatsAppView.errorText("whatsapp_send_abandoned"), r.s.pending.single().reason)
        assertEquals(0, r.backend.posts())

        // Leave the last day of the server's 7 days for clock differences.
        r = Rig(this, Outbox(start = listOf(pending(cutoff, linkedAt))))
        r.connected()
        r.backend.sendLookupAnswer = { throw api(404, "not_found") }
        r.c.refresh()
        runCurrent()
        r.c.checkSend(key)
        runCurrent()
        assertTrue(r.backend.log.none { it.startsWith("GET sends") })
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        r.c.deletePending(key)
        assertTrue(r.s.pending.isEmpty())

        // A clock change makes the age impossible to establish. A 404 proves nothing.
        r = Rig(this, Outbox(start = listOf(pending(now.plusSeconds(60), linkedAt))))
        r.connected()
        r.backend.sendLookupAnswer = { throw api(404, "not_found") }
        r.c.refresh()
        runCurrent()
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertTrue(r.backend.log.none { it.startsWith("GET sends") })

        // Sent from another linked account: it goes with that account; nothing claims it wasn't sent.
        r = Rig(this, Outbox(start = listOf(pending(now.minus(Duration.ofHours(1)), "2026-10-01T00:00:00Z"))))
        r.connected()
        r.c.refresh()
        runCurrent()
        assertTrue(r.s.pending.isEmpty())
        assertTrue(r.backend.log.none { it.startsWith("GET sends") })
    }

    @Test
    fun a404StopsProvingAnythingIfTheWindowClosesDuringTheStatusRead() = runTest {
        val key = "aaaaaaaa-0000-4000-8000-00000000abcd"
        val sent = now.minus(Duration.ofDays(6)).plusSeconds(1)
        val pending = WhatsAppPending(key, anna, null, "Hi", sent, WhatsAppPending.State.UNSURE, epoch = linkedAt)
        val r = Rig(this, Outbox(start = listOf(pending)))
        r.connected()
        r.backend.sendLookupAnswer = {
            r.backend.statusAnswer = { r.clock = now.plusSeconds(1); status() }
            throw api(404, "not_found")
        }
        r.c.refresh()
        runCurrent()
        assertEquals(now.plusSeconds(1), r.clock)
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(1, r.backend.log.count { it == "GET sends $key" })
        assertEquals(0, r.backend.posts())
    }

    @Test
    fun aDisabledPhoneMustCheckASendThatWasInFlightBeforeItWasPaused() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw api(403, "device_disabled") }
        val key = r.c.send(anna, null, "Hi")!!
        runCurrent()
        assertTrue(r.s.disabled)
        assertTrue(r.s.chats.isEmpty())
        assertEquals(WhatsAppPending.State.UNSURE, r.outbox.held.single().state)
        r.backend.sendLookupAnswer = { msg(text = "Hi", out = true, status = "delivered") }
        r.c.refresh()
        runCurrent()
        assertEquals(1, r.backend.posts())
        assertEquals(1, r.backend.log.count { it == "GET sends $key" })
        assertTrue(r.s.pending.isEmpty())
    }

    @Test
    fun aDisabledPhoneCannotUseA404AfterLosingAccess() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val key = r.c.send(anna, null, "Hi")!!
        runCurrent()
        r.backend.sendLookupAnswer = { throw api(404, "not_found") }
        r.backend.statusAnswer = { throw api(403, "device_disabled") }
        r.c.checkSend(key)
        runCurrent()
        assertTrue(r.s.disabled)
        assertTrue(r.s.chats.isEmpty())
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(1, r.backend.posts())
    }

    @Test
    fun aSendThatWasOutWhenTheAppStoppedComesBackUnsure() = runTest {
        val key = "aaaaaaaa-0000-4000-8000-00000000beef"
        val r = Rig(this, Outbox(start = listOf(WhatsAppPending(key, anna, null, "Hi", now.minusSeconds(30), WhatsAppPending.State.SENDING, epoch = linkedAt))))
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        r.connected()
        r.backend.sendLookupAnswer = { msg(text = "Hi", out = true, status = "delivered") }
        r.c.refresh()
        runCurrent()
        assertEquals(listOf("GET sends $key"), r.backend.log.filter { it.startsWith("GET sends") })
        assertTrue(r.s.pending.isEmpty())
        assertEquals(0, r.backend.posts())
    }

    @Test
    fun aNotSentTextGoesBackIntoTheDraftAfterWhatIsThere() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw api(409, "whatsapp_paused") }
        val key = r.c.send(anna, null, "Running late")!!
        runCurrent()
        r.c.setDraft(anna, "Sorry,")
        val before = r.s.draftsChanged
        r.c.editPending(key)
        assertEquals("Sorry, Running late", r.c.draft(anna))
        assertTrue(r.s.pending.isEmpty())
        assertTrue(r.s.draftsChanged > before)
    }

    // ---- account changes, sign-out ----

    @Test
    fun anotherLinkedAccountClearsDraftsSendsAndHistory() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw IOException("lost") }
        r.c.send(anna, null, "Hi")
        runCurrent()
        r.c.setDraft(texel, "Who brings the bikes?")
        r.c.setDraft(WhatsAppController.draftKeyFor(annaPhone), "First message")
        assertEquals(1, r.s.pending.size)

        // Unlinked and linked again, to another account, between two catch-ups.
        r.connected(listOf(chat(texel, kind = "group", unread = 0)), st = status(at = "2026-12-10T08:00:00Z"))
        r.backend.sendLookupAnswer = { throw api(404, "not_found") }
        r.c.refresh()
        runCurrent()
        assertTrue(r.s.pending.isEmpty())
        assertTrue(r.outbox.held.isEmpty())
        assertEquals("", r.c.draft(texel))
        assertEquals("", r.c.draft(WhatsAppController.draftKeyFor(annaPhone)))
        assertTrue(r.s.draftKeys.isEmpty())
        assertEquals(setOf(texel), r.s.chats.keys)
        assertTrue("cancelAll" in r.notifier.shown)
        assertTrue("a send of the old account is never looked up", r.backend.log.none { it.startsWith("GET sends") })
    }

    @Test
    fun signOutClearsEveryBitOfWhatsAppButTheNotificationSwitch() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.setNotify(false)
        r.c.setDraft(anna, "draft")
        r.backend.sendAnswer = { _, _ -> throw IOException("lost") }
        r.c.send(anna, null, "Hi")
        runCurrent()
        r.c.clear()
        assertEquals(WhatsAppSupport.UNKNOWN, r.s.support)
        assertNull(r.s.status)
        assertTrue(r.s.chats.isEmpty() && r.s.pending.isEmpty() && r.s.draftKeys.isEmpty())
        assertEquals("", r.c.draft(anna))
        assertTrue(r.outbox.held.isEmpty())
        assertFalse(r.s.notify)
    }

    @Test
    fun aLateStatusFromBeforeASignOutIsDropped() = runTest {
        val r = Rig(this)
        val gate = CompletableDeferred<Unit>()
        r.connected()
        r.backend.statusAnswer = { gate.await(); status() }
        r.c.refresh()
        runCurrent()
        r.c.clear()
        gate.complete(Unit)
        runCurrent()
        assertNull(r.s.status)
        assertEquals(WhatsAppSupport.UNKNOWN, r.s.support)
        assertTrue(r.backend.log.none { it.startsWith("GET chats") })
    }

    // ---- the WhatsApp page ----

    @Test
    fun aLinkCodeRenewsAFewTimesThenStopsAndGoesInTheBackground() = runTest {
        val r = Rig(this)
        r.connected(emptyList(), st = status("unlinked", at = null, unread = 0))
        r.c.refresh()
        runCurrent()
        var codes = 0
        r.backend.linkAnswer = { codes++; WhatsAppLinkCode("dummy@code,$codes", r.clock.plusSeconds(20).toString()) }
        r.c.requestLinkCode()
        runCurrent()
        assertEquals("dummy@code,1", r.s.manage.code?.code)
        // Each code lasts about 20 s; the page asks again before it ends, a few times at most.
        repeat(20) {
            r.clock = r.clock.plusSeconds(16)
            advanceTimeBy(16_000)
            runCurrent()
        }
        assertTrue("codes asked: $codes", codes in 2..6)
        assertNull(r.s.manage.code)
        assertTrue(r.s.manage.expired)

        r.c.requestLinkCode()
        runCurrent()
        assertNotNull(r.s.manage.code)
        r.c.setForeground(false)
        assertNull("no code in the background", r.s.manage.code)
    }

    @Test
    fun aStatusChangeDuringTheLinkRequestDiscardsEvenALateCode() = runTest {
        val r = Rig(this)
        r.connected(emptyList(), st = status("unlinked", at = null, unread = 0))
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.linkAnswer = {
            withContext(NonCancellable) { gate.await() }
            WhatsAppLinkCode("dummy@code,1", now.plusSeconds(20).toString())
        }
        r.c.requestLinkCode()
        runCurrent()
        r.connected()
        r.c.onEvent(WhatsAppEvent(kind = "status", status = status()))
        gate.complete(Unit)
        runCurrent()
        assertNull(r.s.manage.code)
        assertFalse(r.s.manage.busy)
        assertFalse(r.s.manage.linking)
        assertEquals("connected", r.s.status?.state)
    }

    @Test
    fun aPhoneLosingAccessWhileScanningDropsTheCodeImmediately() = runTest {
        for (error in listOf(api(401, "unauthorized"), api(403, "device_disabled"))) {
            val r = Rig(this)
            r.connected(emptyList(), st = status("unlinked", at = null, unread = 0))
            r.c.refresh()
            runCurrent()
            r.backend.linkAnswer = { WhatsAppLinkCode("dummy@code,1", now.plusSeconds(20).toString()) }
            r.backend.statusAnswer = { throw error }
            r.c.requestLinkCode()
            runCurrent()
            assertNotNull(r.s.manage.code)
            advanceTimeBy(3001)
            assertNull(r.s.manage.code)
            assertFalse(r.s.manage.linking)
            if (error.httpStatus == 401) assertEquals(1, r.unauthorized) else assertTrue(r.s.disabled)
        }
    }

    @Test
    fun anUnlinkWhatsAppDidntConfirmAsksForThePrimaryPhoneToo() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.setDraft(anna, "draft")
        r.backend.unlinkAnswer = { WhatsAppUnlinkResponse(status("unlinked", at = null, unread = 0), remoteRemoved = false) }
        r.c.unlink()
        runCurrent()
        assertEquals("unlinked", r.s.status?.state)
        assertTrue(r.s.manage.removeOnPrimary)
        assertTrue(r.s.chats.isEmpty())
        assertEquals("", r.c.draft(anna))
        assertEquals(1, r.backend.log.count { it == "POST unlink" })
    }

    @Test
    fun aRefusedSettingIsShownAndNothingChanges() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.settingsAnswer = { throw api(403, "home_lan_only") }
        r.c.setPaused(true)
        runCurrent()
        assertEquals("connected", r.s.status?.state)
        assertEquals(WhatsAppView.errorText("home_lan_only") + ".", r.s.manage.error)
        assertFalse(r.s.manage.busy)
    }

    @Test
    fun anUnauthorizedAnswerSignsOut() = runTest {
        val r = Rig(this)
        r.backend.statusAnswer = { throw api(401, "unauthorized") }
        r.c.refresh()
        runCurrent()
        assertEquals(1, r.unauthorized)
    }

    // ---- a lost record, the fence's limits (contract 4.20, Sending) ----

    @Test
    fun a410OnASendIsUnsureSaysCheckThePrimaryPhoneAndIsNeverSentOrLookedUpAgain() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw api(410, "whatsapp_resync_required") }
        val key = r.c.send(anna, null, "See you at eight")!!
        r.backend.log.clear()
        runCurrent()
        val p = r.s.pending.single()
        assertEquals(WhatsAppPending.State.UNSURE, p.state)
        assertNull(p.reason)
        assertEquals(WhatsAppController.LOST, r.s.notes[key])
        assertTrue("the inbox is read again", "GET status" in r.backend.log)

        // Foreground, a reconnect and a push: never sent again, never looked up by itself.
        r.c.setForeground(true)
        runCurrent()
        r.c.onStreamHello()
        runCurrent()
        assertEquals(1, r.backend.posts())
        assertTrue(r.backend.log.none { it.startsWith("GET sends") })
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(listOf(key), r.outbox.held.map { it.key })
    }

    @Test
    fun a410OnCheckNowLeavesItUnsureNeverNotSent() = runTest {
        val key = "aaaaaaaa-0000-4000-8000-00000000a410"
        val r = Rig(this, Outbox(start = listOf(WhatsAppPending(key, anna, null, "Hi", now.minusSeconds(90), WhatsAppPending.State.UNSURE, epoch = linkedAt))))
        r.connected()
        r.backend.sendLookupAnswer = { throw api(410, "whatsapp_resync_required") }
        r.c.refresh()
        runCurrent()
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(WhatsAppController.LOST, r.s.notes[key])
        r.c.refresh()
        runCurrent()
        assertEquals("looked up once by itself, then only on the person's tap", 1, r.backend.log.count { it == "GET sends $key" })
        r.c.checkSend(key)
        runCurrent()
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(0, r.backend.posts())
    }

    @Test
    fun a404ProvesNothingUnlessAFreshStatusIsStillTheSameLink() = runTest {
        val key = "aaaaaaaa-0000-4000-8000-00000000f404"
        fun rig(fresh: suspend () -> WhatsAppStatus, lookup: ApiException = api(404, "not_found"), k: String = key): Rig {
            val r = Rig(this, Outbox(start = listOf(WhatsAppPending(k, anna, null, "Hi", now.minusSeconds(60), WhatsAppPending.State.UNSURE, epoch = linkedAt))))
            r.connected()
            var reads = 0
            // The catch-up's status is the account it was sent from; the next one is [fresh].
            r.backend.statusAnswer = { if (reads++ == 0) status() else fresh() }
            r.backend.sendLookupAnswer = { throw lookup }
            r.c.refresh()
            runCurrent()
            return r
        }

        // Linked again meanwhile: another account's store proves nothing about this send (it then goes with that account).
        var r = rig({ status(at = "2026-12-10T08:30:00Z") })
        assertTrue(r.s.pending.none { it.state == WhatsAppPending.State.NOT_SENT })
        assertTrue(r.outbox.held.none { it.state == WhatsAppPending.State.NOT_SENT })

        // The service went away: unsure, asked again later.
        r = rig({ status("unavailable", at = null) })
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(WhatsAppView.errorText("whatsapp_unavailable") + ".", r.s.notes[key])

        // No answer to the status: unsure.
        r = rig({ throw IOException("lost") })
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)

        // An older server now (no WhatsApp status): unsure, Link can't tell.
        r = rig({ throw api(404, "not_found") })
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertEquals(WhatsAppController.CANT_TELL, r.s.notes[key])

        // A 404 that isn't the fence's (a proxy, an older server): unsure.
        r = rig({ status() }, lookup = api(404, "http_404"))
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)

        // A damaged key is never asked about: the server would answer 404 for it.
        val bad = "AAAAAAAA-0000-4000-8000-00000000F404"
        r = rig({ status() }, k = bad)
        assertEquals(WhatsAppPending.State.UNSURE, r.s.pending.single().state)
        assertTrue(r.backend.log.none { it.startsWith("GET sends") })

        // Still the same link: now it proves nothing was sent.
        r = rig({ status() })
        assertEquals(WhatsAppPending.State.NOT_SENT, r.s.pending.single().state)
        assertEquals(0, r.backend.posts())
    }

    // ---- late answers after a clear, the background or an account change ----

    @Test
    fun aSendTappedJustBeforeASignOutNeverGoesOut() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { req, _ -> msg(text = req.text, out = true) }
        r.c.setDraft(anna, "Hello")
        assertNotNull(r.c.send(anna, null, "Hello"))
        r.c.loadMessages(anna, older = false)
        r.c.clear()
        r.backend.log.clear()
        runCurrent()
        assertEquals(0, r.backend.posts())
        assertTrue("no request of the old sign-in goes to the new one: ${r.backend.log}", r.backend.log.none { it.startsWith("GET messages") })
        assertTrue(r.s.pending.isEmpty() && r.s.threads.isEmpty())
    }

    @Test
    fun aLateLookupAfterASignOutAddsNothing() = runTest {
        val r = Rig(this)
        r.connected(listOf(chat(texel, kind = "group", unread = 0)))
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.lookupAnswer = { withContext(NonCancellable) { gate.await() }; WhatsAppLookupResponse(onWhatsapp = true, chat = chat()) }
        r.c.lookup(annaPhone)
        runCurrent()
        r.c.clear()
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.s.chats.isEmpty())
        assertNull(r.s.lookup)
    }

    @Test
    fun aStatusEventRacingAnUnlinkKeepsThePrimaryPhoneWarningAndFreesThePage() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.unlinkAnswer = { gate.await(); WhatsAppUnlinkResponse(status("unlinked", at = null, unread = 0), remoteRemoved = false) }
        r.c.unlink()
        runCurrent()
        // The stream tells of the unlink before its own answer comes.
        r.c.onEvent(WhatsAppEvent(kind = "status", status = status("unlinked", at = null, unread = 0)))
        assertTrue(r.s.chats.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertTrue("remove Link on your primary phone too", r.s.manage.removeOnPrimary)
        assertFalse(r.s.manage.busy)
        assertEquals("unlinked", r.s.status?.state)
    }

    @Test
    fun aSettingAnsweredAfterAnAccountChangeFreesThePage() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.settingsAnswer = { gate.await(); status("paused", at = "2026-12-10T08:30:00Z") }
        r.backend.statusAnswer = { status("paused", at = "2026-12-10T08:30:00Z") }
        r.c.setPaused(true)
        runCurrent()
        r.c.onEvent(WhatsAppEvent(kind = "status", status = status(at = "2026-12-10T08:30:00Z")))
        gate.complete(Unit)
        runCurrent()
        assertFalse(r.s.manage.busy)
        assertEquals("paused", r.s.status?.state)
    }

    @Test
    fun aLateCodeAfterTheBackgroundIsNeverShown() = runTest {
        val r = Rig(this)
        r.connected(emptyList(), st = status("unlinked", at = null, unread = 0))
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        // A request the cancel can't stop: its answer still comes.
        r.backend.linkAnswer = { withContext(NonCancellable) { gate.await() }; WhatsAppLinkCode("dummy@late", r.clock.plusSeconds(20).toString()) }
        r.c.requestLinkCode()
        runCurrent()
        r.c.setForeground(false)
        gate.complete(Unit)
        runCurrent()
        assertNull(r.s.manage.code)
        assertFalse(r.s.manage.linking)
        assertFalse(r.s.manage.busy)
    }

    @Test
    fun aStreamStatusAfterASignOutWaitsForTheNextStatusRead() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.clear()
        r.backend.log.clear()
        r.c.onEvent(WhatsAppEvent(kind = "status", status = status()))
        r.c.onEvent(WhatsAppEvent(kind = "typing", typing = WhatsAppTypingEvent(anna, "typing", null, now.plusSeconds(5).toString())))
        assertNull(r.s.status)
        assertEquals(WhatsAppSupport.UNKNOWN, r.s.support)
        assertTrue(r.s.typing.isEmpty())
        runCurrent()
        assertEquals("GET status", r.backend.log.first())
    }

    @Test
    fun aCatchUpFarBehindReadsEveryPageAndAStuckCursorStops() = runTest {
        val r = Rig(this)
        r.connected()
        r.backend.changesAnswer = { since ->
            val n = since.removePrefix("c").toInt()
            if (n < 120) WhatsAppChanges(cursor = "c${n + 1}", more = true) else WhatsAppChanges(cursor = since, more = false)
        }
        r.c.refresh()
        runCurrent()
        assertEquals(121, r.backend.log.count { it.startsWith("GET changes") })
        assertTrue(r.s.chatsLoaded)
        assertFalse(r.s.refreshing)

        // More, but the same cursor every time: one read, not a loop.
        r.backend.log.clear()
        r.backend.changesAnswer = { since -> WhatsAppChanges(cursor = since, more = true) }
        r.c.refresh()
        runCurrent()
        assertEquals(1, r.backend.log.count { it.startsWith("GET changes") })
    }

    @Test
    fun aQueuedEventOrSettingsResponseCannotReenableADisabledPhone() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.settingsAnswer = { gate.await(); status("paused") }
        r.c.setPaused(true)
        runCurrent()
        r.c.onDeviceDisabled()
        r.c.onEvent(WhatsAppEvent(kind = "status", status = status()))
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.s.disabled)
        assertNull(r.s.status)
        assertTrue(r.s.chats.isEmpty())
        assertFalse(r.s.manage.busy)
        assertNull(r.c.send(anna, null, "Should stay here"))
        assertEquals(0, r.backend.posts())
    }

    @Test
    fun staleSettingsCannotRestoreTheAccountAfterLogout() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.settingsAnswer = { gate.await(); status("paused") }
        r.c.setPaused(true)
        runCurrent()
        r.c.onEvent(WhatsAppEvent(kind = "status", status = status("logged_out", at = null, unread = 0)))
        gate.complete(Unit)
        runCurrent()
        assertEquals("logged_out", r.s.status?.state)
        assertTrue(r.s.chats.isEmpty())
        assertFalse(r.s.manage.busy)
    }

    @Test
    fun aDisabledPhoneLosesWhatsAppButKeepsItsUnsureSendsForLater() = runTest {
        val key = "aaaaaaaa-0000-4000-8000-0000000d15ab"
        val r = Rig(this, Outbox(start = listOf(WhatsAppPending(key, anna, null, "Hi", now.minusSeconds(60), WhatsAppPending.State.UNSURE, epoch = linkedAt))))
        r.connected()
        r.c.refresh()
        runCurrent()
        assertEquals(setOf(anna, texel), r.s.chats.keys)
        r.c.setDraft(anna, "Later")

        r.backend.statusAnswer = { throw api(403, "device_disabled") }
        r.c.refresh()
        runCurrent()
        assertTrue(r.s.disabled)
        assertTrue(r.s.chats.isEmpty() && r.s.threads.isEmpty())
        assertNull(r.s.status)
        assertEquals(0, r.s.unread)
        assertEquals(listOf(key), r.s.pending.map { it.key })
        assertEquals(listOf(key), r.outbox.held.map { it.key })
        assertEquals("Later", r.c.draft(anna))

        // Enabled again: the chats come back and the send is only looked up.
        r.backend.statusAnswer = { status() }
        r.backend.sendLookupAnswer = { msg(text = "Hi", out = true, status = "delivered") }
        r.c.refresh()
        runCurrent()
        assertFalse(r.s.disabled)
        assertEquals(setOf(anna, texel), r.s.chats.keys)
        assertTrue(r.s.pending.isEmpty())
        assertEquals(0, r.backend.posts())
    }

    @Test
    fun aLostAnswerToASettingOrUnlinkNeverClaimsNothingChanged() = runTest {
        for (err in listOf<Exception>(IOException("timeout"), api(503, "whatsapp_unavailable"))) {
            val r = Rig(this)
            r.connected()
            r.c.refresh()
            runCurrent()
            r.backend.settingsAnswer = { throw err }
            r.backend.log.clear()
            r.c.setReadReceipts(false)
            runCurrent()
            assertEquals(WhatsAppController.MAYBE_CHANGED, r.s.manage.error)
            assertFalse(r.s.manage.busy)
            assertTrue("it reads the status again", "GET status" in r.backend.log)

            r.c.dismissManageError()
            r.backend.unlinkAnswer = { throw err }
            r.c.unlink()
            runCurrent()
            assertEquals(WhatsAppController.MAYBE_CHANGED, r.s.manage.error)
        }
        // A lost QR code changes nothing on the account.
        val r = Rig(this)
        r.connected(emptyList(), st = status("unlinked", at = null, unread = 0))
        r.c.refresh()
        runCurrent()
        r.c.requestLinkCode()
        runCurrent()
        assertEquals(WhatsAppController.OFFLINE_NOTE, r.s.manage.error)
    }

    // ---- a first chat by number, search ----

    @Test
    fun aFirstChatByNumberTakesItsDraftAndUnsureSendWhenItsChatArrives() = runTest {
        val r = Rig(this)
        r.connected(listOf(chat(texel, kind = "group", unread = 0)))
        r.c.refresh()
        runCurrent()
        r.backend.sendAnswer = { _, _ -> throw IOException("lost") }
        val key = r.c.send(null, annaPhone, "Hi Anna, it's me")!!
        runCurrent()
        r.c.setDraft(WhatsAppController.draftKeyFor(annaPhone), "Are you there?")
        val before = r.s.draftsChanged

        // Anna's chat arrives with the changes: what was written for her number goes with it.
        r.backend.changesAnswer = { WhatsAppChanges(chats = listOf(chat()), cursor = "c5", more = false) }
        r.backend.sendLookupAnswer = { throw IOException("still offline") }
        r.c.refresh()
        runCurrent()
        assertEquals("Are you there?", r.c.draft(anna))
        assertEquals("", r.c.draft(WhatsAppController.draftKeyFor(annaPhone)))
        assertTrue(anna in r.s.draftKeys)
        assertTrue(r.s.draftsChanged > before)
        val p = r.s.pending.single()
        assertEquals(key, p.key)
        assertEquals(anna, p.chatId)
        assertEquals(annaPhone, p.to)
        assertEquals(WhatsAppPending.State.UNSURE, p.state)
        assertEquals(anna, r.outbox.held.single().chatId)
        assertEquals("never sent again", 1, r.backend.posts())
        assertTrue(r.backend.log.any { it == "GET sends $key" })
    }

    @Test
    fun aSearchHitOlderThanTheFirstChatPageOpensWithItsChat() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val old = "wc_" + "3".padStart(32, '0')
        val hit = WhatsAppSearchHit(chat(old, unread = 0).copy(name = "Pieter"), msg(old, text = "the old bike"))
        r.backend.searchAnswer = { WhatsAppSearchResponse(listOf(hit)) }
        r.c.search("bike")
        advanceTimeBy(400)
        runCurrent()
        assertFalse(old in r.s.chats)
        r.c.openSearchHit(old)
        assertTrue(old in r.s.chats)
    }

    @Test
    fun aRemovedOrRevokedMessageLeavesTheSearch() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        val gone = msg(text = "bike lock code")
        val revoked = msg(text = "bike at the station")
        val kept = msg(texel, text = "bikes for everyone")
        r.backend.searchAnswer = {
            WhatsAppSearchResponse(listOf(WhatsAppSearchHit(chat(), gone), WhatsAppSearchHit(chat(), revoked), WhatsAppSearchHit(chat(texel, kind = "group"), kept)))
        }
        r.c.search("bike")
        advanceTimeBy(400)
        runCurrent()
        assertEquals(3, r.s.search?.hits?.size)

        r.backend.changesAnswer = {
            WhatsAppChanges(messages = listOf(revoked.copy(version = 2, text = null, revoked = true)), removedMessageIds = listOf(gone.messageId), cursor = "c6", more = false)
        }
        r.c.refresh()
        runCurrent()
        assertEquals(listOf(kept.messageId), r.s.search?.hits?.map { it.message?.messageId })

        r.backend.changesAnswer = { WhatsAppChanges(cursor = it, more = false) }
        r.c.onEvent(WhatsAppEvent(kind = "removed", removedChatIds = listOf(texel)))
        assertTrue(r.s.search?.hits.orEmpty().isEmpty())
    }

    // ---- photos ----

    private val jpegBase64: String = LinkJson.parseToJsonElement(RepoFiles.fixture("whatsapp_photo.json")).jsonObject.getValue("jpeg").jsonPrimitive.content
    private val jpeg: ByteArray = WhatsAppPhotoRules.decode(jpegBase64)!!

    private fun picked(id: String, caption: String = "") = WhatsAppAttachment(id, jpeg, 16, 16, caption)

    private fun photoMsg(chat: String = anna, out: Boolean = false, available: Boolean? = true, version: Long = 1, id: String = "wm_" + (++n).toString(16).padStart(32, '0')) =
        msg(chat, text = "By the canal", out = out, version = version, id = id).copy(kind = "photo", photoAvailable = available)

    @Test
    fun photosGoOneByOneEachWithItsOwnKeyAndOnlyTheirCaptionsOnDisk() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.setDraft(anna, "By the canal")
        assertEquals(0, r.c.addAttachments(anna, listOf(picked("p1"), picked("p2"))))
        // The draft became the first photo's caption.
        assertEquals("", r.c.draft(anna))
        assertEquals(listOf("By the canal", ""), r.c.attachments(anna).map { it.caption })
        r.c.setCaption(anna, "p2", "And the boat")

        val kept = mutableListOf<List<WhatsAppPending>>()
        r.backend.sendPhotoAnswer = { req, _ ->
            kept += r.outbox.held
            msg(text = req.text, out = true).copy(kind = "photo", photoAvailable = true)
        }
        assertEquals(2, r.c.sendPhotos(anna))
        assertTrue("nothing picked any more", r.c.attachments(anna).isEmpty())
        // On disk before the request: the keys and captions, marked as photos; never the picture.
        val first = r.outbox.held
        assertEquals(listOf(true, true), first.map { it.photo })
        assertEquals(listOf("By the canal", "And the boat"), first.map { it.text })
        // Their pictures show at once, from memory.
        assertTrue(r.s.photos["pending:${first[0].key}"] is WhatsAppPhotoLoad.Ready)
        runCurrent()
        assertEquals(listOf("POST photo", "POST photo"), r.backend.log.filter { it == "POST photo" })
        assertEquals(listOf("By the canal", "And the boat"), r.backend.photoRequests.map { it.text })
        assertEquals(listOf(anna, anna), r.backend.photoRequests.map { it.chatId })
        assertEquals(jpegBase64, r.backend.photoRequests[0].jpeg)
        assertEquals(2, r.backend.sendKeys.toSet().size)
        assertTrue("both kept before their POST", kept[0].size == 2)
        assertTrue(r.s.pending.isEmpty())
        assertTrue("no picture left under a send's key", r.s.photos.keys.none { it.startsWith("pending:") })
    }

    @Test
    fun aPhotoWithoutAnAnswerIsOnlyLookedUpAndAnOlderServerSendsNothing() = runTest {
        val r = Rig(this)
        r.connected()
        r.c.refresh()
        runCurrent()
        r.c.addAttachments(anna, listOf(picked("p1")))
        r.backend.sendPhotoAnswer = { _, _ -> throw api(503, "unavailable") }
        r.c.sendPhotos(anna)
        runCurrent()
        val unsure = r.s.pending.single()
        assertEquals(WhatsAppPending.State.UNSURE, unsure.state)
        assertTrue(unsure.photo)
        // Foreground and Check now look it up; nothing sends it again.
        r.backend.sendLookupAnswer = { msg(out = true).copy(kind = "photo", photoAvailable = true) }
        r.c.checkSend(unsure.key)
        runCurrent()
        assertEquals(1, r.backend.log.count { it == "POST photo" })
        assertTrue(r.s.pending.isEmpty())

        // An older Link server has no photo route: not sent, with why.
        r.c.addAttachments(anna, listOf(picked("p2", "Hi")))
        r.backend.sendPhotoAnswer = { _, _ -> throw api(404, "not_found") }
        r.c.sendPhotos(anna)
        runCurrent()
        val refused = r.s.pending.single()
        assertEquals(WhatsAppPending.State.NOT_SENT, refused.state)
        assertEquals(WhatsAppController.NO_PHOTOS, refused.reason)
        // Edit puts the photo back among those picked, caption and all.
        r.c.editPending(refused.key)
        assertTrue(r.s.pending.isEmpty())
        assertEquals(listOf("Hi"), r.c.attachments(anna).map { it.caption })
    }

    @Test
    fun photosAreSentOnlyWhileConnectedAndTheirCaptionsAreFine() = runTest {
        val r = Rig(this)
        r.connected(st = status("paused"))
        r.c.refresh()
        runCurrent()
        r.c.addAttachments(anna, listOf(picked("p1")))
        assertEquals(0, r.c.sendPhotos(anna))
        r.backend.statusAnswer = { status() }
        r.c.refresh()
        runCurrent()
        r.c.setCaption(anna, "p1", "x".repeat(1001))
        assertEquals(0, r.c.sendPhotos(anna))
        // When the key can't be kept nothing goes, and the photo stays picked.
        r.c.setCaption(anna, "p1", "")
        r.outbox.failing = true
        assertEquals(0, r.c.sendPhotos(anna))
        runCurrent()
        assertEquals(0, r.backend.log.count { it == "POST photo" })
        assertEquals(1, r.c.attachments(anna).size)
        // Removing the last one gives its caption back to the draft.
        r.c.setCaption(anna, "p1", "Look")
        r.c.removeAttachment(anna, "p1")
        assertEquals("Look", r.c.draft(anna))
        // Pictures outside the limits are never picked.
        assertEquals(1, r.c.addAttachments(anna, listOf(WhatsAppAttachment("big", ByteArray(10), 1, 1))))
    }

    @Test
    fun aReceivedPhotoIsReadIntoMemoryOnceAndGoesWhenItsMessageDoes() = runTest {
        val r = Rig(this)
        val photo = photoMsg()
        r.connected(listOf(chat(last = photo)))
        r.backend.messagesAnswer = { _, _ -> WhatsAppMessagesResponse(chat(last = photo), listOf(photo), cursor = "c0") }
        r.c.refresh()
        r.c.setVisibleChat(anna)
        runCurrent()
        r.backend.photoAnswer = { WhatsAppPhoto(jpegBase64) }
        r.c.loadPhoto(photo.messageId)
        r.c.loadPhoto(photo.messageId)
        runCurrent()
        assertEquals(1, r.backend.log.count { it.startsWith("GET photo") })
        val ready = r.s.photos[photo.messageId] as WhatsAppPhotoLoad.Ready
        assertEquals(16, ready.width)

        // Deleted for everyone: the picture goes from memory.
        r.backend.changesAnswer = { WhatsAppChanges(messages = listOf(photo.copy(version = 2, revoked = true, text = null)), cursor = "c1", more = false) }
        r.c.refresh()
        runCurrent()
        assertNull(r.s.photos[photo.messageId])
        // And it is never asked for again.
        r.c.loadPhoto(photo.messageId)
        runCurrent()
        assertEquals(1, r.backend.log.count { it.startsWith("GET photo") })
    }

    @Test
    fun aPhotoLinkNoLongerHoldsOrCantShowSaysSo() = runTest {
        val r = Rig(this)
        val gone = photoMsg()
        val bad = photoMsg()
        val older = photoMsg(available = null)
        r.connected(listOf(chat(last = older)))
        r.backend.messagesAnswer = { _, _ -> WhatsAppMessagesResponse(chat(last = older), listOf(gone, bad, older), cursor = "c0") }
        r.c.refresh()
        r.c.setVisibleChat(anna)
        runCurrent()
        r.backend.photoAnswer = { id -> if (id == gone.messageId) throw api(404, "not_found") else WhatsAppPhoto("aGVsbG8=") }
        r.c.loadPhoto(gone.messageId)
        r.c.loadPhoto(bad.messageId)
        // An older server's photo: nothing to ask for.
        r.c.loadPhoto(older.messageId)
        runCurrent()
        assertEquals(WhatsAppPhotoLoad.Gone, r.s.photos[gone.messageId])
        assertEquals("not a JPEG", WhatsAppPhotoLoad.Failed, r.s.photos[bad.messageId])
        assertNull(r.s.photos[older.messageId])
        assertEquals(2, r.backend.log.count { it.startsWith("GET photo") })
        // A failed one is asked again only on a tap.
        r.c.loadPhoto(bad.messageId)
        runCurrent()
        assertEquals(2, r.backend.log.count { it.startsWith("GET photo") })
        r.backend.photoAnswer = { WhatsAppPhoto(jpegBase64) }
        r.c.loadPhoto(bad.messageId, retry = true)
        runCurrent()
        assertTrue(r.s.photos[bad.messageId] is WhatsAppPhotoLoad.Ready)
    }

    @Test
    fun aPhotoReadWhileItsMessageIsRemovedNeverShows() = runTest {
        val r = Rig(this)
        val photo = photoMsg()
        r.connected(listOf(chat(last = photo)))
        r.backend.messagesAnswer = { _, _ -> WhatsAppMessagesResponse(chat(last = photo), listOf(photo), cursor = "c0") }
        r.c.refresh()
        r.c.setVisibleChat(anna)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.photoAnswer = { gate.await(); WhatsAppPhoto(jpegBase64) }
        r.c.loadPhoto(photo.messageId)
        runCurrent()
        r.c.onEvent(WhatsAppEvent(kind = "removed", removedMessageIds = listOf(photo.messageId)))
        r.backend.changesAnswer = { WhatsAppChanges(cursor = it, more = false) }
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.s.photos[photo.messageId] !is WhatsAppPhotoLoad.Ready)
    }

    // ---- reply suggestions ----

    /** Anna's chat open in front, its newest message an inbound text. */
    private fun Rig.openAnna(last: WhatsAppMessage = msg(text = "Where are you?")) {
        connected(listOf(chat(last = last)))
        backend.messagesAnswer = { _, _ -> WhatsAppMessagesResponse(chat(last = last), listOf(last), cursor = "c0") }
        c.setForeground(true)
        c.setVisibleChat(anna)
    }

    @Test
    fun suggestionsAreOffUnlessTurnedOn() = runTest {
        val r = Rig(this)
        r.openAnna()
        runCurrent()
        r.c.considerSuggestions(anna)
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(r.backend.log.none { it.startsWith("POST suggestions") })
        assertFalse(r.s.suggestOn)
    }

    @Test
    fun aGeminiEraOptInStaysOffAndAsksAgainUntilAnswered() = runTest {
        val r = Rig(this, renew = true)
        r.openAnna()
        runCurrent()
        r.c.considerSuggestions(anna)
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(r.backend.log.none { it.startsWith("POST suggestions") })
        assertFalse(r.s.suggestOn)
        assertTrue(r.s.suggestRenew)
        r.c.setSuggest(true)
        assertFalse(r.s.suggestRenew)
        assertEquals(listOf(true), r.suggestSaved)
    }

    @Test
    fun suggestionsAreAskedOnceAfterAPauseForTheNewestInboundText() = runTest {
        val r = Rig(this, suggest = true)
        val last = msg(text = "Where are you?")
        r.openAnna(last)
        runCurrent()
        r.backend.suggestionsAnswer = { _, _ -> WhatsAppSuggestions(listOf(" On my way ", "", "Which side?", "Give me 5", "A fourth")) }
        r.c.considerSuggestions(anna)
        r.c.considerSuggestions(anna)
        advanceTimeBy(300)
        runCurrent()
        assertTrue("debounced", r.backend.log.none { it.startsWith("POST suggestions") })
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("POST suggestions $anna ${last.messageId}"), r.backend.log.filter { it.startsWith("POST suggestions") })
        assertEquals(listOf("On my way", "Which side?", "Give me 5"), r.s.suggestion?.replies)
        // Once per message: asking again goes nowhere.
        r.c.considerSuggestions(anna)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, r.backend.log.count { it.startsWith("POST suggestions") })

        // Typing in the pause, before anything went: nothing goes.
        r.c.setSuggest(false)
        assertNull(r.s.suggestion)
        assertEquals(listOf(false), r.suggestSaved)
        r.c.setSuggest(true)
        r.c.considerSuggestions(anna)
        advanceTimeBy(200)
        r.c.setDraft(anna, "I'm")
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, r.backend.log.count { it.startsWith("POST suggestions") })
    }

    @Test
    fun aStaleAnswerIsDroppedAndAnEditAsksAgain() = runTest {
        val r = Rig(this, suggest = true)
        val last = msg(text = "Where are you?")
        r.openAnna(last)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        r.backend.suggestionsAnswer = { _, _ -> gate.await(); WhatsAppSuggestions(listOf("At the canal")) }
        r.c.considerSuggestions(anna)
        advanceTimeBy(1_000)
        runCurrent()
        // Edited while the request was out: the same id, a newer version.
        val edited = last.copy(version = 2, text = "Where are you now?", editedAt = "2026-12-10T08:44:30Z")
        r.backend.changesAnswer = { WhatsAppChanges(messages = listOf(edited), cursor = "c1", more = false) }
        r.c.refresh()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertNull("the answer was for the old text", r.s.suggestion)
        r.backend.suggestionsAnswer = { _, _ -> WhatsAppSuggestions(listOf("Still at the canal")) }
        r.c.considerSuggestions(anna)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, r.backend.log.count { it.startsWith("POST suggestions") })
        assertEquals(2L, r.s.suggestion?.version)
        assertEquals(listOf("Still at the canal"), r.s.suggestion?.replies)
    }

    @Test
    fun noSuggestionsWhileASendIsOpenTheChatIsClosedOrTheServerIsOlder() = runTest {
        val r = Rig(this, suggest = true)
        r.openAnna()
        runCurrent()
        r.c.setVisibleChat(null)
        r.c.considerSuggestions(anna)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(r.backend.log.none { it.startsWith("POST suggestions") })

        r.c.setVisibleChat(anna)
        runCurrent()
        // An older server: no chips, no error, and not asked again for this message.
        r.backend.suggestionsAnswer = { _, _ -> throw api(404, "not_found") }
        r.c.considerSuggestions(anna)
        advanceTimeBy(2_000)
        runCurrent()
        r.c.considerSuggestions(anna)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, r.backend.log.count { it.startsWith("POST suggestions") })
        assertNull(r.s.suggestion)

        // Signing out turns them off for the next sign-in.
        r.c.clear()
        assertFalse(r.s.suggestOn)
        assertEquals(listOf(false), r.suggestSaved)
    }
}
