package nl.digitalpals.link.domain

import java.io.IOException
import java.time.Instant
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.SmsDeleteRequest
import nl.digitalpals.link.api.SmsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The swipe-to-delete rules: what is hidden, what is sent, and when a record is forgotten. */
class DeleteRulesTest {
    private val anna = "+31612345678"
    private val bob = "+31687654321"

    private var n = 0
    private fun id(): String = "00000000-0000-4000-8000-%012d".format(++n)

    private fun msg(peer: String, at: String, messageId: String = id()) =
        SmsMessage(messageId, "inbound", "received", peer, "Hi", createdAt = at, updatedAt = at)

    private fun entry(callId: String) =
        HistoryEntry(callId, "inbound", "missed", startedAt = "2026-12-10T20:00:00Z", endedAt = "2026-12-10T20:00:30Z")

    @Test
    fun hiddenCoversCallsMessagesAndConversationsUpToTheirTime() {
        val a1 = msg(anna, "2026-12-10T20:00:00Z")
        val a2 = msg(anna, "2026-12-10T21:00:00Z")
        val aLater = msg(anna, "2026-12-10T22:00:00Z")
        val b = msg(bob, "2026-12-10T20:30:00Z")
        val records = listOf(
            DeleteRecord("k1", "history", listOf("c1", "c2")),
            DeleteRules.conversation("k2", anna, listOf(a1, a2, b)),
            DeleteRecord("k3", "sms", listOf(b.messageId)),
            DeleteRecord("k4", "something-new", listOf("x")),
        )
        val hidden = DeleteRules.hidden(records)
        assertEquals(setOf("c1", "c2"), hidden.historyIds)
        assertEquals(listOf("c3"), hidden.history(listOf(entry("c1"), entry("c3"), entry("c2"))).map { it.callId })
        // Anna's messages up to the swipe go; the one that came after stays, as does nothing of Bob's but the one deleted.
        val shown = hidden.sms(listOf(a1, a2, aLater, b).associateBy { it.messageId })
        assertEquals(setOf(aLater.messageId), shown.keys)
        assertTrue(DeleteRules.hidden(emptyList()).empty)
    }

    @Test
    fun aConversationHoldsOnlyTheIdsOnThePhoneAtTheSwipe() {
        val a1 = msg(anna, "2026-12-10T20:00:00Z")
        val b = msg(bob, "2026-12-10T20:30:00Z")
        val r = DeleteRules.conversation("k", anna, listOf(a1, b))
        assertEquals(DeleteRecord("k", "sms", listOf(a1.messageId)), r)
        val hidden = DeleteRules.hidden(listOf(r))
        assertTrue(hidden.hides(a1))
        assertFalse("not loaded at the swipe: not deleted, so not hidden", hidden.hides(msg(anna, "2026-12-01T00:00:00Z")))
        assertFalse(hidden.hides(msg(anna, "2026-12-11T09:00:01Z")))
        assertEquals(emptyList<String>(), DeleteRules.conversation("k", anna, emptyList()).ids)
    }

    @Test
    fun aFoldedRowSendsEveryCallInPiecesOf200() {
        val ids = (1..450).map { "c$it" }
        val reqs = DeleteRules.historyRequests(DeleteRecord("k", "history", ids + "c1"))
        assertEquals(listOf(200, 200, 50), reqs.map { it.callIds.size })
        assertEquals(ids, reqs.flatMap { it.callIds })
    }

    @Test
    fun aConversationIsSentAsItsExactIdsNeverByPeer() {
        val a1 = msg(anna, "2026-12-10T20:00:00Z")
        val a2 = msg(anna, "2026-12-10T21:00:00Z")
        val r = DeleteRules.conversation("k", anna, listOf(a1, a2))
        assertEquals(listOf(SmsDeleteRequest(messageIds = listOf(a1.messageId, a2.messageId))), DeleteRules.smsRequests(r))

        // A record of an older build, by peer: still only its ids.
        val legacy = DeleteRecord("k", "sms", listOf(a1.messageId, a1.messageId), peer = anna, upTo = "2026-12-10T21:00:00Z")
        assertEquals(listOf(SmsDeleteRequest(messageIds = listOf(a1.messageId))), DeleteRules.smsRequests(legacy))
        assertEquals(emptyList<SmsDeleteRequest>(), DeleteRules.smsRequests(DeleteRecord("k", "sms", emptyList(), peer = anna, upTo = "2026-12-10T21:00:00Z")))

        val many = DeleteRecord("k", "sms", (1..1200).map { "m$it" })
        val reqs = DeleteRules.smsRequests(many)
        assertEquals(listOf(500, 500, 200), reqs.map { it.messageIds!!.size })
        assertTrue(reqs.all { it.peer == null })
    }

    @Test
    fun anOlderBuildsUnsentConversationKeepsOnlyItsIds() {
        val unsent = DeleteRecord("u", "sms", listOf("m1"), peer = anna, upTo = "2026-12-10T21:00:00Z")
        val sent = DeleteRecord("s", "sms", listOf("m2"), peer = bob, upTo = "2026-12-10T21:00:00Z", sent = true)
        val calls = DeleteRecord("h", "history", listOf("c1"))
        val plain = DeleteRecord("p", "sms", listOf("m3"))
        val out = DeleteRules.idsOnly(listOf(unsent, sent, calls, plain))
        assertEquals(listOf(unsent.copy(peer = null, upTo = null), sent, calls, plain), out)
        // The server already deleted by peer for the sent one: it stays hidden by peer until pruned.
        assertEquals(mapOf(bob to Instant.parse("2026-12-10T21:00:00Z")), DeleteRules.hidden(out).smsPeers)
        val untouched = listOf(sent, plain)
        assertTrue(DeleteRules.idsOnly(untouched) == untouched)
    }

    @Test
    fun failuresMapToWhatHappensNext() {
        assertEquals(DeleteOutcome.SIGNED_OUT, DeleteRules.outcome(ApiException(401, "unauthorized")))
        for (status in listOf(404, 400, 405, 413, 422)) {
            assertEquals("$status", DeleteOutcome.LOCAL_ONLY, DeleteRules.outcome(ApiException(status, "x")))
        }
        for (status in listOf(429, 500, 503, 403)) {
            assertEquals("$status", DeleteOutcome.RETRY, DeleteRules.outcome(ApiException(status, "x")))
        }
        assertEquals(DeleteOutcome.RETRY, DeleteRules.outcome(IOException("no route")))
    }

    @Test
    fun aSentRecordIsForgottenOnceTheServerNoLongerReturnsItsIds() {
        val sent = DeleteRecord("k1", "history", listOf("c1", "c2"), sent = true)
        val unsent = DeleteRecord("k2", "history", listOf("c3"))
        assertEquals(listOf(sent.copy(ids = listOf("c2")), unsent), DeleteRules.pruneHistory(listOf(sent, unsent), setOf("c2", "c3")))
        assertEquals(listOf(unsent), DeleteRules.pruneHistory(listOf(sent, unsent), setOf("c3")))

        val a1 = msg(anna, "2026-12-10T20:00:00Z")
        val a2 = msg(anna, "2026-12-10T21:00:00Z")
        val conv = DeleteRules.conversation("k3", anna, listOf(a1, a2)).copy(sent = true)
        // The list still holds one of Anna's from before: the conversation stays hidden.
        assertEquals(listOf(conv.copy(ids = listOf(a1.messageId))), DeleteRules.pruneSms(listOf(conv), listOf(a1)))
        // Only a newer one of Anna's: nothing of the delete is left.
        assertEquals(emptyList<DeleteRecord>(), DeleteRules.pruneSms(listOf(conv), listOf(msg(anna, "2026-12-11T08:00:00Z"))))
        // A record of another kind is left alone.
        assertEquals(listOf(sent), DeleteRules.pruneSms(listOf(sent), emptyList()))
    }

    @Test
    fun aConversationStaysWhileAnyOfItsMessagesUpToItsTimeComesBack() {
        val upTo = Instant.parse("2026-12-10T21:00:00Z")
        val a1 = msg(anna, "2026-12-10T20:00:00Z")
        val a2 = msg(anna, "2026-12-10T21:00:00Z")
        // Sent conversation deletes of an older build (by peer).
        val annaConv = DeleteRecord("ka", "sms", listOf(a1.messageId, a2.messageId), sent = true, peer = anna, upTo = upTo.toString())
        val bobConv = DeleteRecord("kb", "sms", listOf("b-old"), sent = true, peer = bob, upTo = upTo.toString())
        // Many messages per peer, newest first and in no order: only the oldest decides.
        val returned = listOf(
            msg(anna, "2026-12-11T09:00:00Z"),
            msg(bob, "2026-12-11T10:00:00Z"),
            msg(anna, "2026-12-11T08:00:00Z"),
            msg(bob, "not a time"),
            // Anna's one from exactly the delete's time, in the middle of the list.
            msg(anna, "2026-12-10T21:00:00Z", messageId = a2.messageId),
            msg(bob, "2026-12-12T07:00:00Z"),
            msg(anna, "2026-12-12T07:00:00Z"),
        )
        assertEquals(
            listOf(annaConv.copy(ids = listOf(a2.messageId))),
            DeleteRules.pruneSms(listOf(annaConv, bobConv), returned),
        )
        // Against the rule as first written (every message checked for every record).
        val random = java.util.Random(7)
        repeat(200) {
            val messages = List(random.nextInt(30)) {
                val peer = if (random.nextBoolean()) anna else bob
                val at = if (random.nextInt(20) == 0) "garbage" else Instant.parse("2026-12-10T20:30:00Z").plusSeconds(random.nextInt(7200).toLong() - 3600).toString()
                msg(peer, at, messageId = "m${random.nextInt(40)}")
            }
            val records = List(random.nextInt(5)) { i ->
                val peer = if (random.nextBoolean()) anna else if (random.nextBoolean()) bob else null
                DeleteRecord(
                    "k$i", if (random.nextInt(4) == 0) "history" else "sms", List(random.nextInt(4)) { "m${random.nextInt(40)}" },
                    sent = random.nextInt(4) != 0, peer = peer,
                    upTo = if (random.nextInt(5) == 0) null else Instant.parse("2026-12-10T20:30:00Z").plusSeconds(random.nextInt(3600).toLong() - 1800).toString(),
                )
            }
            assertEquals(pruneSmsAsFirstWritten(records, messages), DeleteRules.pruneSms(records, messages))
        }
    }

    /** DeleteRules.pruneSms as it was before it went to one pass (O(records × messages)). */
    private fun pruneSmsAsFirstWritten(records: List<DeleteRecord>, returned: Collection<SmsMessage>): List<DeleteRecord> {
        val ids = returned.mapTo(HashSet()) { it.messageId }
        val parse = { s: String? -> s?.let { runCatching { Instant.parse(it) }.getOrNull() } }
        return records.mapNotNull { r ->
            if (r.deleteKind != DeleteKind.SMS || !r.sent) return@mapNotNull r
            val left = r.ids.filter { it in ids }
            val upTo = parse(r.upTo)
            val peerLeft = r.peer != null && upTo != null &&
                returned.any { it.peer == r.peer && !(parse(it.createdAt)?.isAfter(upTo) ?: true) }
            when {
                peerLeft -> r.copy(ids = left)
                left.isEmpty() -> null
                else -> r.copy(ids = left, peer = null, upTo = null)
            }
        }
    }

    @Test
    fun theOldestSentRecordsGoFirstAndUnsentOnesStay() {
        val unsent = DeleteRecord("u", "sms", listOf("m"))
        val sent = (1..DeleteRules.MAX_RECORDS).map { DeleteRecord("s$it", "history", listOf("c$it"), sent = true) }
        val capped = DeleteRules.capped(listOf(unsent) + sent + DeleteRecord("new", "history", listOf("c0")))
        assertEquals(DeleteRules.MAX_RECORDS, capped.size)
        assertEquals("u", capped.first().key)
        assertFalse(capped.any { it.key == "s1" })
        assertEquals("new", capped.last().key)
    }

    @Test
    fun theUndoTextSaysWhatWent() {
        assertEquals("Call deleted", DeleteRules.undoText(DeleteKind.HISTORY, 1, false))
        assertEquals("3 calls deleted", DeleteRules.undoText(DeleteKind.HISTORY, 3, false))
        assertEquals("Message deleted", DeleteRules.undoText(DeleteKind.SMS, 1, false))
        assertEquals("Conversation deleted", DeleteRules.undoText(DeleteKind.SMS, 0, true))
    }

    @Test
    fun aRecordNeverPrintsItsPeer() {
        val r = DeleteRecord("k", "sms", emptyList(), peer = anna, upTo = "2026-12-10T21:00:00Z")
        assertFalse(r.toString().contains("612345678"))
        assertFalse(SmsDeleteRequest(peer = anna).toString().contains("612345678"))
    }

    @Test
    fun aLoadOnlyShowsDeletesWithinWhatItCovers() {
        val old = msg(anna, "2026-12-01T10:00:00Z")
        val sameMoment = msg(bob, "2026-12-10T20:00:00Z")
        val a = msg(anna, "2026-12-10T20:00:00Z")
        val gone = msg(anna, "2026-12-10T20:30:00Z")
        val b = msg(bob, "2026-12-10T21:00:00Z")
        val newestGone = msg(bob, "2026-12-10T21:30:00Z")
        val arrived = msg(bob, "2026-12-10T22:00:00Z")
        val held = listOf(old, sameMoment, a, gone, b, newestGone, arrived)
        val before = setOf(old, sameMoment, a, gone, b, newestGone).mapTo(HashSet()) { it.messageId }
        // The newest pages down to a: gone and the newest one went. old is on a later page, the one from
        // a's very moment may be too, and arrived came during the load.
        assertEquals(setOf(gone.messageId, newestGone.messageId), SmsRules.missingFromLoad(before, held, listOf(b, a), complete = false))
        // Every page: old went too.
        assertEquals(
            setOf(old.messageId, sameMoment.messageId, gone.messageId, newestGone.messageId),
            SmsRules.missingFromLoad(before, held, listOf(b, a), complete = true),
        )
        assertEquals(emptySet<String>(), SmsRules.missingFromLoad(before, held, emptyList(), complete = false))
        // An empty inbox: everything held went.
        assertEquals(before, SmsRules.missingFromLoad(before, held, emptyList(), complete = true))
    }

    @Test
    fun aRefreshReadsOnUntilItPassesTheOldestHeld() {
        val held = listOf(msg(anna, "2026-12-10T20:00:00Z"), msg(bob, "not a time"), msg(anna, "2026-12-10T21:00:00Z"))
        val oldest = SmsRules.oldestMillis(held)
        assertEquals(Instant.parse("2026-12-10T20:00:00Z").toEpochMilli(), oldest)
        assertTrue(SmsRules.reaches(listOf(msg(anna, "2026-12-10T19:59:59Z")), oldest))
        assertFalse("the same moment may go on on the next page", SmsRules.reaches(listOf(msg(anna, "2026-12-10T20:00:00Z")), oldest))
        assertFalse(SmsRules.reaches(listOf(msg(anna, "garbage")), oldest))
        assertTrue("nothing held: the first page is enough", SmsRules.reaches(emptyList(), null))
    }
}
