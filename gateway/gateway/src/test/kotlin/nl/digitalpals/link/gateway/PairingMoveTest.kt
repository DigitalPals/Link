package nl.digitalpals.link.gateway

import java.io.IOException
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import nl.digitalpals.link.gateway.contract.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Moving a pairing and its text journal kept by 0.8.0 or 0.9.x to the storage that works from boot
 * (design 5.3): read with the old key, write with the new one and read back, only then erase the old.
 */
class PairingMoveTest {
    /** Behaves like the Android storage: a key without its file is refused, never read as empty. */
    private class Disk(val name: String) : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        var reads = 0
        var failRead = false
        var failKey = false
        var failWrite = false
        var corruptWrite = false
        var failErase = false
        override fun read(): ByteArray? {
            reads++
            if (failRead) throw IOException(name)
            check(data != null || key == null)
            return data
        }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) {
                if (failKey) throw KeyStoreException(name)
                key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
            return key
        }
        override fun replace(bytes: ByteArray) {
            if (failWrite) throw IOException(name)
            data = if (corruptWrite) bytes.copyOf().also { it[it.size - 1] = (it.last().toInt() xor 1).toByte() } else bytes
        }
        override fun erase() {
            if (failErase) throw IOException(name)
            key = null
            data = null
        }
    }

    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name.json")).readText().trimEnd()
    private val claim = checkNotNull(decode<Claim>(fixture("claim").encodeToByteArray()))
    private val pin = checkNotNull(decode<Invitation>(fixture("invitation").encodeToByteArray())).pin

    /** A record exactly as Link Gateway 0.8.0 wrote it: its JSON, its key and its label. */
    private val record080 = """{"host":"192.168.10.2","port":8443,"pin":"$pin","claim":{"credential":"${claim.credential}",""" +
        """"binding":"${claim.binding}"},"subscription":7,"pending":false,"changed":false,""" +
        """"recovery":{"automatic":true,"rootAudio":true}}"""

    private fun seal(disk: Disk, json: String, label: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, disk.key(true))
        cipher.updateAAD(label.encodeToByteArray())
        disk.replace(cipher.iv + cipher.doFinal(json.encodeToByteArray()))
    }

    private fun open(disk: Disk, label: String): String {
        val raw = checkNotNull(disk.data)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, disk.key, GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(label.encodeToByteArray())
        return cipher.doFinal(raw, 12, raw.size - 12).decodeToString()
    }

    private val old = Disk("pairing").also { seal(it, record080, "Link Gateway pairing v1") }
    private val new = Disk("pairing2")
    private val settings = MemorySettings()
    private var unlocked = true
    private var flagged = true
    private var erasedTexts = 0
    private fun store() = PairingStore(new, settings, KeptPairing(old, { unlocked }, { flagged })) { erasedTexts++ }

    private fun assertMoved(pair: Pairing?) {
        checkNotNull(pair)
        assertEquals(claim.binding, pair.claim.binding)
        assertEquals(7, pair.subscription)
        assertFalse(pair.pending || pair.changed)
        assertEquals(RecoveryOptions(), pair.recovery)
        // The new record: new key, new label, no choices in it. The old one is gone with its key.
        val moved = open(new, "Link Gateway pairing v2")
        assertFalse(moved.contains("recovery"))
        assertEquals(Json.parseToJsonElement(record080.replace(""","recovery":{"automatic":true,"rootAudio":true}""", "")),
            Json.parseToJsonElement(moved))
        assertNull(old.data)
        assertNull(old.key)
        assertNotNull(new.key)
        // Its choices became this Pixel's settings.
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true), settings.read())
        assertEquals(0, erasedTexts)
    }

    @Test fun aRecordFrom080MovesOnceAndKeepsItsChoices() {
        val store = store()
        assertMoved(store.read())
        // Reading again, in this process or the next, reads only the new record.
        val reads = old.reads
        assertMoved(store.read())
        assertMoved(store().read())
        assertEquals(reads, old.reads)
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true), store.options())
    }

    @Test fun aCrashAtEachStepLeavesTheOldRecordUntilTheMoveFinishes() {
        val steps = listOf<Pair<String, (Boolean) -> Unit>>(
            "reading the old record" to { old.failRead = it },
            "creating the new key" to { new.failKey = it },
            "writing the new record" to { new.failWrite = it },
            "reading the new record back" to { new.corruptWrite = it },
        )
        for ((step, fail) in steps) {
            val before = old.data!!.copyOf()
            fail(true)
            assertTrue(step, runCatching { store().read() }.isFailure)
            assertArrayEquals(step, before, old.data)
            assertNotNull(step, old.key)
            fail(false)
            // The next unlock tries again, also over a new key left without its record.
            assertMoved(store().read())
            // Start over for the next step: the old record as 0.8.0 left it, nothing new.
            new.erase()
            settings.write(RecoveryOptions())
            seal(old, record080, "Link Gateway pairing v1")
        }
        // The process ends right after Android created the new key: a key without its record.
        new.key(true)
        assertNull(new.data)
        assertMoved(store().read())
    }

    @Test fun aCrashWhileErasingTheOldRecordRetriesAndTheNewRecordWins() {
        old.failErase = true
        val store = store()
        val first = checkNotNull(store.read())
        assertNotNull(old.data)
        assertNotNull(new.data)
        old.failErase = false
        // Both exist: the new one wins and the old one is erased again.
        val again = checkNotNull(store().read())
        assertEquals(first.claim.binding, again.claim.binding)
        assertMoved(again)
    }

    @Test fun aMissingOldKeyIsUnreadableNeverEmptyUntilForgotten() {
        old.key = null
        val store = store()
        assertTrue(runCatching { store.read() }.isFailure)
        assertNotNull(old.data)
        assertNull(new.data)
        assertNull(new.key)
        // Forgetting clears both and the texts; this Pixel's choices stay.
        settings.write(RecoveryOptions(automatic = true))
        store.erase()
        assertNull(old.data)
        assertNull(store.read())
        assertEquals(1, erasedTexts)
        assertEquals(RecoveryOptions(automatic = true), store.options())
    }

    @Test fun beforeTheFirstUnlockOnlyTheNewRecordIsRead() {
        unlocked = false
        // A kept record may still wait: the pairing waits for the unlock, nothing is touched.
        assertThrows(PairingLocked::class.java) { store().read() }
        assertEquals(0, old.reads)
        flagged = false
        assertNull(store().read())
        assertEquals(0, old.reads)
        unlocked = true
        assertMoved(store().read())
        // After the move: a restart reads the new record before any unlock, never the old storage.
        unlocked = false
        flagged = true
        val reads = old.reads
        assertMoved(store().read())
        assertEquals(reads, old.reads)
    }

    @Test fun aPixelWithoutAKeptRecordStartsEmpty() {
        old.erase()
        val store = store()
        assertNull(store.read())
        assertEquals(RecoveryOptions(), store.options())
        // A new pairing goes to the new storage only.
        val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, true, false)
        store.write(pair, first = true)
        assertNotNull(new.data)
        assertNull(old.data)
        assertEquals(claim.binding, store().read()?.claim?.binding)
    }

    /** A record 0.8.0 saved for the retired supervised trial: no choices, and the trial's mark. */
    private val trial080 = """{"host":"192.168.10.2","port":8443,"pin":"$pin","claim":{"credential":"${claim.credential}",""" +
        """"binding":"${claim.binding}"},"subscription":7,"pending":false,"changed":false,"supervised":true}"""

    @Test fun aTrialRecordFrom080MovesAsAnOrdinaryPairing() {
        seal(old, trial080, "Link Gateway pairing v1")
        settings.write(RecoveryOptions(automatic = true))
        val pair = checkNotNull(store().read())
        assertEquals(claim.binding, pair.claim.binding)
        assertFalse(pair.pending || pair.changed)
        // The moved record drops the mark; this Pixel's own choices are untouched by it.
        val moved = open(new, "Link Gateway pairing v2")
        assertFalse(moved.contains("supervised"))
        assertEquals(Json.parseToJsonElement(trial080.replace(""","supervised":true""", "")), Json.parseToJsonElement(moved))
        assertNull(old.data)
        assertEquals(RecoveryOptions(automatic = true), settings.read())
        assertEquals(claim.binding, store().read()?.claim?.binding)
    }

    @Test fun aTrialRecordFrom010OpensAndTheNextWriteDropsTheMark() {
        // 0.10.0 had already moved it to the new storage, mark and all.
        old.erase()
        seal(new, trial080, "Link Gateway pairing v2")
        val store = store()
        val pair = checkNotNull(store.read())
        assertEquals(claim.binding, pair.claim.binding)
        assertTrue(open(new, "Link Gateway pairing v2").contains("supervised"))
        store.write(pair.invalidated())
        val written = open(new, "Link Gateway pairing v2")
        assertFalse(written.contains("supervised"))
        assertTrue(checkNotNull(store().read()).changed)
    }

    @Test fun aKeptTextJournalMovesToTheKeyThatWorksWhileLocked() {
        val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
        val oldTexts = Disk("sms")
        SmsJournal(oldTexts).apply {
            configure(pair, true)
            receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "+31612345678", "made-up")), 1)
        }
        val before = oldTexts.data!!.copyOf()
        val newTexts = Disk("sms2")
        // A crash before the old journal is erased leaves it as it was.
        newTexts.failWrite = true
        assertTrue(runCatching { SmsJournal(newTexts, oldTexts).waiting(pair) }.isFailure)
        assertArrayEquals(before, oldTexts.data)
        newTexts.failWrite = false
        assertNull(newTexts.key)
        // The process ended right after creating the new key: that key is replaced.
        newTexts.key(true)
        val journal = SmsJournal(newTexts, oldTexts)
        assertTrue(journal.waiting(pair))
        assertNull(oldTexts.data)
        assertNull(oldTexts.key)
        assertEquals(1, journal.pending(pair).filterIsInstance<SmsIncoming>().size)
        assertTrue(SmsJournal(newTexts, Disk("none")).waiting(pair))
        // Erasing clears both.
        oldTexts.data = before
        journal.erase()
        assertNull(newTexts.data)
        assertNull(oldTexts.data)
    }

    @Test fun bothJournalsAfterACrashKeepTheNewOne() {
        val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
        val oldTexts = Disk("sms")
        SmsJournal(oldTexts).configure(pair, true)
        val newTexts = Disk("sms2")
        oldTexts.failErase = true
        SmsJournal(newTexts, oldTexts).configure(pair, true)
        assertNotNull(oldTexts.data)
        SmsJournal(newTexts, oldTexts).receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(2), 2, "+31612345678", "made-up")), 2)
        oldTexts.failErase = false
        val journal = SmsJournal(newTexts, oldTexts)
        assertTrue(journal.waiting(pair))
        assertNull(oldTexts.data)
    }
}
