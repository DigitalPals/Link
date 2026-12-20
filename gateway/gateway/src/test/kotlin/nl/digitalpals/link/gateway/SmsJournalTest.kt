package nl.digitalpals.link.gateway

import java.io.IOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.contract.*
import org.junit.Assert.*
import org.junit.Test

class SmsJournalTest {
    private val command = checkNotNull(decode<SmsCommand>(fixture("sms-command")))
    private val claim = checkNotNull(decode<Claim>(fixture("claim")))
    private val pin = checkNotNull(decode<Invitation>(fixture("invitation"))).pin
    private val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name.json")).readText().trimEnd().encodeToByteArray()

    private class Disk : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        var failRead = false
        var failWrite = false
        override fun read(): ByteArray? {
            if (failRead) throw IOException()
            check(data != null || key == null)
            return data
        }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) key = KeyGenerator.getInstance("AES").generateKey()
            return key
        }
        override fun replace(bytes: ByteArray) {
            data = bytes
            if (failWrite) throw IOException()
        }
        override fun erase() { key = null; data = null }
    }

    private val disk = Disk()
    private val journal get() = SmsJournal(disk)
    private var calls = 0
    private var submitted = emptyList<PartCallbacks>()
    private val native = object : NativeSms {
        override fun divide(subscription: Int, text: String): List<String> {
            check(subscription == pair.subscription)
            return listOf(text.take(10), text.drop(10))
        }
        override fun submit(subscription: Int, recipient: String, parts: List<String>, callbacks: List<PartCallbacks>, authorized: () -> Boolean) {
            check(subscription == pair.subscription && recipient == command.recipient() && parts.joinToString("") == command.text())
            calls++
            submitted = callbacks
        }
    }

    private fun dispatch() = journal.dispatch(pair, command, native) { true }
    private fun result() = journal.pending(pair).filterIsInstance<SmsResult>().single()

    @Test fun theWizardsTestSeesSendResultsAndReceiptsLinkStored() {
        TestEvidence.watch()
        try {
            journal.configure(pair, true)
            dispatch()
            journal.callback(pair, submitted[0].sent, send = SmsSend.sent)
            journal.callback(pair, submitted[1].sent, send = SmsSend.sent)
            assertEquals(TestEvidence.Result.worked, TestEvidence.snapshot().textOut.result)
            journal.receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "+31612345678", "made-up")), 1)
            assertEquals(TestEvidence.Result.received, TestEvidence.snapshot().textIn.result)
            val incoming = journal.pending(pair).filterIsInstance<SmsIncoming>().single()
            journal.acknowledge(pair, incoming)
            assertEquals(TestEvidence.Result.worked, TestEvidence.snapshot().textIn.result)
            assertFalse(TestEvidence.snapshot().toString().contains("made-up"))
        } finally { TestEvidence.stop() }
    }

    @Test fun outOfOrderCallbacksAcrossRestartsAndLostAcknowledgements() {
        journal.configure(pair, true)
        dispatch()
        val early = result()
        val (a, b) = submitted
        assertEquals(4, setOf(a.sent, a.delivered, b.sent, b.delivered).size)
        journal.callback(pair, b.delivered, delivery = SmsDelivery.delivered)
        journal.callback(pair, a.sent, send = SmsSend.sent)
        journal.callback(pair, a.sent, send = SmsSend.failed)
        journal.callback(pair, b.delivered, send = SmsSend.sent)
        assertEquals(SmsSend.uncertain, result().send)
        journal.callback(pair, b.sent, send = SmsSend.sent)
        journal.acknowledge(pair, early)
        assertEquals(SmsSend.sent, result().send)
        assertEquals(SmsDelivery.unknown, result().delivery)
        journal.callback(pair, a.delivered, delivery = SmsDelivery.failed)
        val sent = result()
        assertEquals(SmsDelivery.failed, sent.delivery)
        assertEquals(SmsSend.sent, sent.send)
        journal.acknowledge(pair, sent)
        assertTrue(journal.pending(pair).isEmpty())
        dispatch()
        assertEquals(SmsDelivery.failed, result().delivery)
        val other = checkNotNull(decode<SmsCommand>(fixture("sms-command").decodeToString()
            .replace("KzMxNjEyMzQ1Njc4", "KzMxNjEyMzQ1Njc5").encodeToByteArray()))
        assertTrue(runCatching { journal.dispatch(pair, other, native) { true } }.isFailure)
        assertEquals(1, calls)
        for (private in listOf(a.sent, b.sent, command.id, command.text(), command.recipient())) {
            assertFalse(disk.data!!.decodeToString().contains(private))
        }
    }

    @Test fun lateDeliveryDisputesRefusalEvenAcrossAnAcknowledgement() {
        for (report in listOf(SmsDelivery.delivered, SmsDelivery.failed)) {
            for (order in listOf("early", "late", "acknowledged")) {
                disk.erase()
                journal.configure(pair, true)
                dispatch()
                val (first, last) = submitted
                journal.callback(pair, first.sent, send = SmsSend.failed)
                fun delivery() = journal.callback(pair, first.delivered, delivery = report)
                if (order == "early") delivery()
                journal.callback(pair, last.sent, send = SmsSend.failed)
                if (order != "early") {
                    val refusal = result()
                    assertEquals(SmsSend.failed, refusal.send)
                    if (order == "acknowledged") journal.acknowledge(pair, refusal)
                    delivery()
                    if (order == "late") journal.acknowledge(pair, refusal)
                }
                delivery()
                assertEquals(SmsSend.uncertain, result().send)
                assertEquals(SmsDelivery.unknown, result().delivery)
                val before = calls
                dispatch()
                assertEquals(before, calls)
                assertEquals(SmsSend.uncertain, result().send)
            }
        }
    }

    @Test fun dispatchStopsOnStorageFailureOrLossOfEligibility() {
        journal.configure(pair, true)
        disk.failRead = true
        assertTrue(runCatching { dispatch() }.isFailure)
        disk.failRead = false
        disk.failWrite = true
        assertTrue(runCatching { dispatch() }.isFailure)
        disk.failWrite = false
        dispatch()
        assertEquals(SmsSend.uncertain, result().send)
        disk.data!![16]++
        assertTrue(runCatching { dispatch() }.isFailure)
        disk.data = null
        assertTrue(runCatching { journal.configure(pair, true) }.isFailure)
        disk.erase()
        journal.configure(pair, true)
        var allowed = true
        journal.dispatch(pair, command, native) { allowed.also { allowed = false } }
        dispatch()
        assertEquals(0, calls)
    }

    @Test fun receiptReplayIsBoundToOriginalPdusAndSurvivesContentDeletion() {
        val parts = listOf(ReceivedPart(byteArrayOf(1), 1, "Link", "  東京\uD83C"),
            ReceivedPart(byteArrayOf(2), 1, "Link", "\uDF0E\r\n"))
        fun receive(time: Long, group: List<ReceivedPart> = parts) = journal.receive(pair, 7, "3gpp", group, time)
        journal.configure(pair, true)
        journal.receive(pair, 8, "3gpp", parts, 1)
        assertTrue(journal.pending(pair).isEmpty())
        receive(100)
        val first = journal.pending(pair).single() as SmsIncoming
        receive(101)
        val repeat = journal.pending(pair).single() as SmsIncoming
        assertTrue(first.id == repeat.id && repeat.received == 100L && repeat.text() == "  東京🌎\r\n")
        journal.acknowledge(pair, first)
        receive(103)
        assertTrue(journal.pending(pair).isEmpty())
        receive(104, listOf(ReceivedPart(byteArrayOf(3), 2, "Link", parts.first().text), parts.last()))
        assertFalse((journal.pending(pair).single() as SmsIncoming).id == first.id)
        assertTrue(runCatching { receive(105, parts + ReceivedPart(byteArrayOf(4), 2, "other", "x")) }.isFailure)
        val changed = Pairing(pair.host, pair.port, pin, Claim(claim.credential, command.id), 7, false, false)
        assertTrue(runCatching { journal.pending(changed) }.isFailure)
        journal.configure(pair, false)
        assertTrue(journal.pending(pair).isEmpty())
    }

    @Test fun waitingCoversTextsAndResultsWhetherOrNotTextsAreOn() {
        assertFalse(journal.waiting(pair))
        journal.configure(pair, true)
        assertFalse(journal.waiting(pair))
        journal.receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(9), 1, "+31612345678", "made-up text")), 1)
        assertTrue(journal.waiting(pair))
        val incoming = journal.pending(pair).filterIsInstance<SmsIncoming>().single()
        journal.configure(pair, false)
        assertTrue(journal.waiting(pair))
        journal.configure(pair, true)
        journal.acknowledge(pair, incoming)
        assertFalse(journal.waiting(pair))
        dispatch()
        assertTrue(journal.waiting(pair))
        journal.acknowledge(pair, result())
        assertFalse(journal.waiting(pair))
        disk.failRead = true
        assertTrue(runCatching { journal.waiting(pair) }.isFailure)
    }

    @Test fun cacheSkipsRedundantDecryptsAndFailsClosedOnTamperOrFailedWrite() {
        val j = SmsJournal(disk)
        j.configure(pair, true)
        assertEquals(0, j.decryptCount)
        j.receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "+31612345678", "hello")), 1)
        assertEquals(0, j.decryptCount)

        // Repeated reads on unchanged ciphertext reuse the cached ledger without decrypting.
        repeat(10) {
            assertTrue(j.waiting(pair))
            assertNull(j.dispute(pair))
            assertEquals(1, j.pending(pair).size)
        }
        assertEquals(0, j.decryptCount)

        // Fresh instance decrypts once, then caches subsequent reads.
        val fresh = SmsJournal(disk)
        repeat(5) { assertTrue(fresh.waiting(pair)) }
        assertEquals(1, fresh.decryptCount)

        // External write from another instance invalidates fresh's cache via ciphertext check.
        j.receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(2), 2, "+31612345678", "second")), 2)
        assertEquals(2, fresh.pending(pair).size)
        assertEquals(2, fresh.decryptCount)

        // Failed write never leaks dirty in-memory mutations into cache.
        val beforePending = fresh.pending(pair).size
        disk.failWrite = true
        assertTrue(runCatching {
            fresh.receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(3), 3, "+31612345678", "unsaved")), 3)
        }.isFailure)
        disk.failWrite = false
        // Disk.replace in this test overwrote data before throwing; restore valid snapshot via a clean save test.
        disk.erase()
        val safeDisk = object : PrivateStorage {
            var key: SecretKey? = null
            var data: ByteArray? = null
            var failWrite = false
            override fun read(): ByteArray? = data
            override fun key(create: Boolean): SecretKey? {
                if (create && key == null) key = KeyGenerator.getInstance("AES").generateKey()
                return key
            }
            override fun replace(bytes: ByteArray) {
                if (failWrite) throw IOException("write failed")
                data = bytes
            }
            override fun erase() { key = null; data = null }
        }
        val safeJournal = SmsJournal(safeDisk)
        safeJournal.configure(pair, true)
        safeDisk.failWrite = true
        assertTrue(runCatching {
            safeJournal.receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(4), 4, "+31612345678", "unsaved")), 4)
        }.isFailure)
        safeDisk.failWrite = false
        assertFalse("failed write must not leave unsaved receipt cached", safeJournal.waiting(pair))
        assertEquals(beforePending - 2, safeJournal.pending(pair).size)

        // In-place ciphertext tamper and key removal fail closed despite warm cache.
        assertFalse(safeJournal.waiting(pair))
        val priorDecrypts = safeJournal.decryptCount
        safeDisk.data!![16] = (safeDisk.data!![16].toInt() xor 1).toByte()
        assertTrue(runCatching { safeJournal.waiting(pair) }.isFailure)
        assertEquals(priorDecrypts, safeJournal.decryptCount)
        safeDisk.data!![16] = (safeDisk.data!![16].toInt() xor 1).toByte()
        assertFalse(safeJournal.waiting(pair))
        safeDisk.key = null
        assertTrue(runCatching { safeJournal.waiting(pair) }.isFailure)
    }
}
