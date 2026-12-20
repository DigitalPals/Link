package nl.digitalpals.link.gateway

import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.gateway.contract.*

/**
 * This Pixel's own choices: [automatic] is Start by itself (start after a restart and keep running),
 * [rootAudio] is Use root for calls, [standby] is Stay awake on power (screen-off standby, off by
 * default). Local consent only, never transmitted. From 0.10.0 they belong to the Pixel, not to a
 * pairing: chosen in the wizard before pairing and kept when a pairing ends. The fields keep their
 * names so a pairing saved by 0.8.0 or 0.9.x still decodes.
 */
@Serializable
data class RecoveryOptions(val automatic: Boolean = false, val rootAudio: Boolean = false, val standby: Boolean = false) {
    fun with(setting: RecoverySetting, enabled: Boolean) = when (setting) {
        RecoverySetting.automatic -> copy(automatic = enabled)
        RecoverySetting.rootAudio -> copy(rootAudio = enabled)
        RecoverySetting.standby -> copy(standby = enabled)
    }

    /** A kept pairing's choices carried over once: what either side turned on stays on. Standby is never kept. */
    fun carry(kept: RecoveryOptions) = copy(automatic = automatic || kept.automatic, rootAudio = rootAudio || kept.rootAudio)
}

enum class RecoverySetting { automatic, rootAudio, standby }

/** Where this Pixel keeps [RecoveryOptions]: readable from boot, not secret, untouched by forgetting a pairing. */
interface PixelSettings {
    fun read(): RecoveryOptions
    fun write(options: RecoveryOptions)
}

class MemorySettings(private var options: RecoveryOptions = RecoveryOptions()) : PixelSettings {
    @Synchronized override fun read() = options
    @Synchronized override fun write(options: RecoveryOptions) { this.options = options }
}

@Serializable
class Pairing(
    val host: String,
    val port: Int,
    val pin: String,
    val claim: Claim,
    val subscription: Int,
    val pending: Boolean,
    val changed: Boolean,
    /** Only in records saved by 0.8.0 and 0.9.x. The move carries them into [PixelSettings] and drops them. */
    val recovery: RecoveryOptions = RecoveryOptions(),
    /**
     * Only in records saved for the retired supervised trial (0.8.0 to 0.10.0). Read so such a
     * record still opens, then ignored: it is an ordinary pairing, and no write keeps the mark.
     */
    @SerialName("supervised") internal val retiredTrial: Boolean = false,
) {
    init {
        require(privateIPv4(host) && port in 1..65535 && token(pin))
        require(pin != claim.credential && pin != claim.binding && subscription in 0 until Int.MAX_VALUE)
    }

    fun confirmed() = Pairing(host, port, pin, claim, subscription, false, changed)
    fun invalidated() = Pairing(host, port, pin, claim, subscription, pending, true)
    internal fun withoutChoices() = Pairing(host, port, pin, claim, subscription, pending, changed)
}

interface PrivateStorage {
    fun read(): ByteArray?
    fun key(create: Boolean): SecretKey?
    fun replace(bytes: ByteArray)
    fun erase()
}

/**
 * The pairing as Link Gateway 0.8.0 and 0.9.x saved it: in credential-protected storage under a key
 * that needs an unlocked Pixel. [PairingStore] moves it once to its own storage.
 */
class KeptPairing(
    val storage: PrivateStorage,
    /** The Pixel has been unlocked since it started, so the kept record can be read or ruled out. */
    val readable: () -> Boolean,
    /** Before that: whether a kept record could still be there. */
    val mayExist: () -> Boolean,
)

/** Only a pairing kept from before 0.10.0 exists, and it can't be read until the first unlock after a restart. */
class PairingLocked : IllegalStateException("pairing waits for the first unlock")

/**
 * Only an explicit first setup can create a key. Never treat a broken record as empty.
 *
 * From 0.10.0 [storage] is readable from boot. A kept 0.8.0 or 0.9.x record moves at the first read
 * after an unlock: read it with the old key, write it with the new one and read it back, and only
 * then erase the old record. A failure before the erase leaves the old record as it was for the next
 * read; when both exist, the new one wins and the old one is erased again.
 */
class PairingStore(
    private val storage: PrivateStorage,
    private val settings: PixelSettings = MemorySettings(),
    private val kept: KeptPairing? = null,
    /** After the pairing is erased: its texts go too. */
    private val erased: () -> Unit = {},
) {
    private var revocationOnly: Pairing? = null
    // A reply may arrive after the Pixel locks. Identify the record that was
    // read for that request without having to decrypt it again while locked.
    private var binding: String? = null
    /** The kept record is gone, in this process. */
    private var keptGone = kept == null
    // Ciphertext-validated cache: skips repeated Android Keystore AES-GCM decrypts
    // when the on-disk bytes and SecretKey handle are unchanged, while still failing
    // closed on deletion, tampering, or key removal.
    private var cachedRaw: ByteArray? = null
    private var cachedKey: SecretKey? = null
    private var cachedPair: Pairing? = null
    internal var decryptCount: Int = 0
        private set

    private fun clearCache() {
        cachedRaw = null
        cachedKey = null
        cachedPair = null
    }

    @Synchronized internal fun owns(pair: Pairing) = binding == pair.claim.binding

    @Synchronized fun read(): Pairing? {
        revocationOnly?.let { return it }
        val pair = open()
        binding = pair?.claim?.binding
        return pair
    }

    private fun open(): Pairing? {
        val raw = try {
            storage.read()
        } catch (e: Exception) {
            clearCache()
            // A move that stopped after creating the new key leaves the key without its
            // record. Only then, with the kept record still there, start the move again.
            if (!keptWaiting()) throw e
            storage.erase()
            null
        }
        if (raw == null) {
            clearCache()
            return move()
        }
        val key = storage.key(false)
        val priorRaw = cachedRaw
        val priorPair = cachedPair
        if (priorRaw != null && priorPair != null && key != null && key === cachedKey && raw.contentEquals(priorRaw)) {
            dropKept()
            return priorPair
        }
        clearCache()
        val pair = decrypt(storage, raw, DOMAIN, key)
        cachedRaw = raw.copyOf()
        cachedKey = key
        cachedPair = pair
        dropKept()
        return pair
    }

    private fun keptWaiting(): Boolean {
        val old = kept ?: return false
        return !keptGone && old.readable() && runCatching { old.storage.read() }.getOrNull() != null
    }

    private fun move(): Pairing? {
        val old = kept?.takeUnless { keptGone } ?: return null
        if (!old.readable()) {
            if (old.mayExist()) throw PairingLocked()
            return null
        }
        val raw = old.storage.read() ?: run {
            keptGone = true
            return null
        }
        val pair = decrypt(old.storage, raw, KEPT_DOMAIN)
        val moved = pair.withoutChoices()
        if (pair.recovery != RecoveryOptions()) settings.write(settings.read().carry(pair.recovery))
        try {
            seal(moved, first = true, cache = false)
            val verifiedRaw = storage.read() ?: throw KeyStoreException()
            val verifiedKey = storage.key(false)
            val check = decrypt(storage, verifiedRaw, DOMAIN, verifiedKey)
            check(Json.encodeToString(check) == Json.encodeToString(moved))
            cachedRaw = verifiedRaw.copyOf()
            cachedKey = verifiedKey
            cachedPair = moved
        } catch (e: Exception) {
            // Leave no half-moved record: the kept one stays as it was for the next unlock.
            clearCache()
            runCatching { storage.erase() }
            throw e
        }
        dropKept()
        return moved
    }

    /** The kept record after a finished move. A failure here is retried at the next read. */
    private fun dropKept() {
        val old = kept ?: return
        if (keptGone || !old.readable()) return
        try {
            old.storage.erase()
            keptGone = true
        } catch (_: Exception) {
            // The new record wins until the erase works.
        }
    }

    private fun decrypt(
        from: PrivateStorage,
        raw: ByteArray,
        domain: ByteArray,
        loadedKey: SecretKey? = from.key(false),
    ): Pairing {
        require(raw.size in 29..2048)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = loadedKey ?: throw KeyStoreException()
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(domain)
        val plain = cipher.doFinal(raw, 12, raw.size - 12)
        decryptCount++
        return try {
            Json.decodeFromString<Pairing>(plain.decodeToString(throwOnInvalidSequence = true))
        } finally {
            plain.fill(0)
        }
    }

    private fun seal(pair: Pairing, first: Boolean, cache: Boolean = true) {
        if (first) check(storage.read() == null)
        clearCache()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = storage.key(first) ?: throw KeyStoreException()
        // Android Keystore generates the IV and refuses caller-supplied encryption IVs.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        cipher.updateAAD(DOMAIN)
        val plain = Json.encodeToString(pair).encodeToByteArray()
        val sealed = try {
            cipher.iv + cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        storage.replace(sealed)
        if (cache) {
            cachedRaw = sealed.copyOf()
            cachedKey = key
            cachedPair = pair
        }
    }

    @Synchronized fun write(pair: Pairing, first: Boolean = false) {
        if (first) check(open() == null)
        seal(pair.withoutChoices(), first)
        binding = pair.claim.binding
    }

    /** This Pixel's choices. Readable from boot, with or without a pairing. */
    fun options(): RecoveryOptions = settings.read()

    /** Apply just the tapped choice, even between screen refreshes. No pairing is needed. */
    @Synchronized fun recovery(setting: RecoverySetting, enabled: Boolean) {
        val options = settings.read()
        val changed = options.with(setting, enabled)
        if (changed != options) settings.write(changed)
    }

    /** A failed replacement would otherwise leave a decryptable, valid pairing on disk. */
    @Synchronized fun invalidate(pair: Pairing): Pairing {
        val changed = pair.invalidated()
        try {
            write(changed)
        } catch (_: Exception) {
            // Destroy the old key and record. Retain only a changed pairing in memory
            // so a fresh challenge can still revoke Link's slot if the network returns.
            clearCache()
            revocationOnly = changed
            try {
                storage.erase()
            } catch (_: Exception) {
                // Still report the change. Authenticated rejection retries cleanup.
            } finally {
                runCatching(erased)
            }
        }
        return changed
    }

    /** Erases the pairing and a kept one, then its texts. This Pixel's choices stay. */
    @Synchronized fun erase() {
        clearCache()
        try {
            storage.erase()
            val old = kept
            if (old != null && !keptGone && old.readable()) {
                old.storage.erase()
                keptGone = true
            }
        } finally {
            clearCache()
            erased()
        }
        binding = null
        revocationOnly = null
    }

    private companion object {
        val DOMAIN = "Link Gateway pairing v2".encodeToByteArray()
        val KEPT_DOMAIN = "Link Gateway pairing v1".encodeToByteArray()
    }
}
