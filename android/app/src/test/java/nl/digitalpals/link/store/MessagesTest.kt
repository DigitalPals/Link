package nl.digitalpals.link.store

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.SmsAvailability
import nl.digitalpals.link.api.SmsLimits
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.SmsMessagesResponse
import nl.digitalpals.link.api.SmsSyncResponse
import nl.digitalpals.link.domain.Busy
import nl.digitalpals.link.domain.PendingSend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Messages flows of docs/sms.md section 5 against a fake SMS API. Time is virtual. */
@OptIn(ExperimentalCoroutinesApi::class)
class MessagesTest {
    private val self = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
    private val peer = "+31612345678"
    private val mine = HandledBy(self, "iPhone Duo")

    private var n = 0
    private fun id(): String = "00000000-0000-4000-8000-%012d".format(++n)

    private fun msg(
        body: String,
        direction: String = "outbound",
        status: String = if (direction == "inbound") "received" else "sent",
        at: String = "2026-12-10T21:05:00Z",
        updated: String = at,
        from: String = peer,
        messageId: String = id(),
    ) = SmsMessage(messageId, direction, status, from, body, if (direction == "outbound") mine else null, createdAt = at, updatedAt = updated)

    private fun page(vararg m: SmsMessage, next: String? = null, status: String = "ready") =
        SmsMessagesResponse(status, SmsLimits(), "2026-12-10T21:05:30Z", m.toList(), next)

    class FakeBackend(override val deviceId: String) : SmsBackend {
        val log = mutableListOf<String>()
        val keys = mutableListOf<String>()
        var pages: suspend (String?) -> SmsMessagesResponse = { SmsMessagesResponse("ready") }
        var sendResult: suspend (String, String, String) -> SmsMessage = { _, _, _ -> throw IOException("offline") }
        var checkResult: suspend (String) -> SmsMessage = { throw IOException("offline") }
        override suspend fun checkSend(key: String): SmsMessage { log += "POST check $key"; return checkResult(key) }
        var reconcileResult: suspend (String) -> SmsMessage = { throw IOException("offline") }
        var retryResult: suspend (String) -> SmsMessage = { throw IOException("offline") }
        var getResult: suspend (String) -> SmsMessage = { throw IOException("offline") }
        var syncResult: suspend () -> SmsSyncResponse = { SmsSyncResponse("ready", lastSyncedAt = "2026-12-10T21:05:30Z") }

        override suspend fun list(limit: Int, before: String?): SmsMessagesResponse {
            log += "GET list limit=$limit before=$before"
            return pages(before)
        }

        override suspend fun get(messageId: String): SmsMessage { log += "GET $messageId"; return getResult(messageId) }
        override suspend fun send(to: String, body: String, idempotencyKey: String): SmsMessage {
            log += "POST send $to"
            keys += idempotencyKey
            return sendResult(to, body, idempotencyKey)
        }
        override suspend fun reconcile(messageId: String): SmsMessage { log += "POST reconcile $messageId"; return reconcileResult(messageId) }
        override suspend fun retry(messageId: String): SmsMessage { log += "POST retry $messageId"; return retryResult(messageId) }
        override suspend fun sync(): SmsSyncResponse { log += "POST sync"; return syncResult() }
    }

    class FakeMarks : SmsMarks {
        override var readUpTo: Map<String, Instant> = emptyMap()
        override var baseline: Instant? = null
    }

    class FakeNotifier : SmsNotifier {
        val shown = mutableListOf<String>()

        /** What the notifier asks right before posting (after its contact lookup). */
        var stillWanted: () -> Boolean = { true }
        override fun show(message: SmsMessage, stillWanted: () -> Boolean) {
            shown += "show ${message.peer}"
            this.stillWanted = stillWanted
        }
        override fun showUnknown() { shown += "unknown" }
        override fun cancelAll() { shown += "cancelAll" }
        val cancelled = mutableListOf<String>()
        override fun cancel(peer: String) { cancelled += peer }
    }

    private class Rig(scope: TestScope, self: String) {
        val backend = FakeBackend(self)
        val marks = FakeMarks()
        val notifier = FakeNotifier()
        var unauthorized = 0
        var keyCounter = 0
        val messages = Messages(
            scope = scope,
            backend = { backend },
            marks = marks,
            notifier = notifier,
            onUnauthorized = { unauthorized++ },
            now = { Instant.parse("2026-12-10T21:05:00Z") },
            newKey = { "aaaaaaaa-0000-4000-8000-%012d".format(++keyCounter) },
        )
        val state get() = messages.state.value
    }

    // ---- loading ----

    @Test
    fun firstLoadReadsEveryPageThenRefreshesTheNewestAndMerges() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T20:00:00Z")
        val b = msg("b", direction = "inbound", at = "2026-12-10T19:00:00Z")
        r.backend.pages = { before -> if (before == null) page(a, next = "c1") else page(b) }
        r.messages.refresh()
        runCurrent()
        assertEquals(listOf("GET list limit=200 before=null", "GET list limit=200 before=c1"), r.backend.log)
        assertEquals(setOf(a.messageId, b.messageId), r.state.messages.keys)
        assertEquals(SmsAvailability.READY, r.state.status)
        assertEquals(Instant.parse("2026-12-10T20:00:00Z"), r.marks.baseline)
        assertEquals("an inbox from before this phone isn't unread", 0, r.state.unread)

        val c = msg("c", direction = "inbound", at = "2026-12-10T21:00:00Z")
        r.backend.log.clear()
        r.backend.pages = { before -> if (before == null) page(c, a, next = "c1") else page(b) }
        r.messages.refresh()
        runCurrent()
        // The newest 100, then on until past the oldest held (b), in pages of 200.
        assertEquals(listOf("GET list limit=100 before=null", "GET list limit=200 before=c1"), r.backend.log)
        assertEquals(3, r.state.messages.size)
        assertEquals(1, r.state.unread)
    }

    @Test
    fun anOlderCopyNeverReplacesANewerOne() = runTest {
        val r = Rig(this, self)
        val id = id()
        val sent = msg("x", status = "sent", updated = "2026-12-10T21:05:20Z", messageId = id)
        r.messages.onEvent(sent)
        r.backend.pages = { page(msg("x", status = "uncertain", updated = "2026-12-10T21:05:10Z", messageId = id)) }
        r.messages.refresh()
        runCurrent()
        assertEquals("sent", r.state.messages.getValue(id).status)
    }

    @Test
    fun unconfiguredTextsDoNotClaimCallsAreReady() = runTest {
        val r = Rig(this, self)
        r.backend.pages = { page(status = "unconfigured") }
        r.messages.refresh()
        runCurrent()
        assertEquals("Texts are off or the Pixel isn't set up yet.", r.state.banner)
        assertFalse(r.state.canCompose)
    }

    @Test
    fun statusBannerAndOfflineAndPullToRefresh() = runTest {
        val r = Rig(this, self)
        r.backend.pages = { page(status = "unsupported") }
        r.messages.pullToRefresh()
        runCurrent()
        assertEquals(listOf("POST sync", "GET list limit=200 before=null"), r.backend.log)
        assertEquals("The Pixel can't send or receive SMS.", r.state.banner)
        assertFalse(r.state.canCompose)

        r.backend.pages = { throw IOException("down") }
        r.messages.refresh()
        runCurrent()
        assertTrue(r.state.offline)
        assertEquals("The Pixel can't send or receive SMS.", r.state.banner)

        r.backend.pages = { page(status = "unavailable") }
        r.messages.refresh()
        runCurrent()
        assertEquals("Can't reach the Pixel for SMS right now.", r.state.banner)
        assertTrue(r.state.canCompose)
        r.backend.pages = { throw IOException("down") }
        r.messages.refresh()
        runCurrent()
        assertEquals("Can't reach the Link server. At home on Wi-Fi, or Tailscale on?", r.state.banner)
    }

    @Test
    fun unauthorizedSignsOut() = runTest {
        val r = Rig(this, self)
        r.backend.pages = { throw ApiException(401, "unauthorized") }
        r.messages.refresh()
        runCurrent()
        assertEquals(1, r.unauthorized)
    }

    // ---- sending ----

    @Test
    fun aConfirmedSendReplacesTheSendingBubble() = runTest {
        val r = Rig(this, self)
        val gate = CompletableDeferred<Unit>()
        val sent = msg("On my way!")
        r.backend.sendResult = { _, _, _ -> gate.await(); sent }
        val key = r.messages.send(peer, "On my way!")
        runCurrent()
        assertEquals(PendingSend.State.SENDING, r.state.pending.single().state)
        assertEquals(key, r.backend.keys.single())
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.state.pending.isEmpty())
        assertEquals(sent, r.state.messages[sent.messageId])
    }

    @Test
    fun aTimeoutAtThePixelIsNotSureAndIsCheckedNeverResent() = runTest {
        val r = Rig(this, self)
        val unsure = msg("On my way!", status = "uncertain")
        r.backend.sendResult = { _, _, _ -> unsure }
        r.messages.send(peer, "On my way!")
        runCurrent()
        assertEquals("uncertain", r.state.messages.getValue(unsure.messageId).status)

        // Check now: reconcile only. Inside the grace window it stays unsure, with a note.
        r.backend.reconcileResult = { unsure.copy(updatedAt = "2026-12-10T21:05:21Z") }
        r.messages.check(unsure.messageId)
        runCurrent()
        assertEquals("Still not confirmed. Link checks again shortly.", r.state.notes[unsure.messageId])
        // Then the Pixel's report has it: sent, and nothing was sent twice.
        r.backend.reconcileResult = { unsure.copy(status = "sent", updatedAt = "2026-12-10T21:05:40Z") }
        r.messages.check(unsure.messageId)
        runCurrent()
        assertEquals("sent", r.state.messages.getValue(unsure.messageId).status)
        assertNull(r.state.notes[unsure.messageId])
        assertEquals(1, r.backend.log.count { it.startsWith("POST send") })
        assertEquals(0, r.backend.log.count { it.startsWith("POST retry") })
    }

    @Test
    fun noAnswerIsNotSureAndCheckReusesTheSameKey() = runTest {
        val r = Rig(this, self)
        r.backend.sendResult = { _, _, _ -> throw IOException("timeout") }
        val key = r.messages.send(peer, "On my way!")
        runCurrent()
        assertEquals(PendingSend.State.UNSURE, r.state.pending.single().state)
        assertTrue(r.state.offline)

        val gate = CompletableDeferred<Unit>()
        val recorded = msg("On my way!")
        r.backend.checkResult = { gate.await(); recorded }
        r.messages.checkPending(key)
        runCurrent()
        assertEquals(Busy.CHECKING, r.state.busy[key])
        assertEquals("the bubble stays unsure while checking", PendingSend.State.UNSURE, r.state.pending.single().state)
        r.messages.checkPending(key) // a second tap while checking does nothing
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(key), r.backend.keys)
        assertEquals(1, r.backend.log.count { it == "POST check $key" })
        assertTrue(r.state.pending.isEmpty())
        assertTrue(r.state.busy.isEmpty())
        assertEquals(recorded, r.state.messages[recorded.messageId])
    }

    @Test
    fun missingOrExpiredLookupNeverEnablesRetry() = runTest {
        val r = Rig(this, self)
        val key = r.messages.send(peer, "Hi")
        runCurrent()
        for ((status, code) in listOf(404 to "not_found", 409 to "sms_send_unknown")) {
            r.backend.checkResult = { throw ApiException(status, code) }
            r.messages.checkPending(key)
            runCurrent()
            assertEquals(PendingSend.State.UNSURE, r.state.pending.single().state)
            assertTrue(r.state.pending.single().reason!!.contains("confirm delivery"))
            assertEquals(status == 409, r.state.pending.single().lookupClosed)
            r.messages.tryAgainPending(key)
            runCurrent()
            assertEquals(listOf(key), r.backend.keys)
        }
        val count = r.backend.log.size
        r.messages.checkPending(key)
        runCurrent()
        r.messages.deletePending(key)
        assertTrue(r.state.pending.isEmpty())
        assertEquals(count, r.backend.log.size)
    }

    @Test
    fun aServerErrorThatMightHaveSentIsNotSure() = runTest {
        val r = Rig(this, self)
        r.backend.sendResult = { _, _, _ -> throw ApiException(502, "http_502") }
        r.messages.send(peer, "Hi")
        runCurrent()
        assertEquals(PendingSend.State.UNSURE, r.state.pending.single().state)
    }

    @Test
    fun aDefiniteRefusalIsNotSentWithTryAgainAndDelete() = runTest {
        val r = Rig(this, self)
        r.backend.sendResult = { _, _, _ -> throw ApiException(503, "sms_unavailable") }
        val key = r.messages.send(peer, "Hi")
        runCurrent()
        val p = r.state.pending.single()
        assertEquals(PendingSend.State.NOT_SENT, p.state)
        assertEquals("Couldn't reach the Pixel.", p.reason)

        r.backend.sendResult = { _, _, _ -> throw ApiException(429, "rate_limited", retryAfterS = 30) }
        r.messages.tryAgainPending(key)
        runCurrent()
        assertEquals("Too many messages in a short time. Try again in 30 s.", r.state.pending.single().reason)
        assertEquals(listOf(key, key), r.backend.keys)

        r.messages.deletePending(key)
        assertTrue(r.state.pending.isEmpty())
    }

    @Test
    fun alreadySentAfterAllReloads() = runTest {
        val r = Rig(this, self)
        r.backend.sendResult = { _, _, _ -> throw ApiException(409, "sms_already_sent") }
        r.messages.send(peer, "Hi")
        runCurrent()
        assertEquals("An earlier try with the same text was sent after all.", r.state.pending.single().reason)
        assertTrue(r.backend.log.any { it.startsWith("GET list") })
    }

    @Test
    fun aLostAnswersMessageArrivingOnTheStreamTakesItsPlace() = runTest {
        val r = Rig(this, self)
        r.backend.sendResult = { _, _, _ -> throw IOException("timeout") }
        r.messages.send(peer, "On my way!")
        runCurrent()
        assertEquals(1, r.state.pending.size)
        r.messages.onEvent(msg("On my way!", at = "2026-12-10T21:05:02Z"))
        assertTrue(r.state.pending.isEmpty())
    }

    @Test
    fun anIdenticalTextAlreadyOnThePhoneIsNotTakenForALostAnswer() = runTest {
        val r = Rig(this, self)
        val earlier = msg("ok", at = "2026-12-10T21:04:30Z")
        r.backend.pages = { page(earlier) }
        r.messages.refresh()
        runCurrent()
        r.backend.sendResult = { _, _, _ -> throw IOException("timeout") }
        r.messages.send(peer, "ok")
        runCurrent()
        r.messages.refresh()
        runCurrent()
        assertEquals("the earlier ok was on the phone before the tap", 1, r.state.pending.size)
    }

    // ---- retry ----

    @Test
    fun retryOfAFailedMessage() = runTest {
        val r = Rig(this, self)
        val failed = msg("Hi", status = "failed")
        r.messages.onEvent(failed)
        r.backend.retryResult = { failed.copy(status = "sent", updatedAt = "2026-12-10T21:06:00Z") }
        r.messages.retry(failed.messageId)
        runCurrent()
        assertEquals("sent", r.state.messages.getValue(failed.messageId).status)

        val other = msg("Again", status = "failed")
        r.messages.onEvent(other)
        r.backend.retryResult = { throw ApiException(409, "sms_reconcile_required") }
        r.messages.retry(other.messageId)
        runCurrent()
        assertEquals("Still checking with the Pixel. Try again in a moment.", r.state.notes[other.messageId])

        r.backend.retryResult = { throw ApiException(409, "sms_already_sent") }
        r.backend.getResult = { other.copy(status = "sent", updatedAt = "2026-12-10T21:07:00Z") }
        r.messages.retry(other.messageId)
        runCurrent()
        assertEquals("sent", r.state.messages.getValue(other.messageId).status)
        assertNull(r.state.notes[other.messageId])

        val third = msg("Third", status = "failed")
        r.messages.onEvent(third)
        r.backend.retryResult = { throw IOException("down") }
        r.messages.retry(third.messageId)
        runCurrent()
        assertEquals(Messages.OFFLINE_NOTE, r.state.notes[third.messageId])
        assertTrue(r.state.busy.isEmpty())
    }

    // ---- push, unread, sign-out ----

    @Test
    fun aPushFetchesTheMessageAndNotifiesOnceUnlessItsConversationIsOnScreen() = runTest {
        val r = Rig(this, self)
        r.backend.pages = { page() }
        r.messages.refresh()
        runCurrent()
        val m = msg("Are you free?", direction = "inbound", at = "2026-12-10T21:06:00Z")
        r.backend.getResult = { m }
        r.messages.onPush(m.messageId)
        r.messages.onPush(m.messageId)
        runCurrent()
        assertEquals(listOf("show $peer"), r.notifier.shown)
        assertEquals(1, r.state.unread)
        // The notifier asks again before it posts: opening the conversation meanwhile stops it.
        assertTrue(r.notifier.stillWanted())
        r.messages.foreground = true
        r.messages.setVisible("+31687654321")
        assertTrue("another conversation is open", r.notifier.stillWanted())
        r.messages.setVisible(peer)
        assertFalse(r.notifier.stillWanted())
        r.messages.setVisible(null)
        assertTrue(r.notifier.stillWanted())

        val m2 = msg("Still there?", direction = "inbound", at = "2026-12-10T21:07:00Z")
        r.backend.getResult = { m2 }
        r.messages.setVisible(peer)
        assertEquals(0, r.state.unread)
        r.messages.onPush(m2.messageId)
        runCurrent()
        assertEquals("on screen: no notification, and it's read", listOf("show $peer"), r.notifier.shown)
        assertEquals(0, r.state.unread)
        assertEquals(Instant.parse("2026-12-10T21:07:00Z"), r.marks.readUpTo[peer])

        r.backend.getResult = { throw IOException("down") }
        r.messages.onPush(id())
        runCurrent()
        assertEquals("unknown", r.notifier.shown.last())
    }

    @Test
    fun signOutForgetsEverything() = runTest {
        val r = Rig(this, self)
        r.messages.onEvent(msg("x"))
        r.backend.sendResult = { _, _, _ -> throw IOException("timeout") }
        r.messages.send(peer, "y")
        runCurrent()
        r.messages.clear()
        assertTrue(r.state.messages.isEmpty())
        assertTrue(r.state.pending.isEmpty())
        assertNull(r.state.baseline)
        assertEquals("cancelAll", r.notifier.shown.last())
    }

    @Test
    fun signOutDropsInFlightPushAndLoadResults() = runTest {
        val r = Rig(this, self)
        val gate = CompletableDeferred<Unit>()
        val incoming = msg("Late arrival", direction = "inbound", at = "2026-12-10T21:08:00Z")
        r.backend.getResult = { gate.await(); incoming }
        r.messages.onPush(incoming.messageId)
        runCurrent()
        r.messages.clear()
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.state.messages.isEmpty())
        assertEquals(listOf("cancelAll"), r.notifier.shown)
    }

    @Test
    fun repeatedCursorStopsPagingWithoutLooping() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T20:00:00Z")
        r.backend.pages = { page(a, next = "same-cursor") }
        r.messages.refresh()
        runCurrent()
        assertEquals(2, r.backend.log.size)
        assertEquals(1, r.state.messages.size)
    }

    // ---- deletes ----

    @Test
    fun aRefreshDropsWhatTheOtherPhoneDeletedAlsoOnOlderPages() = runTest {
        val r = Rig(this, self)
        val oldest = msg("oldest", direction = "inbound", at = "2026-11-20T10:00:00Z")
        val ancient = msg("ancient", direction = "inbound", at = "2026-11-01T10:00:00Z")
        val old = msg("old", direction = "inbound", at = "2026-12-01T10:00:00Z")
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val gone = msg("gone", direction = "inbound", at = "2026-12-10T20:00:00Z")
        val b = msg("b", direction = "inbound", at = "2026-12-10T21:00:00Z")
        r.backend.pages = { before -> if (before == null) page(b, gone, a, next = "c1") else page(old, oldest) }
        r.messages.refresh()
        runCurrent()
        assertEquals(5, r.state.messages.size)

        // Deleted on the iPhone while this phone's stream was down: one on the newest page, one further back.
        r.backend.log.clear()
        r.backend.pages = { before ->
            when (before) {
                null -> page(b, a, next = "c1")
                // Only the oldest held's own moment: one from the same moment may still be on the next page.
                "c1" -> page(oldest, next = "c2")
                "c2" -> page(ancient, next = "c3")
                else -> error("read past the oldest held")
            }
        }
        r.messages.refresh()
        runCurrent()
        assertEquals(
            listOf("GET list limit=100 before=null", "GET list limit=200 before=c1", "GET list limit=200 before=c2"),
            r.backend.log,
        )
        assertEquals(setOf(ancient.messageId, oldest.messageId, a.messageId, b.messageId), r.state.messages.keys)
    }

    @Test
    fun missedDeletesClearOnlyTheAffectedAlertAndStopLateLookups() = runTest {
        val r = Rig(this, self)
        val old = msg("old", direction = "inbound")
        val fresh = msg("fresh", direction = "inbound")
        r.messages.onEvent(old)
        r.backend.getResult = { fresh }
        r.messages.onPush(fresh.messageId)
        runCurrent()
        r.backend.pages = { page(fresh) }
        r.messages.refresh()
        runCurrent()
        assertTrue(r.notifier.cancelled.isEmpty())
        assertTrue(r.notifier.stillWanted())

        r.backend.pages = { page() }
        r.messages.refresh()
        runCurrent()
        assertEquals(listOf(peer), r.notifier.cancelled)
        assertFalse(r.notifier.stillWanted())
    }

    @Test
    fun aDelayedPushCannotRestoreADeletedMessageOrShowAPhantomNotification() = runTest {
        val r = Rig(this, self)
        val text = msg("old", direction = "inbound")
        val response = CompletableDeferred<SmsMessage>()
        r.backend.getResult = { response.await() }
        r.messages.onPush(text.messageId)
        runCurrent()
        r.messages.drop(listOf(text.messageId))
        response.complete(text)
        runCurrent()
        r.backend.getResult = { throw ApiException(404, "not_found") }
        r.messages.onPush(text.messageId)
        runCurrent()
        assertTrue(r.state.messages.isEmpty())
        assertTrue(r.notifier.shown.isEmpty())
    }

    @Test
    fun aRefreshThatFindsAnEmptyInboxDropsEverything() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val b = msg("b", direction = "inbound", at = "2026-12-10T21:00:00Z")
        r.backend.pages = { page(b, a) }
        r.messages.refresh()
        runCurrent()
        assertEquals(2, r.state.messages.size)
        r.backend.pages = { page() }
        r.messages.refresh()
        runCurrent()
        assertTrue(r.state.messages.isEmpty())
    }

    @Test
    fun aRefreshThatReadsEveryPageLetsTheDeletesForgetWhatIsGone() = runTest {
        val loads = mutableListOf<Int>()
        val backend = FakeBackend(self)
        val messages = Messages(this, { backend }, FakeMarks(), onFullLoad = { loads += it.size })
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val b = msg("b", direction = "inbound", at = "2026-12-10T21:00:00Z")
        backend.pages = { page(b, a) }
        messages.refresh()
        runCurrent()
        backend.pages = { page(b, next = "c1") }
        messages.refresh()
        runCurrent()
        assertEquals("the second stopped short of the last page", listOf(2), loads)
        backend.pages = { before -> if (before == null) page(b, next = "c1") else page(a) }
        messages.refresh()
        runCurrent()
        assertEquals(listOf(2, 2), loads)
    }

    @Test
    fun aRefreshWhileALoadReadsLoadsOnceMoreAfterIt() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val b = msg("b", direction = "inbound", at = "2026-12-10T21:00:00Z")
        val gate = CompletableDeferred<Unit>()
        r.backend.pages = { gate.await(); page(b, a) }
        r.messages.refresh()
        r.messages.refresh() // before the first page is asked for: the same load
        runCurrent()
        assertEquals(1, r.backend.log.size)
        // The page was read before the iPhone deleted b; the stream comes back meanwhile.
        r.messages.refresh()
        r.messages.refresh() // folded into the one load that follows
        r.backend.pages = { page(a) }
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, r.backend.log.size)
        assertEquals(setOf(a.messageId), r.state.messages.keys)
        assertFalse(r.state.refreshing)
    }

    @Test
    fun aDeleteDuringALoadIsNotBroughtBackAndANewTextStays() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val b = msg("b", direction = "inbound", at = "2026-12-10T21:00:00Z")
        r.backend.pages = { page(b, a) }
        r.messages.refresh()
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        r.backend.pages = { gate.await(); page(b, a) }
        r.messages.refresh()
        runCurrent()
        // While the list is on its way: the other phone deletes b, and a new text comes in on the stream.
        r.messages.drop(listOf(b.messageId))
        val c = msg("c", direction = "inbound", at = "2026-12-10T22:00:00Z")
        r.messages.onEvent(c)
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf(a.messageId, c.messageId), r.state.messages.keys)
    }

    @Test
    fun pullToRefreshDuringALoadReadsAgainAfterTheSync() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val gate = CompletableDeferred<Unit>()
        r.backend.pages = { gate.await(); page() }
        r.messages.refresh()
        runCurrent()
        r.messages.pullToRefresh()
        runCurrent()
        r.backend.pages = { page(a) }
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("GET list limit=200 before=null", "POST sync", "GET list limit=100 before=null"), r.backend.log)
        assertEquals(setOf(a.messageId), r.state.messages.keys)
        assertFalse(r.state.refreshing)
    }

    @Test
    fun aRefreshThatFindsNothingNewKeepsTheSameList() = runTest {
        val r = Rig(this, self)
        val a = msg("a", direction = "inbound", at = "2026-12-10T19:00:00Z")
        r.backend.pages = { page(a.copy()) }
        r.messages.refresh()
        runCurrent()
        val before = r.state.messages
        r.messages.refresh()
        runCurrent()
        assertSame(before, r.state.messages)
    }

    @Test
    fun dropRemovesExactlyTheMessagesDeleted() = runTest {
        val r = Rig(this, self)
        val a1 = msg("a1", direction = "inbound", at = "2026-12-10T19:00:00Z")
        val a2 = msg("a2", direction = "inbound", at = "2026-12-10T20:00:00Z")
        val a3 = msg("a3", direction = "inbound", at = "2026-12-10T21:00:00Z")
        val other = msg("o", direction = "inbound", at = "2026-12-10T20:00:00Z", from = "+31687654321")
        r.backend.pages = { page(a3, a2, other, a1) }
        r.messages.refresh()
        runCurrent()

        r.messages.drop(listOf(other.messageId))
        assertFalse(other.messageId in r.state.messages)
        assertEquals(listOf("+31687654321"), r.notifier.cancelled)
        r.notifier.cancelled.clear()

        r.messages.drop(listOf(a1.messageId, a2.messageId))
        assertEquals(setOf(a3.messageId), r.state.messages.keys)
        assertEquals("its notification goes", listOf(peer), r.notifier.cancelled)
    }
}
