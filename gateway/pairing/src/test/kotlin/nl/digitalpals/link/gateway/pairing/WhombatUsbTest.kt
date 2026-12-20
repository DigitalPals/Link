package nl.digitalpals.link.gateway.pairing

import android.app.Application
import java.io.File
import java.security.KeyStoreException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.PrivateStorage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Whombat over USB on this Pixel: the owner's opt-in, its secret and how it ends (gateway/WHOMBAT.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WhombatUsbTest {
    /** Android Keystore isn't in Robolectric: the same contract in memory, with failures on demand. */
    private class Memory : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        var failErase = false
        var failReplace = false
        var erased = 0
        override fun read(): ByteArray? = data.also { check(it != null || key == null) }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            return key
        }
        override fun replace(bytes: ByteArray) {
            if (failReplace) throw KeyStoreException("made-up failure")
            data = bytes
        }
        override fun erase() {
            if (failErase) throw KeyStoreException("made-up failure")
            erased++
            key = null
            data = null
        }
    }

    private class Marks : WhombatMarks {
        var switchedOn = false
        var failOn = false
        var seenId: String? = null
        var last: Pair<String, Long>? = null
        var contactWrites = 0
        override fun on() = switchedOn
        override fun setOn(on: Boolean) {
            if (failOn) throw IllegalStateException("made-up failure")
            switchedOn = on
        }
        override fun seen() = seenId
        override fun setSeen(id: String?) { seenId = id }
        override fun contact() = last
        override fun setContact(id: String?, wall: Long) {
            contactWrites++
            last = id?.let { it to wall }
        }
    }

    private val storage = Memory()
    private val marks = Marks()
    private val tethers = mutableListOf<Boolean>()
    private var attachment: Long? = null
    private var tetherSaved = false
    private val lines = mutableListOf<String>()
    private var elapsed = Fixtures.ELAPSED
    private var wall = Fixtures.wall
    private val changes = mutableListOf<WhombatUsbView>()

    /** A fresh process over the same storage. */
    private fun manager(random: SecureRandom = SecureRandom()) = WhombatUsb(SealedWhombatRecords(storage), marks,
        tether = { on, done -> tethers += on; tetherSaved = on; done(true) }, tetherOn = { tetherSaved },
        attachment = { attachment }, random = random, elapsed = { elapsed }, wall = { wall }, log = { lines += it },
    ).also { it.observe { view -> changes += view } }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun oneTapAllowsOneWrapOfTheExistingBytesButDoesNotMarkSeen() {
        val usb = manager()
        usb.turnOn()
        attachment = 1
        assertNull(usb.handoff { error("no automatic approval") })
        usb.allowPairing(usb.view(), elapsed)
        assertFalse(manager().load().pairingAllowed)
        assertTrue(runCatching { usb.handoff { error("failed wrap") } }.isFailure)
        elapsed += 119_999
        val expected = usb.active()!!.secret()
        lateinit var copy: ByteArray
        val result = usb.handoff {
            assertArrayEquals(expected, it)
            copy = it
            byteArrayOf(42)
        }
        assertArrayEquals(byteArrayOf(42), result)
        assertArrayEquals(ByteArray(16), copy)
        assertNull(usb.handoff { error("already consumed") })
        assertFalse(usb.view().seen)
        assertNotNull(usb.code())
        assertFalse(lines.any { hex(expected) in it })
    }

    @Test fun approvalEndsWithTheAttachmentScreenSecretOrTimeout() {
        val usb = manager()
        usb.turnOn()
        fun tap() = usb.allowPairing(usb.view(), elapsed)
        fun denied() {
            assertNull(usb.handoff { error("grant should have ended") })
            assertFalse(usb.view().pairingAllowed)
        }
        tap()
        attachment = 1
        denied()
        val stale = usb.view()
        tap()
        assertTrue(usb.view().pairingAllowed)
        attachment = 2
        usb.allowPairing(stale, elapsed)
        denied()
        tap()
        attachment = null
        denied()
        attachment = 3
        denied()
        tap()
        elapsed += 120_000
        denied()
        tap()
        usb.cancelPairing()
        denied()
        tap()
        val old = usb.view()
        usb.newCode()
        usb.allowPairing(old, elapsed)
        denied()
        tap()
        usb.turnOff()
        usb.turnOn()
        denied()
        tap()
        assertNull(usb.handoff { attachment = 4; byteArrayOf(42) })
        tap()
        usb.exchanged(usb.view().generation)
        tap()
        denied()
    }

    @Test fun offUntilTheOwnerTurnsItOn() {
        val usb = manager()
        assertEquals(WhombatState.loading, usb.view().state)
        assertNull(usb.active())
        assertEquals(WhombatState.off, usb.view().state)
        assertNull(usb.code())
        assertNull(storage.data)
        assertNull(storage.key)
        assertTrue(tethers.isEmpty())
    }

    @Test fun turningOnMakesA128BitSecretShownAsEightGroupsAndTurnsOnTethering() {
        val usb = manager()
        assertTrue(usb.turnOn())
        val key = checkNotNull(usb.active())
        val secret = key.secret()
        assertEquals(16, secret.size)
        val code = checkNotNull(usb.code())
        assertTrue(code, Regex("[0-9a-f]{4}( [0-9a-f]{4}){7}").matches(code))
        assertEquals(hex(secret), code.replace(" ", ""))
        assertEquals(listOf(true), tethers)
        assertTrue(marks.switchedOn)
        // Sealed: the stored bytes hold neither the secret nor its code, and the log never names them.
        val stored = checkNotNull(storage.data)
        assertFalse(hex(stored).contains(hex(secret)))
        assertTrue(lines.none { it.contains(code) || it.contains(hex(secret)) })
        assertFalse(key.toString().contains(hex(secret).take(8)))
        // Each copy is the owner's own: wiping it leaves the secret.
        secret.fill(0)
        assertEquals(code.replace(" ", ""), hex(checkNotNull(usb.active()).secret()))
        // Turning on again keeps the secret.
        assertTrue(usb.turnOn())
        assertEquals(code, usb.code())
    }

    @Test fun eachSecretIsFreshFromTheSecureRandomSource() {
        val usb = manager()
        val seen = mutableSetOf<String>()
        repeat(5) {
            usb.turnOn()
            assertTrue(seen.add(hex(checkNotNull(usb.active()).secret())))
            usb.turnOff()
        }
    }

    @Test fun theFirstAuthenticatedExchangeHidesTheCodeAndRecordsTheContact() {
        val usb = manager()
        usb.turnOn()
        val key = checkNotNull(usb.active())
        assertFalse(usb.view().seen)
        // An exchange with an older secret changes nothing.
        usb.exchanged(key.generation - 1)
        assertNotNull(usb.code())
        usb.exchanged(key.generation)
        val view = usb.view()
        assertTrue(view.seen)
        assertTrue(view.connected)
        assertEquals(Fixtures.wall, view.lastContact)
        assertNull(usb.code())
        assertEquals(changes.last(), view)
        // Not connected after two minutes without one, until the next.
        elapsed += WhombatUsb.CONNECTED_MILLIS
        assertFalse(usb.view().connected)
        wall += 60_000
        usb.exchanged(key.generation)
        assertTrue(usb.view().connected)
        assertEquals(Fixtures.wall + 60_000, usb.view().lastContact)
    }

    @Test fun theLastContactIsSavedNowAndThenAndOutlivesTheProcess() {
        var usb = manager()
        usb.turnOn()
        val generation = checkNotNull(usb.active()).generation
        usb.exchanged(generation)
        val writes = marks.contactWrites
        repeat(10) {
            elapsed += 30_000
            wall += 30_000
            usb.exchanged(generation)
        }
        assertEquals("every 30 s in memory only", writes, marks.contactWrites)
        elapsed += WhombatUsb.SAVE_CONTACT_MILLIS
        wall += WhombatUsb.SAVE_CONTACT_MILLIS
        usb.exchanged(generation)
        assertEquals(writes + 1, marks.contactWrites)
        val last = usb.view().lastContact
        // A new process: the code stays hidden and the last contact shows, but not as connected.
        usb = manager()
        assertNotNull(usb.active())
        assertTrue(usb.view().seen)
        assertEquals(last, usb.view().lastContact)
        assertFalse(usb.view().connected)
        assertNull(usb.code())
    }

    @Test fun aNewCodeEndsTheOldSecretAtOnce() {
        val usb = manager()
        usb.turnOn()
        val old = checkNotNull(usb.active())
        usb.exchanged(old.generation)
        val keyBefore = storage.key
        assertTrue(usb.newCode())
        val now = checkNotNull(usb.active())
        assertNotEquals(old.generation, now.generation)
        assertFalse(hex(old.secret()) == hex(now.secret()))
        // A new key too: an old record can't be opened again.
        assertNotSame(keyBefore, storage.key)
        // Shown again until a Whombat uses the new one; the old generation can't hide it or unpair.
        assertFalse(usb.view().seen)
        usb.exchanged(old.generation)
        assertNotNull(usb.code())
        assertFalse(usb.unpaired(old.generation))
        assertTrue(usb.view().on)
        // Tethering stays on through a new code.
        assertEquals(listOf(true), tethers)
    }

    @Test fun aNewCodeThatCantBeSavedTurnsItOff() {
        val usb = manager()
        usb.turnOn()
        val old = checkNotNull(usb.active())
        storage.failReplace = true
        assertFalse(usb.newCode())
        assertNull(usb.active())
        assertEquals(WhombatFailure.newCodeFailed, usb.view().failure)
        assertFalse(marks.switchedOn)
        assertNull(storage.data)
        assertEquals(listOf(true, false), tethers)
        // Nor does it come back in a new process.
        storage.failReplace = false
        assertNull(manager().active())
        assertFalse(usb.unpaired(old.generation))
    }

    @Test fun theBoxUnpairsOnlyTheSecretItUsed() {
        val usb = manager()
        usb.turnOn()
        val key = checkNotNull(usb.active())
        assertTrue(usb.unpaired(key.generation))
        assertNull(usb.active())
        assertEquals(WhombatState.off, usb.view().state)
        assertFalse(marks.switchedOn)
        assertNull(storage.data)
        assertNull(storage.key)
        assertEquals(listOf(true, false), tethers)
        assertFalse(usb.unpaired(key.generation))
        assertTrue(lines.any { it.contains("ended the pairing") })
    }

    @Test fun turningOffEndsItAtOnceAlsoWhenStorageFails() {
        val usb = manager()
        usb.turnOn()
        val key = checkNotNull(usb.active())
        storage.failErase = true
        assertFalse(usb.turnOff())
        // No longer accepted in this process, whatever storage did.
        assertNull(usb.active())
        assertEquals(WhombatFailure.notErased, usb.view().failure)
        assertFalse(marks.switchedOn)
        usb.exchanged(key.generation)
        assertNull(usb.view().lastContact)
        // The next process erases what was left instead of using it.
        storage.failErase = false
        assertNotNull(storage.data)
        val next = manager()
        assertNull(next.active())
        assertNull(storage.data)
        assertNull(storage.key)
        assertTrue(lines.any { it.contains("removed a code left") })
        // Turning off again finishes it in the same process too.
        assertTrue(next.turnOff())
        assertNull(next.view().failure)
    }

    @Test fun aSecretSavedWithoutTheOwnersMarkIsNeverUsed() {
        // The process ended between saving the secret and the mark.
        marks.failOn = true
        val usb = manager()
        assertFalse(usb.turnOn())
        assertEquals(WhombatFailure.notSaved, usb.view().failure)
        assertNull(usb.active())
        assertNull(storage.data)
        assertTrue(tethers.isEmpty())
        // Or a record from a crash before the mark: erased at the next start.
        marks.failOn = false
        SealedWhombatRecords(storage).create(WhombatRecord.generate(SecureRandom()))
        assertNull(manager().active())
        assertNull(storage.data)
    }

    @Test fun aSecretThatCantBeReadIsBrokenUntilTheOwnerActs() {
        val usb = manager()
        usb.turnOn()
        // The key went (a Keystore reset): the record can't open.
        storage.key = null
        var next = manager()
        assertNull(next.active())
        assertEquals(WhombatState.broken, next.view().state)
        assertNull(next.code())
        assertTrue(next.newCode())
        assertNotNull(next.active())
        assertNotNull(next.code())
        // A damaged record is broken too, and turning off cleans it.
        storage.data = storage.data!!.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        next = manager()
        assertNull(next.active())
        assertEquals(WhombatState.broken, next.view().state)
        assertTrue(next.turnOff())
        assertNull(storage.data)
        assertEquals(WhombatState.off, manager().also { it.active() }.view().state)
    }

    @Test fun replacingABrokenCodeRestoresTetheringAfterAnInterruptedOptIn() {
        marks.switchedOn = true
        val usb = manager()
        assertEquals(WhombatState.broken, usb.load().state)
        assertTrue(tethers.isEmpty())
        assertTrue(usb.newCode())
        assertNotNull(usb.active())
        assertEquals(listOf(true), tethers)
    }

    @Test fun aBrokenReadIsTriedAgainNowAndThenNeverInALoop() {
        marks.switchedOn = true
        storage.failReplace = false
        var reads = 0
        val counting = object : WhombatRecords {
            val inner = SealedWhombatRecords(storage)
            override fun read(): WhombatRecord? { reads++; throw KeyStoreException("made-up failure") }
            override fun create(record: WhombatRecord) = inner.create(record)
            override fun erase() = inner.erase()
        }
        val usb = WhombatUsb(counting, marks, tether = { _, done -> done(true) }, tetherOn = { true },
            elapsed = { elapsed }, wall = { wall }, log = { lines += it })
        repeat(20) { assertNull(usb.active()) }
        assertEquals(1, reads)
        elapsed += WhombatUsb.RETRY_MILLIS
        assertNull(usb.active())
        assertEquals(2, reads)
    }

    @Test fun tetheringFollowsTheOwnersChoiceAtTheNextStart() {
        val usb = manager()
        usb.turnOn()
        // Tethering's switch was lost (its save failed): on again at the next start.
        tetherSaved = false
        tethers.clear()
        manager().load()
        assertEquals(listOf(true), tethers)
        // Off, with tethering still on from a process that ended before it followed.
        usb.turnOff()
        tetherSaved = true
        tethers.clear()
        manager().load()
        assertEquals(listOf(false), tethers)
    }

    @Test fun observersHearEveryChangeUntilClosed() {
        val usb = manager()
        val heard = mutableListOf<WhombatState>()
        val watch = usb.observe { heard += it.state }
        usb.turnOn()
        usb.newCode()
        usb.turnOff()
        assertEquals(WhombatState.off, heard.last())
        assertTrue(heard.contains(WhombatState.on))
        val count = heard.size
        watch.close()
        usb.turnOn()
        assertEquals(count, heard.size)
        // Generations only grow, and every new secret or ending has its own.
        assertEquals(changes.map { it.generation }, changes.map { it.generation }.sorted())
    }

    @Test fun theListenerNeverSeesTheOldSecretOnceANewCodeIsMade() {
        val usb = manager()
        usb.turnOn()
        val pool = Executors.newFixedThreadPool(4)
        val stop = AtomicBoolean()
        val failed = AtomicBoolean()
        val done = CountDownLatch(4)
        val retired = java.util.concurrent.atomic.AtomicReference(emptySet<String>())
        repeat(4) {
            pool.execute {
                try {
                    while (!stop.get()) {
                        val known = retired.get()
                        val key = usb.active() ?: continue
                        val secret = hex(key.secret())
                        if (secret in known) failed.set(true)
                        usb.exchanged(key.generation)
                    }
                } catch (_: Throwable) {
                    failed.set(true)
                } finally {
                    done.countDown()
                }
            }
        }
        repeat(25) {
            val before = hex(checkNotNull(usb.active()).secret())
            assertTrue(usb.newCode())
            retired.set(retired.get() + before)
        }
        stop.set(true)
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertFalse(failed.get())
    }

    // ---- On Android ---------------------------------------------------------------------------

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test fun theSecretIsDeviceProtectedUnderAKeyOfItsOwn() {
        val whombat = AndroidStorage.whombat(app)
        val de = app.createDeviceProtectedStorageContext().dataDir.canonicalFile
        assertTrue(whombat.directory.canonicalPath.startsWith(de.path))
        // Beside the Link pairing, never in its record or under its key.
        val pairing = AndroidStorage.pairing(app)
        assertEquals(pairing.directory.canonicalPath, whombat.directory.canonicalPath)
        assertNotEquals(File(pairing.directory, "pairing2").path, File(whombat.directory, "whombat_usb").path)
        val spec = AndroidStorage.spec("link.gateway.whombat.usb.v1")
        assertFalse(spec.isUnlockedDeviceRequired)
        assertFalse(spec.isUserAuthenticationRequired)
    }

    @Test fun theMarksAreReadableFromBootAndHoldNoSecret() {
        val usb = WhombatUsb(SealedWhombatRecords(storage), AndroidWhombatMarks(app), tether = { _, done -> done(true) },
            tetherOn = { false }, elapsed = { elapsed }, wall = { wall }, log = {})
        try {
            usb.turnOn()
            val key = checkNotNull(usb.active())
            usb.exchanged(key.generation)
            val next = WhombatUsb(SealedWhombatRecords(storage), AndroidWhombatMarks(app), tether = { _, done -> done(true) },
                tetherOn = { true }, elapsed = { elapsed }, wall = { wall }, log = {})
            assertTrue(next.load().on)
            assertTrue(next.view().seen)
            assertEquals(Fixtures.wall, next.view().lastContact)
            val de = app.createDeviceProtectedStorageContext().dataDir
            val files = de.walkTopDown().filter(File::isFile).toList()
            assertTrue(files.any { it.name == "whombat_usb.xml" })
            val written = files.joinToString("\n") { it.readText() }
            val secret = hex(key.secret())
            assertFalse(written.contains(secret))
            assertFalse(written.contains(secret.take(8)))
        } finally {
            usb.turnOff()
        }
        assertFalse(AndroidWhombatMarks(app).on())
        assertNull(AndroidWhombatMarks(app).seen())
        assertNull(AndroidWhombatMarks(app).contact())
    }
}
