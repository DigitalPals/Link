package nl.digitalpals.link.store

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.DeletedEvent
import nl.digitalpals.link.api.HistoryDeleteRequest
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.SmsDeleteRequest
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.domain.DeleteKind
import nl.digitalpals.link.domain.DeleteRecord
import nl.digitalpals.link.domain.DeleteRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Swipe to delete: held for Undo, then committed and sent, against a fake API. Time is virtual. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletesTest {
    private val anna = "+31612345678"

    class FakeBackend : DeleteBackend {
        val sent = mutableListOf<Any>()
        var fail: Exception? = null
        override suspend fun deleteHistory(request: HistoryDeleteRequest) {
            fail?.let { throw it }
            sent += request
        }
        override suspend fun deleteSms(request: SmsDeleteRequest) {
            fail?.let { throw it }
            sent += request
        }
    }

    class MemoryRecords(var saved: List<DeleteRecord> = emptyList()) : DeleteRecords {
        override fun load() = saved
        override fun save(records: List<DeleteRecord>) { saved = records }
        override fun clear() { saved = emptyList() }
    }

    private class Rig(scope: TestScope, records: MemoryRecords = MemoryRecords(), var sms: List<SmsMessage> = emptyList()) {
        val backend = FakeBackend()
        val records = records
        val gone = mutableListOf<String>()
        var unauthorized = 0
        var keys = 0
        var online = true
        val deletes = Deletes(
            scope = scope,
            backend = { if (online) backend else null },
            records = records,
            knownSms = { sms },
            onGone = { kind, ids -> gone += "${kind.wire} ${ids.sorted()}" },
            onUnauthorized = { unauthorized++ },
            newKey = { "key-${++keys}" },
        )
        val state get() = deletes.state.value
    }

    private fun msg(id: String, at: String, peer: String = "+31612345678") =
        SmsMessage(id, "inbound", "received", peer, "Hi", createdAt = at, updatedAt = at)

    private fun entry(callId: String) =
        HistoryEntry(callId, "inbound", "missed", startedAt = "2026-12-10T20:00:00Z", endedAt = "2026-12-10T20:00:30Z")

    @Test
    fun aFoldedRowIsHiddenAtOnceAndSentAfterTheUndoTime() = runTest {
        val r = Rig(this)
        r.deletes.deleteCalls(listOf("c2", "c1", "c2"))
        assertEquals("2 calls deleted", r.state.undo?.text)
        assertEquals(setOf("c1", "c2"), r.state.hidden.historyIds)
        assertTrue("nothing is saved or sent while Undo shows", r.records.saved.isEmpty())

        advanceTimeBy(DeleteRules.UNDO_MS - 1)
        runCurrent()
        assertTrue(r.backend.sent.isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertNull(r.state.undo)
        assertEquals(listOf<Any>(HistoryDeleteRequest(listOf("c2", "c1"))), r.backend.sent)
        assertEquals(listOf("history [c1, c2]"), r.gone)
        assertTrue(r.records.saved.single().sent)
        assertEquals("hidden until the server no longer returns them", setOf("c1", "c2"), r.state.hidden.historyIds)

        // The server's list without them: the record is forgotten.
        r.deletes.loadedHistory(listOf(entry("c3")))
        assertTrue(r.records.saved.isEmpty())
        assertTrue(r.state.hidden.empty)
    }

    @Test
    fun undoBringsItBackWithoutTheServer() = runTest {
        val r = Rig(this)
        r.online = false
        r.deletes.deleteMessage("m1")
        assertEquals("Message deleted", r.state.undo?.text)
        r.deletes.undo()
        assertNull(r.state.undo)
        assertTrue(r.state.hidden.empty)
        advanceTimeBy(DeleteRules.UNDO_MS * 2)
        runCurrent()
        assertTrue(r.backend.sent.isEmpty())
        assertTrue(r.records.saved.isEmpty())
    }

    @Test
    fun leavingTheScreenOrAnotherDeleteCommitsAtOnce() = runTest {
        val r = Rig(this)
        r.deletes.deleteMessage("m1")
        r.deletes.deleteCalls(listOf("c1"))
        runCurrent()
        assertEquals("the first went when the second started", listOf<Any>(SmsDeleteRequest(messageIds = listOf("m1"))), r.backend.sent)
        assertEquals("Call deleted", r.state.undo?.text)
        r.deletes.commitNow()
        runCurrent()
        assertNull(r.state.undo)
        assertEquals(2, r.backend.sent.size)
        // Its timer has nothing left to do.
        advanceTimeBy(DeleteRules.UNDO_MS * 2)
        runCurrent()
        assertEquals(2, r.backend.sent.size)
    }

    @Test
    fun withoutAnAnswerItStaysHiddenAndIsSentAgainLater() = runTest {
        val r = Rig(this)
        r.backend.fail = IOException("no route")
        r.deletes.deleteCalls(listOf("c1"))
        r.deletes.commitNow()
        runCurrent()
        assertFalse(r.records.saved.single().sent)
        assertEquals(setOf("c1"), r.state.hidden.historyIds)
        assertTrue(r.gone.isEmpty())
        // An unsent record outlives a list that still holds its ids.
        r.deletes.loadedHistory(listOf(entry("c1")))
        assertEquals(1, r.records.saved.size)

        // The next run of the app reads it back and sends it at the next refresh.
        val again = Rig(this, MemoryRecords(r.records.saved))
        assertEquals(setOf("c1"), again.state.hidden.historyIds)
        again.deletes.retry()
        runCurrent()
        assertEquals(listOf<Any>(HistoryDeleteRequest(listOf("c1"))), again.backend.sent)
        assertTrue(again.records.saved.single().sent)
    }

    @Test
    fun anOlderServerKeepsItOnThisPhoneOnly() = runTest {
        val r = Rig(this)
        r.backend.fail = ApiException(404, "not_found")
        r.deletes.deleteMessage("m1")
        r.deletes.commitNow()
        runCurrent()
        val rec = r.records.saved.single()
        assertTrue(rec.sent && rec.localOnly)
        assertEquals(setOf("m1"), r.state.hidden.smsIds)
        // Not sent again.
        r.backend.fail = null
        r.deletes.retry()
        runCurrent()
        assertTrue(r.backend.sent.isEmpty())
        // Pruned once the old server no longer returns it (e.g. after its 90 days).
        r.deletes.loadedSms(listOf(msg("m1", "2026-12-10T20:00:00Z")))
        assertEquals(1, r.records.saved.size)
        r.deletes.loadedSms(emptyList())
        assertTrue(r.records.saved.isEmpty())
    }

    @Test
    fun aSignedOutPhoneSaysSoAndSignOutForgetsEverything() = runTest {
        val r = Rig(this)
        r.backend.fail = ApiException(401, "unauthorized")
        r.deletes.deleteCalls(listOf("c1"))
        r.deletes.commitNow()
        runCurrent()
        assertEquals(1, r.unauthorized)
        r.deletes.deleteMessage("m1")
        r.deletes.clear()
        assertNull(r.state.undo)
        assertTrue(r.state.hidden.empty)
        assertTrue(r.records.saved.isEmpty())
    }

    @Test
    fun aConversationIsSentAsTheIdsOnThePhoneAtTheSwipe() = runTest {
        val bob = "+31687654321"
        val r = Rig(this, sms = listOf(msg("m1", "2026-12-10T20:00:00Z"), msg("m2", "2026-12-10T21:00:00Z"), msg("b1", "2026-12-10T20:30:00Z", bob)))
        r.deletes.deleteConversation(anna)
        assertEquals("Conversation deleted", r.state.undo?.text)
        assertEquals(setOf("m1", "m2"), r.state.hidden.smsIds)
        assertTrue(r.state.hidden.smsPeers.isEmpty())
        assertFalse("one this phone hasn't loaded isn't deleted, so it isn't hidden", r.state.hidden.hides(msg("m9", "2026-12-01T00:00:00Z")))
        r.deletes.commitNow()
        runCurrent()
        assertEquals(listOf<Any>(SmsDeleteRequest(messageIds = listOf("m1", "m2"))), r.backend.sent)
        assertEquals(listOf("sms [m1, m2]"), r.gone)
    }

    @Test
    fun aConversationSentLateNeverTakesATextThatCameAfterTheSwipe() = runTest {
        val r = Rig(this, sms = listOf(msg("m1", "2026-12-10T20:00:00Z"), msg("m2", "2026-12-10T21:00:00Z")))
        r.backend.fail = IOException("no route")
        r.deletes.deleteConversation(anna)
        r.deletes.commitNow()
        runCurrent()
        assertFalse(r.records.saved.single().sent)
        // A new text from Anna, and on the next run of the app the delete goes out at last.
        r.sms = r.sms + msg("m3", "2026-12-11T08:00:00Z")
        val again = Rig(this, MemoryRecords(r.records.saved), sms = r.sms)
        again.deletes.retry()
        runCurrent()
        assertEquals(listOf<Any>(SmsDeleteRequest(messageIds = listOf("m1", "m2"))), again.backend.sent)
        assertFalse(again.state.hidden.hides(msg("m3", "2026-12-11T08:00:00Z")))
        assertEquals(listOf("sms [m1, m2]"), again.gone)
    }

    @Test
    fun anOlderBuildsUnsentConversationDeleteSendsOnlyItsRecordedIds() = runTest {
        val legacy = DeleteRecord("old", DeleteKind.SMS.wire, listOf("m1", "m2"), peer = anna, upTo = "2026-12-10T21:00:00Z")
        val sentLegacy = DeleteRecord("done", DeleteKind.SMS.wire, listOf("m5"), peer = "+31687654321", upTo = "2026-12-10T21:00:00Z", sent = true)
        val records = MemoryRecords(listOf(legacy, sentLegacy))
        // Nothing newer of Anna's on this phone: an older build would have deleted by peer here.
        val r = Rig(this, records, sms = listOf(msg("m1", "2026-12-10T20:00:00Z")))
        assertEquals("rewritten on disk at once", listOf(legacy.copy(peer = null, upTo = null), sentLegacy), records.saved)
        assertFalse("an unloaded one of Anna's from before shows", r.state.hidden.hides(msg("m0", "2026-12-01T00:00:00Z")))
        r.deletes.retry()
        runCurrent()
        assertEquals(listOf<Any>(SmsDeleteRequest(messageIds = listOf("m1", "m2"))), r.backend.sent)
        assertEquals(listOf("sms [m1, m2]"), r.gone)
        assertTrue(records.saved.all { it.sent })
    }

    @Test
    fun theOtherPhonesDeleteIsDroppedAndKeptHidden() = runTest {
        val r = Rig(this)
        r.deletes.onServerDeleted(DeletedEvent("history", listOf("c7", "c8")))
        assertEquals(listOf("history [c7, c8]"), r.gone)
        assertEquals(setOf("c7", "c8"), r.state.hidden.historyIds)
        assertTrue(r.records.saved.single().sent)
        // Its own delete coming back adds nothing; an unknown kind is ignored.
        r.deletes.onServerDeleted(DeletedEvent("history", listOf("c7")))
        r.deletes.onServerDeleted(DeletedEvent("contacts", listOf("x")))
        assertEquals(1, r.records.saved.size)
        assertTrue(r.backend.sent.isEmpty())
    }

    @Test
    fun theFileKeepsRecordsBetweenRuns() {
        val dir = Files.createTempDirectory("deletes").toFile()
        try {
            val file = DeleteFile(File(dir, "deletes.json"))
            assertEquals(emptyList<DeleteRecord>(), file.load())
            val records = listOf(DeleteRecord("k", DeleteKind.SMS.wire, listOf("m1"), peer = anna, upTo = "2026-12-10T21:00:00Z"))
            file.save(records)
            assertEquals(records, DeleteFile(File(dir, "deletes.json")).load())
            File(dir, "deletes.json").writeText("not json")
            assertEquals(emptyList<DeleteRecord>(), file.load())
            file.save(emptyList())
            assertFalse(File(dir, "deletes.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
