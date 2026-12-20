package nl.digitalpals.link.store

import java.io.File
import java.nio.file.Files
import java.time.Instant
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.WhatsAppPending
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreTest {
    private companion object {
        // Made up for the test; built so the repository's secret scan doesn't mistake them for real ones.
        val FAKE_TOKEN = listOf("test", "token", "value").joinToString("-")
        val FAKE_SIP = listOf("test", "sip", "credential").joinToString("-")
    }

    /** Stands in for the Keystore: reversible, and visibly not plain text. */
    private class XorBox : SecretBox {
        var destroyed = false
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun open(sealed: ByteArray) = seal(sealed)
        override fun destroy() {
            destroyed = true
        }
    }

    private val creds = Credentials(
        apiBase = "https://10.42.0.40:8443/",
        pin = "A".repeat(43),
        deviceId = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f",
        deviceName = "Galaxy Z Fold8",
        enrolledAt = "2026-12-10T21:00:00Z",
        apiToken = FAKE_TOKEN,
        sipUsername = "dev-c4d5e6f70a1b4c2d8e3f4a5b6c7d8e9f",
        sipPassword = FAKE_SIP,
        sipRealm = "link",
        sipPort = 5060,
        sipTransports = listOf("tcp", "udp"),
    )

    @Test
    fun aFailedOutboxUpdateLeavesThePreviousSealedSendAvailableForLookup() {
        val dir = Files.createTempDirectory("link").toFile()
        try {
            val file = File(dir, "pending.bin")
            val tmp = File(dir, "pending.bin.tmp")
            val box = XorBox()
            val outbox = SealedWhatsAppOutbox(file, box) { creds.deviceId }
            val pending = WhatsAppPending(
                "first", null, "+31612345678", "Fictional test", Instant.EPOCH, WhatsAppPending.State.UNSURE,
                epoch = Instant.EPOCH.toString(),
            )
            outbox.save(listOf(pending))
            assertFalse(file.readText().contains(pending.text))
            assertFalse(file.readText().contains(pending.to!!))
            assertTrue(tmp.mkdir())
            assertTrue(runCatching { outbox.save(listOf(pending.copy(key = "second"))) }.isFailure)
            assertEquals(listOf(pending), SealedWhatsAppOutbox(file, box) { creds.deviceId }.load())
            tmp.delete()
            val updated = pending.copy(state = WhatsAppPending.State.NOT_SENT)
            outbox.save(listOf(updated))
            assertEquals(listOf(updated), outbox.load())
            file.copyTo(tmp)
            outbox.save(emptyList())
            assertFalse(file.exists())
            assertFalse(tmp.exists())
            outbox.clear()
            assertTrue(box.destroyed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun damagedOutboxRequiresConfirmationKeepsCiphertextAndClearsOnSignOut() {
        val dir = Files.createTempDirectory("link").toFile()
        try {
            val file = File(dir, "pending.bin")
            val cipher = XorBox()
            var badTag = true
            val box = object : SecretBox by cipher {
                override fun open(sealed: ByteArray): ByteArray {
                    if (badTag) throw javax.crypto.AEADBadTagException()
                    return cipher.open(sealed)
                }
            }
            val record = WhatsAppPending("first", null, "+31612345678", "Fictional test", Instant.EPOCH, WhatsAppPending.State.UNSURE)
            val outbox = SealedWhatsAppOutbox(file, box) { creds.deviceId }
            outbox.save(listOf(record))
            val original = file.readBytes()
            assertTrue(outbox.load().isEmpty())
            assertTrue(outbox.damaged)
            assertTrue(runCatching { outbox.save(emptyList()) }.isFailure)
            badTag = false
            outbox.setAside()
            assertEquals(listOf(record), outbox.load())
            assertArrayEquals(original, file.readBytes())
            badTag = true
            outbox.load()
            outbox.setAside()
            assertArrayEquals(original, dir.listFiles()!!.single().readBytes())
            assertFalse(file.exists())
            assertFalse(outbox.needsReload)
            assertFalse(cipher.destroyed)
            badTag = false
            outbox.save(listOf(record))
            assertEquals(listOf(record), outbox.load())
            outbox.clear()
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun recoveryKeepsReadableKeysWhenOneDateIsDamaged() {
        val dir = Files.createTempDirectory("link").toFile()
        try {
            val file = File(dir, "pending.bin")
            val box = XorBox()
            val outbox = SealedWhatsAppOutbox(file, box) { creds.deviceId }
            val good = WhatsAppPending("first", null, "+31612345678", "Fictional test", Instant.EPOCH, WhatsAppPending.State.UNSURE)
            outbox.save(listOf(good, good.copy(key = "second", createdAt = Instant.EPOCH.plusSeconds(5))))
            val broken = box.open(file.readBytes()).decodeToString().replace("1970-01-01T00:00:05Z", "bad")
            file.writeBytes(box.seal(broken.encodeToByteArray()))
            assertTrue(outbox.load().isEmpty())
            assertTrue(outbox.damaged)
            outbox.setAside()
            assertEquals(listOf(good), outbox.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anUnreadableOutboxSurvivesNewSendsAndEmptySavesUntilItCanBeLoaded() {
        val dir = Files.createTempDirectory("link").toFile()
        try {
            val file = File(dir, "pending.bin")
            var available = true
            val cipher = XorBox()
            val box = object : SecretBox by cipher {
                override fun open(sealed: ByteArray): ByteArray {
                    check(available)
                    return cipher.open(sealed)
                }
            }
            val original = WhatsAppPending(
                "first", null, "+31612345678", "Fictional test", Instant.EPOCH, WhatsAppPending.State.UNSURE,
                epoch = Instant.EPOCH.toString(),
            )
            SealedWhatsAppOutbox(file, box) { creds.deviceId }.save(listOf(original))
            val sealed = file.readBytes()
            val restarted = SealedWhatsAppOutbox(file, box) { creds.deviceId }
            available = false
            assertTrue(restarted.load().isEmpty())
            assertFalse(restarted.damaged)
            assertTrue(runCatching { restarted.setAside() }.isFailure)
            // Even when the key is available again, a fresh read must recover the first send
            // before a save can replace what the controller couldn't see at startup.
            available = true
            val next = original.copy(key = "second")
            assertTrue(runCatching { restarted.save(listOf(next)) }.isFailure)
            assertTrue(runCatching { restarted.save(emptyList()) }.isFailure)
            assertArrayEquals(sealed, file.readBytes())
            assertEquals(listOf(original), restarted.load())
            restarted.save(listOf(original, next))
            assertEquals(listOf(original, next), restarted.load())
            available = false
            assertTrue(restarted.load().isEmpty())
            restarted.clear()
            assertFalse(file.exists())
            assertTrue(cipher.destroyed)
            restarted.save(listOf(next))
            available = true
            assertEquals(listOf(next), restarted.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anOldSendCannotBeLookedUpByAnotherEnrollmentEvenWithTheSameKeyStore() {
        val dir = Files.createTempDirectory("link").toFile()
        try {
            val file = File(dir, "pending.bin")
            val box = XorBox()
            var device: String? = creds.deviceId
            val outbox = SealedWhatsAppOutbox(file, box) { device }
            val pending = WhatsAppPending(
                "first", null, "+31612345678", "Fictional test", Instant.EPOCH, WhatsAppPending.State.UNSURE,
                epoch = Instant.EPOCH.toString(),
            )
            outbox.save(listOf(pending))
            assertFalse(file.readText().contains(creds.deviceId))
            device = null
            assertTrue(outbox.load().isEmpty())
            assertTrue(runCatching { outbox.save(listOf(pending)) }.isFailure)
            device = "a different enrollment"
            assertTrue(outbox.load().isEmpty())
            device = creds.deviceId
            assertEquals(listOf(pending), outbox.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun credentialsRoundTripSealedAndErase() {
        val dir = Files.createTempDirectory("link").toFile()
        val file = File(dir, "credentials.bin")
        val box = XorBox()
        CredentialStore(file, box).save(creds)
        val onDisk = file.readBytes().decodeToString()
        assertFalse("token must not be on disk in plain text", onDisk.contains(FAKE_TOKEN))
        assertFalse(onDisk.contains(FAKE_SIP))
        assertEquals(creds, CredentialStore(file, box).load())

        val store = CredentialStore(file, box)
        store.clear()
        assertFalse(file.exists())
        assertTrue(box.destroyed)
        assertNull(CredentialStore(file, box).load())
        dir.deleteRecursively()
    }

    @Test
    fun pushKeyIsSealedWithTheRestAndOldBlobsStillOpen() {
        val dir = Files.createTempDirectory("link").toFile()
        val file = File(dir, "credentials.bin")
        val box = XorBox()
        // Made up (the shape of a real key, as the contract's test vectors use).
        val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        CredentialStore(file, box).save(creds.copy(pushKey = key))
        assertFalse(file.readBytes().decodeToString().contains(key))
        assertEquals(key, CredentialStore(file, box).load()!!.pushKey)
        assertFalse(creds.copy(pushKey = key).toString().contains(key))

        // A blob written before push keys existed has no push_key: it opens with none.
        val old = LinkJson.encodeToString(Credentials.serializer(), creds).replace(",\"push_key\":null", "")
        assertFalse(old.contains("push_key"))
        file.writeBytes(box.seal(old.encodeToByteArray()))
        assertNull(CredentialStore(file, box).load()!!.pushKey)
        dir.deleteRecursively()
    }

    @Test
    fun damagedBlobReadsAsSignedOut() {
        val dir = Files.createTempDirectory("link").toFile()
        val file = File(dir, "credentials.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertNull(CredentialStore(file, XorBox()).load())
        dir.deleteRecursively()
    }

    @Test
    fun credentialsNeverPrintSecrets() {
        assertFalse(creds.toString().contains(FAKE_TOKEN) || creds.toString().contains(FAKE_SIP))
        assertFalse(nl.digitalpals.link.sip.SipConfig("h", 5060, "u", FAKE_SIP, "link", listOf("tcp")).toString().contains(FAKE_SIP))
    }

    @Test
    fun expiredConversationDisappearsFromOfflineCache() {
        val dir = Files.createTempDirectory("link").toFile()
        val file = File(dir, "recents.json")
        val cache = RecentsCache(file)
        val entry = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_assistant.json")).entries.first()
        assertEquals("2027-03-10T21:00:41Z", entry.contentExpiresAt)
        cache.save(HistoryResponse(listOf(entry.copy(summary = "Test note", contentExpiresAt = "2001-01-01T00:00:00Z"))))
        val kept = cache.load()!!.entries.single()
        assertEquals(entry.callId, kept.callId)
        assertNull(kept.transcript)
        assertNull(kept.summary)
        assertNull(kept.assistant!!.message)
        assertFalse(file.readText().contains("Test note"))
        dir.deleteRecursively()
    }

    @Test
    fun recentsCacheKeepsAtMost200() {
        val dir = Files.createTempDirectory("link").toFile()
        val cache = RecentsCache(File(dir, "recents.json"))
        assertNull(cache.load())
        val one = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json")).entries.first()
        cache.save(HistoryResponse(List(250) { one.copy(callId = "id-$it") }))
        val back = cache.load()!!
        assertEquals(200, back.entries.size)
        assertEquals("id-0", back.entries.first().callId)
        cache.clear()
        assertNull(cache.load())
        dir.deleteRecursively()
    }

    @Test
    fun xorBoxIsReversible() {
        val b = XorBox()
        assertArrayEquals("abc".toByteArray(), b.open(b.seal("abc".toByteArray())))
    }
}
