package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.PrivateStorage

// Whombat over USB (Whombat's docs/link-gateway-protocol.md, sections 1 and 2.10): the owner's opt-in on
// this Pixel and the pairing secret a Whombat box uses to talk to Link Gateway over the USB network. It is
// separate from Link: nothing here reads or changes the Link pairing, its token or its commands, and
// turning it off changes nothing for Link.

/** Whether Whombat over USB is on, as this Pixel last read it. */
enum class WhombatState {
    /** Not read yet in this process. */
    loading,
    /** Off: the default, and after the owner or the box turned it off. No secret exists. */
    off,
    /** On, with a secret. */
    on,
    /** On, but its secret can't be read: the owner makes a new code or turns it off. Nothing is accepted. */
    broken,
}

/** The owner's last action on this Pixel that didn't finish. */
enum class WhombatFailure {
    /** Turning on: the secret couldn't be saved, so it stayed off. */
    notSaved,
    /** Turning off: the secret couldn't be removed from storage. It is no longer accepted in this process. */
    notErased,
    /** A new code couldn't be saved: the old one is gone and Whombat over USB is off. */
    newCodeFailed,
}

/**
 * What Whombat over USB shows: never the secret or its code. [generation] changes with every new secret
 * and every time it is turned off; [lastContact] is the wall-clock time of the last authenticated
 * exchange with this secret, and [connected] says it was recent by the monotonic clock.
 */
data class WhombatUsbView(
    val state: WhombatState,
    val generation: Long,
    /** A Whombat used this secret at least once: the code is no longer shown. */
    val seen: Boolean = false,
    val lastContact: Long? = null,
    val connected: Boolean = false,
    val failure: WhombatFailure? = null,
    /** USB tethering's switch is being saved to follow the owner's choice. */
    val tetherChanging: Boolean = false,
    val attachment: Long? = null,
    val pairingAllowed: Boolean = false,
) {
    val on get() = state == WhombatState.on
}

/**
 * The active secret for one exchange. [secret] gives a fresh copy each time: wipe it when done. Never
 * logged: [toString] hides it.
 */
class WhombatKey internal constructor(val generation: Long, private val bytes: ByteArray) {
    fun secret(): ByteArray = bytes.copyOf()
    override fun toString() = "WhombatKey(generation=$generation)"
}

/**
 * The listener's view of the pairing. Every method is thread-safe. [active] may read storage the first
 * time, so call it on a worker, never on the main thread.
 */
interface WhombatPairing {
    fun handoff(wrap: (ByteArray) -> ByteArray): ByteArray? = null

    /**
     * The active secret with its generation, or null while Whombat over USB is off or its secret can't
     * be read (answer `not_enabled`). A request whose key id doesn't match it gets `unknown_key`.
     */
    fun active(): WhombatKey?

    /** Memory only, any thread: the state as last read. */
    fun view(): WhombatUsbView

    /**
     * An exchange with [generation]'s secret opened and its reply was sent. Hides the code after the
     * first one and records the last contact. Ignored when the secret changed since.
     */
    fun exchanged(generation: Long)

    /**
     * Whombat asked to unpair and its reply was sent: forgets the secret and turns Whombat over USB off,
     * only when [generation] is still the active one (a new code made meanwhile stays). True when it did.
     */
    fun unpaired(generation: Long): Boolean

    /**
     * Called after every change (a new secret, off, broken, a first or later contact), on the thread
     * that made it, never while holding the pairing's lock. Close the result to stop.
     */
    fun observe(listener: (WhombatUsbView) -> Unit): AutoCloseable
}

/** One secret: 16 random bytes, and a random id that names it in plain storage without revealing it. */
internal class WhombatRecord(secret: ByteArray, id: ByteArray) {
    private val secretBytes = secret.copyOf()
    private val idBytes = id.copyOf()

    init {
        require(secretBytes.size == SECRET_BYTES && idBytes.size == ID_BYTES)
    }

    fun secret(): ByteArray = secretBytes.copyOf()
    val id: String get() = idBytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** The code as this Pixel shows it, only on its own screen: 8 groups of 4 lowercase hex characters. */
    fun code(): String = secretBytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }.chunked(4).joinToString(" ")

    fun encode(): ByteArray = byteArrayOf(VERSION) + secretBytes + idBytes

    fun wipe() = secretBytes.fill(0)

    fun same(other: WhombatRecord) =
        MessageDigest.isEqual(secretBytes, other.secretBytes) && MessageDigest.isEqual(idBytes, other.idBytes)

    override fun toString() = "WhombatRecord(…)"

    companion object {
        const val SECRET_BYTES = 16
        const val ID_BYTES = 8
        private const val VERSION: Byte = 1
        const val SIZE = 1 + SECRET_BYTES + ID_BYTES

        fun generate(random: SecureRandom): WhombatRecord {
            val secret = ByteArray(SECRET_BYTES).also(random::nextBytes)
            val id = ByteArray(ID_BYTES).also(random::nextBytes)
            return try { WhombatRecord(secret, id) } finally { secret.fill(0) }
        }

        fun decode(plain: ByteArray): WhombatRecord {
            require(plain.size == SIZE && plain[0] == VERSION)
            return WhombatRecord(plain.copyOfRange(1, 1 + SECRET_BYTES), plain.copyOfRange(1 + SECRET_BYTES, SIZE))
        }
    }
}

/** Where the secret lives. Each call throws when it couldn't do what it says. */
internal interface WhombatRecords {
    /** The record, or null when there is none. */
    fun read(): WhombatRecord?
    /** Replaces whatever was there, key included, with [record], and reads it back. */
    fun create(record: WhombatRecord)
    /** Removes the record and its key. */
    fun erase()
}

/**
 * The secret sealed with AES-256-GCM under its own Android Keystore key, in device-protected storage, so
 * the listener works before the first unlock ([AndroidStorage.whombat]). A new secret gets a new key: the
 * old key is deleted first, so a copy of an old record left anywhere can't be opened again.
 */
internal class SealedWhombatRecords(private val storage: PrivateStorage) : WhombatRecords {
    override fun read(): WhombatRecord? {
        val raw = storage.read() ?: return null
        require(raw.size == SEALED)
        val key = storage.key(false) ?: throw KeyStoreException("no key for the record")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
        cipher.updateAAD(DOMAIN)
        val plain = cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES)
        return try { WhombatRecord.decode(plain) } finally { plain.fill(0) }
    }

    override fun create(record: WhombatRecord) {
        storage.erase()
        val key = storage.key(true) ?: throw KeyStoreException("no key created")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Android Keystore makes the IV and refuses one from the caller.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(DOMAIN)
        val plain = record.encode()
        val sealed = try { cipher.iv + cipher.doFinal(plain) } finally { plain.fill(0) }
        storage.replace(sealed)
        // A record that doesn't open as written is never offered.
        val back = read() ?: throw KeyStoreException("record not saved")
        try { check(back.same(record)) } finally { back.wipe() }
    }

    override fun erase() = storage.erase()

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val SEALED = IV_BYTES + WhombatRecord.SIZE + TAG_BITS / 8
        val DOMAIN = "link-gateway whombat-usb record v1".encodeToByteArray()
    }
}

/**
 * Plain marks beside the record, in device-protected storage: whether the owner turned it on, which
 * secret a Whombat used (by the record's random id, never the secret) and when. Each write is committed.
 */
internal interface WhombatMarks {
    fun on(): Boolean
    /** Throws when it couldn't be saved. */
    fun setOn(on: Boolean)
    fun seen(): String?
    fun setSeen(id: String?)
    /** The last contact's record id and wall-clock time. */
    fun contact(): Pair<String, Long>?
    fun setContact(id: String?, wall: Long)
}

internal class AndroidWhombatMarks(context: Context) : WhombatMarks {
    private val prefs = Device.prefs(context, "whombat_usb")

    override fun on() = prefs.getBoolean(ON, false)
    override fun setOn(on: Boolean) = check(prefs.edit().putBoolean(ON, on).commit())
    override fun seen(): String? = prefs.getString(SEEN, null)
    override fun setSeen(id: String?) {
        prefs.edit().apply { if (id == null) remove(SEEN) else putString(SEEN, id) }.commit()
    }
    override fun contact(): Pair<String, Long>? {
        val id = prefs.getString(CONTACT_ID, null) ?: return null
        val at = prefs.getLong(CONTACT_AT, -1).takeIf { it > 0 } ?: return null
        return id to at
    }
    override fun setContact(id: String?, wall: Long) {
        prefs.edit().apply {
            if (id == null) remove(CONTACT_ID).remove(CONTACT_AT) else putString(CONTACT_ID, id).putLong(CONTACT_AT, wall)
        }.commit()
    }

    private companion object {
        const val ON = "on"
        const val SEEN = "seen_record"
        const val CONTACT_ID = "contact_record"
        const val CONTACT_AT = "contact_wall"
    }
}

/**
 * Whombat over USB on this Pixel: the owner turns it on (which makes a secret and turns on USB tethering),
 * makes a new code, or turns it off; the listener reads the secret ([WhombatPairing]). One per process.
 *
 * Fail closed: the secret is accepted only while the owner's mark is on and its record opens. Turning
 * off saves the mark first and then erases the record and its key; a record left by an erase that failed,
 * or by a process that ended half-way, is erased at the next read instead of used. A new code erases the
 * old secret before it makes the new one; when that fails, Whombat over USB is off. USB tethering follows
 * the owner's choice ([tether]): on with it, off with it.
 *
 * Owner actions ([turnOn], [turnOff], [newCode], [load]) read and write storage: run them on a worker
 * ([owner]), never on the main thread.
 */
class WhombatUsb internal constructor(
    private val records: WhombatRecords,
    private val marks: WhombatMarks,
    /** USB tethering's own switch ([UsbControl.setEnabled]): never waits, and calls back once saved or not. */
    private val tether: (on: Boolean, done: (Boolean) -> Unit) -> Unit,
    /** USB tethering's switch as saved ([UsbControl.enabled]). */
    private val tetherOn: () -> Boolean,
    private val random: SecureRandom = SecureRandom(),
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val wall: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { line ->
        DiagnosticLog.add(line)
        try { Log.i(TAG, line) } catch (_: RuntimeException) { /* JVM tests without Android's log */ }
    },
    /** The application it was made for, so [get] keeps one per process. */
    private val app: Context? = null,
    private val attachment: () -> Long? = { null },
) : WhombatPairing {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(WhombatUsbView) -> Unit>()
    private val tetherChanges = AtomicInteger()

    // Everything below only under [lock].
    private var state = WhombatState.loading
    private var record: WhombatRecord? = null
    private var generation = 0L
    private var seen = false
    private var contactWall: Long? = null
    private var contactElapsed: Long? = null
    private var contactSaved: Long? = null
    private var failure: WhombatFailure? = null
    private var readAt: Long? = null

    private class Grant(val attachment: Long, val at: Long)
    private var grant: Grant? = null

    private fun currentAttachment(): Long? = if (state == WhombatState.on && !seen)
        runCatching(attachment).getOrNull() else null

    private fun allowed(token: Long?): Boolean {
        val pending = grant ?: return false
        if (pending.attachment == token && elapsed() - pending.at in 0 until 120_000L) return true
        grant = null
        return false
    }

    internal fun allowPairing(shown: WhombatUsbView, tappedAt: Long) {
        synchronized(lock) {
            val token = shown.attachment ?: return
            if (shown.generation != generation || currentAttachment() != token || allowed(token)) return
            grant = Grant(token, tappedAt)
        }
        notifyChange()
    }

    internal fun cancelPairing() {
        synchronized(lock) { grant = null }
        notifyChange()
    }

    override fun handoff(wrap: (ByteArray) -> ByteArray): ByteArray? {
        val wrapped = synchronized(lock) {
            if (grant == null || !allowed(currentAttachment())) return null
            val bytes = record?.secret() ?: return null
            val encrypted = try { wrap(bytes) } finally { bytes.fill(0) }
            if (!allowed(currentAttachment())) return null
            grant = null
            encrypted
        }
        notifyChange()
        return wrapped
    }

    // ---- For the listener -------------------------------------------------------------------------

    override fun active(): WhombatKey? {
        val changed: Boolean
        val key: WhombatKey?
        synchronized(lock) {
            changed = loadIfDue()
            key = record?.takeIf { state == WhombatState.on }?.let { WhombatKey(generation, it.secret()) }
        }
        if (changed) notifyChange()
        return key
    }

    override fun view(): WhombatUsbView = synchronized(lock) { snapshot() }

    override fun exchanged(generation: Long) {
        synchronized(lock) {
            val r = record ?: return
            if (state != WhombatState.on || generation != this.generation) return
            val now = elapsed()
            val at = wall()
            val first = !seen
            contactWall = at
            contactElapsed = now
            if (first) {
                grant = null
                seen = true
                runCatching { marks.setSeen(r.id) }
                log("whombat: a Whombat connected with this code")
            }
            // The time is kept in memory; storage gets it now and then, so the screen has it after a restart.
            val saved = contactSaved
            if (first || saved == null || now - saved !in 0 until SAVE_CONTACT_MILLIS) {
                runCatching { marks.setContact(r.id, at) }
                contactSaved = now
            }
        }
        notifyChange()
    }

    override fun unpaired(generation: Long): Boolean {
        val done = synchronized(lock) {
            if (state != WhombatState.on || generation != this.generation) return false
            forgetLocked("whombat: the Whombat ended the pairing")
            true
        }
        follow(false)
        notifyChange()
        return done
    }

    override fun observe(listener: (WhombatUsbView) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    // ---- For the owner, on a worker -------------------------------------------------------------

    /**
     * Reads storage once (and again after a read that failed) and keeps USB tethering with the owner's
     * choice. On a worker: the screen calls it when it opens, the background service when it starts.
     */
    fun load(): WhombatUsbView {
        val (changed, view) = synchronized(lock) { loadIfDue() to snapshot() }
        // Keep tethering with the owner's choice, also after a crash between the two.
        val on = view.state == WhombatState.on
        if (view.state != WhombatState.broken && view.state != WhombatState.loading &&
            runCatching { tetherOn() }.getOrDefault(on) != on) follow(on)
        if (changed) notifyChange()
        return view
    }

    /** The owner turned it on on this Pixel: a new secret, then USB tethering. True when it is on. */
    internal fun turnOn(): Boolean {
        val ok = synchronized(lock) {
            loadIfDue()
            if (state == WhombatState.on) return@synchronized true
            create(WhombatFailure.notSaved)
        }
        if (ok) follow(true)
        notifyChange()
        return ok
    }

    /** The owner turned it off on this Pixel: the secret is no longer accepted, then tethering ends. */
    internal fun turnOff(): Boolean {
        val ok = synchronized(lock) {
            loadIfDue()
            forgetLocked("whombat: turned off on this Pixel")
        }
        follow(false)
        notifyChange()
        return ok
    }

    /**
     * A new code: the old secret stops working at once. When the new one can't be saved, Whombat over USB
     * is off rather than keeping the old secret.
     */
    internal fun newCode(): Boolean {
        var forgot = false
        val ok = synchronized(lock) {
            loadIfDue()
            if (state != WhombatState.on && state != WhombatState.broken) return@synchronized false
            forgetLocked(null)
            forgot = true
            create(WhombatFailure.newCodeFailed).also { made ->
                log(if (made) "whombat: a new code was made on this Pixel" else "whombat: a new code couldn't be saved; turned off")
            }
        }
        // A broken record may be all that survived an interrupted opt-in.
        // Leave an already running tether alone when replacing a working code.
        if (forgot && !ok) follow(false)
        if (ok && !runCatching { tetherOn() }.getOrDefault(false)) follow(true)
        notifyChange()
        return ok
    }

    /** The code while no Whombat has used it yet; null otherwise. Memory only: never logged or saved. */
    internal fun code(): String? = synchronized(lock) {
        record?.takeIf { state == WhombatState.on && !seen }?.code()
    }

    // ---- Inside the lock ------------------------------------------------------------------------

    /** True when the state changed. */
    private fun loadIfDue(): Boolean {
        val now = elapsed()
        val due = when (state) {
            WhombatState.loading -> true
            // Android Keystore may refuse for a moment: try again now and then, never in a tight loop.
            WhombatState.broken -> readAt.let { it == null || now - it !in 0 until RETRY_MILLIS }
            else -> false
        }
        if (!due) return false
        readAt = now
        val before = state
        val on = runCatching { marks.on() }.getOrDefault(false)
        if (!on) {
            // Off: a record left by an erase that failed, or by a process that ended half-way, goes now.
            val left = runCatching { records.read() }
            left.getOrNull()?.wipe()
            result(WhombatState.off)
            if ((left.isFailure || left.getOrNull() != null) && runCatching { records.erase() }.isSuccess) {
                log("whombat: removed a code left from before")
            }
            return state != before
        }
        val read = runCatching { records.read() }
        val r = read.getOrNull()
        if (r == null) {
            result(WhombatState.broken)
            log("whombat: the code can't be read")
            return state != before
        }
        record?.wipe()
        record = r
        generation++
        state = WhombatState.on
        seen = runCatching { marks.seen() == r.id }.getOrDefault(true)
        val contact = runCatching { marks.contact() }.getOrNull()?.takeIf { it.first == r.id }
        contactWall = contact?.second
        contactElapsed = null
        contactSaved = null
        return true
    }

    private fun result(next: WhombatState) {
        grant = null
        record?.wipe()
        record = null
        if (state != next) generation++
        state = next
        seen = false
        contactWall = null
        contactElapsed = null
        contactSaved = null
    }

    /** Makes and saves a new secret; on failure leaves everything off. */
    private fun create(failed: WhombatFailure): Boolean {
        val r = WhombatRecord.generate(random)
        return try {
            records.create(r)
            marks.setOn(true)
            runCatching { marks.setSeen(null) }
            runCatching { marks.setContact(null, 0) }
            record?.wipe()
            record = r
            generation++
            state = WhombatState.on
            seen = false
            contactWall = null
            contactElapsed = null
            contactSaved = null
            failure = null
            if (failed == WhombatFailure.notSaved) log("whombat: turned on on this Pixel")
            true
        } catch (_: Exception) {
            r.wipe()
            runCatching { marks.setOn(false) }
            runCatching { records.erase() }
            result(WhombatState.off)
            failure = failed
            false
        }
    }

    /** No longer accepted from this moment; then the mark, then storage. True when storage is clean. */
    private fun forgetLocked(line: String?): Boolean {
        val was = state
        result(WhombatState.off)
        val marked = runCatching { marks.setOn(false) }.isSuccess
        val erased = runCatching { records.erase() }.isSuccess
        runCatching { marks.setSeen(null) }
        runCatching { marks.setContact(null, 0) }
        failure = if (erased) null else WhombatFailure.notErased
        if (line != null && was != WhombatState.off) log(line)
        // The mark alone keeps it off at the next start, so a leftover record is erased then.
        return erased && marked
    }

    /** USB tethering follows the owner's choice; the screen says Checking until it is saved. */
    private fun follow(on: Boolean) {
        tetherChanges.incrementAndGet()
        val answered = java.util.concurrent.atomic.AtomicBoolean()
        val done = { _: Boolean ->
            if (answered.compareAndSet(false, true)) {
                tetherChanges.decrementAndGet()
                notifyChange()
            }
        }
        try {
            tether(on, done)
        } catch (_: Exception) {
            done(false)
        }
    }

    private fun snapshot(): WhombatUsbView {
        val since = contactElapsed
        val token = currentAttachment()
        return WhombatUsbView(
            state = state,
            generation = generation,
            seen = seen,
            lastContact = contactWall,
            connected = since != null && elapsed() - since in 0 until CONNECTED_MILLIS,
            failure = failure,
            tetherChanging = tetherChanges.get() > 0,
            attachment = token,
            pairingAllowed = allowed(token),
        )
    }

    private fun notifyChange() {
        val view = view()
        for (listener in listeners) runCatching { listener(view) }
    }

    companion object {
        const val TAG = "LinkWhombat"
        /** Whombat reads a report every 30 seconds while it uses this Pixel: four missed in a row is not connected. */
        const val CONNECTED_MILLIS = 2 * 60_000L
        /** How often the last contact is written to storage while exchanges keep coming. */
        const val SAVE_CONTACT_MILLIS = 10 * 60_000L
        /** A secret that couldn't be read is read again at most this often. */
        const val RETRY_MILLIS = 30_000L

        /** One thread for the owner's actions: storage and Android Keystore never run on the main thread. */
        internal val owner: Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "link-whombat").apply { isDaemon = true }
        }

        @Volatile private var instance: WhombatUsb? = null

        /** One per process: Gateway's screen, its service and the listener share it. */
        fun get(context: Context): WhombatUsb {
            val ctx = context.applicationContext
            instance?.takeIf { it.app === ctx }?.let { return it }
            return synchronized(this) {
                instance?.takeIf { it.app === ctx } ?: run {
                    val usb = UsbControl.get(ctx)
                    WhombatUsb(SealedWhombatRecords(AndroidStorage.whombat(ctx)), AndroidWhombatMarks(ctx),
                        tether = { on, done -> usb.setEnabled(on, done) }, tetherOn = usb::enabled, app = ctx,
                        attachment = usb::pairingAttachment)
                }.also { instance = it }
            }
        }
    }
}
