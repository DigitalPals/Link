package nl.digitalpals.link.gateway

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.gateway.contract.*

private val random = SecureRandom()
private fun newToken() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

class ReceivedPart(val pdu: ByteArray, val timestamp: Long, val sender: String, val text: String)

@Serializable
class PartCallbacks(
    val sent: String,
    val delivered: String,
    var send: SmsSend = SmsSend.uncertain,
    var delivery: SmsDelivery = SmsDelivery.unknown,
)

interface NativeSms {
    fun divide(subscription: Int, text: String): List<String>
    fun submit(subscription: Int, recipient: String, parts: List<String>, callbacks: List<PartCallbacks>, authorized: () -> Boolean)
}

@Serializable
private class Attempt(val fingerprint: String, val callbacks: List<PartCallbacks>, var pending: Boolean = true) {
    fun result(binding: String, id: String) = if (callbacks.isEmpty()) {
        SmsResult(binding, id, 0, SmsSend.failed, SmsDelivery.unknown)
    } else {
        SmsResult.summarize(binding, id, callbacks.map { SmsPart(it.send, it.delivery) })
    }
}

@Serializable
private class Ledger(
    var enabled: Boolean = false,
    val seen: MutableSet<String> = mutableSetOf(),
    val incoming: MutableList<SmsIncoming> = mutableListOf(),
    val outgoing: MutableMap<String, Attempt> = mutableMapOf(),
)

/**
 * The SMS key and file live separately from pairing. The platform refuses
 * a missing file with an existing key. Read, decide and replace under one
 * process lock, including across receiver invocations and screen recreation.
 * Never hold this lock across the radio submission or a request to Link.
 *
 * From 0.10.0 the key works while the screen is locked. A journal [kept] from
 * 0.8.0 or 0.9.x moves to it at the first open: read with the old key, write
 * with the new one and read back, then erase the old one. When both exist,
 * the new one wins.
 */
class SmsJournal(private val storage: PrivateStorage, private val kept: PrivateStorage? = null) {
    private companion object {
        val lock = Any()
        const val DEFAULT_PENDING_LIMIT = 8
    }
    /** The kept journal is gone, for this instance. */
    private var keptGone = kept == null
    // Ciphertext-validated cache guarded by [lock]: skips repeated Keystore AES-GCM
    // decrypts and JSON decodes when on-disk bytes, key handle, and binding match.
    private var cachedRaw: ByteArray? = null
    private var cachedKey: SecretKey? = null
    private var cachedBinding: String? = null
    private var cachedLedger: Ledger? = null
    private var callbackIndex: HashMap<String, Pair<String, PartCallbacks>>? = null
    internal var decryptCount: Int = 0
        private set

    private fun clearCache() {
        cachedRaw = null
        cachedKey = null
        cachedBinding = null
        cachedLedger = null
        callbackIndex = null
    }

    private fun indexCallbacks(ledger: Ledger): HashMap<String, Pair<String, PartCallbacks>> {
        val index = HashMap<String, Pair<String, PartCallbacks>>()
        for ((id, attempt) in ledger.outgoing) {
            for (part in attempt.callbacks) {
                val entry = id to part
                index[part.sent] = entry
                index[part.delivered] = entry
            }
        }
        return index
    }

    private fun cacheLedger(raw: ByteArray, key: SecretKey?, binding: String, ledger: Ledger) {
        cachedRaw = raw.copyOf()
        cachedKey = key
        cachedBinding = binding
        cachedLedger = ledger
        callbackIndex = indexCallbacks(ledger)
    }

    fun erase() = synchronized(lock) {
        clearCache()
        try {
            storage.erase()
        } finally {
            clearCache()
            kept?.erase()
            keptGone = true
        }
    }

    private fun domain(pair: Pairing) = "Link Gateway SMS v1\n${pair.claim.binding}".encodeToByteArray()

    private fun load(pair: Pairing): Ledger? {
        check(!pair.pending && !pair.changed)
        return open(pair)
    }

    private fun open(pair: Pairing): Ledger? {
        val raw = try {
            storage.read()
        } catch (e: Exception) {
            clearCache()
            // Only a move that stopped after creating the new key leaves it without a file.
            if (keptRecord() == null) throw e
            storage.erase()
            null
        }
        if (raw != null) {
            val key = storage.key(false)
            val priorRaw = cachedRaw
            val priorLedger = cachedLedger
            if (priorRaw != null && priorLedger != null && cachedBinding == pair.claim.binding &&
                key != null && key === cachedKey && raw.contentEquals(priorRaw)
            ) {
                dropKept()
                return priorLedger
            }
            clearCache()
            val ledger = decrypt(storage, raw, pair, key)
            cacheLedger(raw, key, pair.claim.binding, ledger)
            dropKept()
            return ledger
        }
        clearCache()
        val old = keptRecord() ?: return null
        val ledger = decrypt(checkNotNull(kept), old, pair)
        try {
            save(pair, ledger, first = true, cache = false)
            val verifiedRaw = checkNotNull(storage.read())
            val verifiedKey = storage.key(false)
            val check = decrypt(storage, verifiedRaw, pair, verifiedKey)
            check(Json.encodeToString(check) == Json.encodeToString(ledger))
            cacheLedger(verifiedRaw, verifiedKey, pair.claim.binding, ledger)
        } catch (e: Exception) {
            // Leave no half-moved journal: the kept one stays as it was.
            clearCache()
            runCatching { storage.erase() }
            throw e
        }
        dropKept()
        return ledger
    }

    private fun keptRecord(): ByteArray? {
        if (keptGone) return null
        return checkNotNull(kept).read() ?: run {
            keptGone = true
            null
        }
    }

    private fun dropKept() {
        if (keptGone) return
        try {
            checkNotNull(kept).erase()
            keptGone = true
        } catch (_: Exception) {
            // The new journal wins until the erase works.
        }
    }

    private fun decrypt(
        from: PrivateStorage,
        raw: ByteArray,
        pair: Pairing,
        loadedKey: SecretKey? = from.key(false),
    ): Ledger {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(loadedKey), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(domain(pair))
        val plain = cipher.doFinal(raw, 12, raw.size - 12)
        decryptCount++
        return try {
            Json.decodeFromString<Ledger>(plain.decodeToString(throwOnInvalidSequence = true))
        } finally { plain.fill(0) }
    }

    private fun save(pair: Pairing, ledger: Ledger, first: Boolean = false, cache: Boolean = true) {
        clearCache()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = checkNotNull(storage.key(first))
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        cipher.updateAAD(domain(pair))
        val plain = Json.encodeToString(ledger).encodeToByteArray()
        val sealed = try {
            cipher.iv + cipher.doFinal(plain)
        } finally { plain.fill(0) }
        storage.replace(sealed)
        if (cache) cacheLedger(sealed, key, pair.claim.binding, ledger)
    }

    // Only the confirmed switch can initialize storage. The cached switch
    // permits local buffering through outages, never a send or an upload.
    fun configure(pair: Pairing, enabled: Boolean) = synchronized(lock) {
        val previous = load(pair)
        if ((previous?.enabled ?: false) != enabled) {
            clearCache()
            val ledger = previous ?: Ledger()
            ledger.enabled = enabled
            save(pair, ledger, first = previous == null)
        }
    }

    private fun mac(pair: Pairing, direction: String) = Mac.getInstance("HmacSHA256").apply {
        init(SecretKeySpec(Base64.getUrlDecoder().decode(pair.claim.credential), algorithm))
        update(domain(pair))
        update(direction.encodeToByteArray())
    }

    fun receive(pair: Pairing, subscription: Int, format: String, parts: List<ReceivedPart>, received: Long): Boolean =
        synchronized(lock) {
            val ledger = load(pair) ?: return@synchronized false
            if (!ledger.enabled || subscription != pair.subscription) return@synchronized false
            require(parts.size in 1..MAX_SMS_PARTS && format in setOf("3gpp", "3gpp2"))
            val sender = parts.first().sender
            val mac = mac(pair, "incoming:$format")
            for (part in parts) {
                require(part.sender == sender && part.pdu.isNotEmpty())
                mac.update(ByteBuffer.allocate(12).putLong(part.timestamp).putInt(part.pdu.size).array())
                mac.update(part.pdu)
            }
            val key = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal())
            if (key in ledger.seen) return@synchronized false
            clearCache()
            ledger.seen.add(key)
            ledger.incoming += SmsIncoming.received(pair.claim.binding, newToken(), received, sender, parts.map { it.text })
            save(pair, ledger)
            TestEvidence.textIn(acknowledged = false)
            true
        }

    fun dispatch(pair: Pairing, command: SmsCommand, native: NativeSms, authorized: () -> Boolean) {
        val binding = pair.claim.binding
        if (binding != command.binding || !authorized()) return
        val parts: List<String>
        val callbacks: List<PartCallbacks>
        synchronized(lock) {
            val ledger = checkNotNull(load(pair))
            if (!ledger.enabled) return
            val fingerprint = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac(pair, "outgoing").doFinal(encode(command)))
            ledger.outgoing[command.id]?.let {
                check(it.fingerprint == fingerprint)
                clearCache()
                it.pending = true
                save(pair, ledger)
                return
            }
            val body = command.text()
            val divided = native.divide(pair.subscription, body)
            parts = divided.takeIf {
                it.size in 1..MAX_SMS_PARTS && it.none(String::isEmpty) && it.joinToString("") == body
            }.orEmpty()
            callbacks = List(parts.size) { PartCallbacks(newToken(), newToken()) }
            clearCache()
            ledger.outgoing[command.id] = Attempt(fingerprint, callbacks)
            save(pair, ledger)
        }
        // A crash, permission loss or thrown binder call leaves this ID
        // reserved forever. Only a callback can now prove submission.
        if (parts.isNotEmpty() && authorized()) {
            native.submit(pair.subscription, command.recipient(), parts, callbacks, authorized)
        }
    }

    fun callback(pair: Pairing, key: String, send: SmsSend? = null, delivery: SmsDelivery? = null): Boolean =
        synchronized(lock) {
            val ledger = load(pair) ?: return@synchronized false
            val (id, part) = callbackIndex?.get(key) ?: return@synchronized false
            val attempt = ledger.outgoing[id] ?: return@synchronized false
            val before = attempt.result(pair.claim.binding, id)
            when {
                key == part.sent && send != null && part.send == SmsSend.uncertain -> {
                    clearCache()
                    part.send = send
                }
                // A final report contradicts a refusal even if an earlier
                // upload of that refusal has already been acknowledged.
                key == part.delivered && delivery != null && part.delivery == SmsDelivery.unknown -> {
                    clearCache()
                    part.delivery = delivery
                }
                else -> return@synchronized false
            }
            val after = attempt.result(pair.claim.binding, id)
            if (before.send != after.send || before.delivery != after.delivery) attempt.pending = true
            save(pair, ledger)
            TestEvidence.textOut(after.send, after.delivery)
            attempt.pending
        }

    // Give a disputed refusal priority over any possible retry from Link.
    internal fun dispute(pair: Pairing): SmsResult? = synchronized(lock) {
        val ledger = checkNotNull(load(pair))
        ledger.outgoing.entries.firstOrNull { (_, attempt) ->
            attempt.pending && attempt.callbacks.any {
                it.send == SmsSend.failed && it.delivery != SmsDelivery.unknown
            }
        }?.let { it.value.result(pair.claim.binding, it.key) }
    }

    internal fun pending(pair: Pairing, limit: Int = DEFAULT_PENDING_LIMIT): List<Message> = synchronized(lock) {
        val ledger = checkNotNull(load(pair))
        if (!ledger.enabled || limit <= 0) return@synchronized emptyList()
        buildList {
            for ((id, attempt) in ledger.outgoing) {
                if (size >= limit) break
                if (attempt.pending) add(attempt.result(pair.claim.binding, id))
            }
            for (incoming in ledger.incoming) {
                if (size >= limit) break
                add(incoming)
            }
        }
    }

    /** Read only: received texts or send results Link hasn't acknowledged,
     * whether or not texts are on at Link. Forgetting or revoking deletes them. */
    fun waiting(pair: Pairing): Boolean = synchronized(lock) {
        val ledger = open(pair) ?: return@synchronized false
        ledger.incoming.isNotEmpty() || ledger.outgoing.values.any { it.pending }
    }

    /** Runs [action] only while nothing waits for Link, under the lock every receipt
     * and send result takes, so nothing can arrive between the check and the action. */
    fun <T> ifNothingWaiting(pair: Pairing, action: () -> T): T? = synchronized(lock) {
        if (waiting(pair)) null else action()
    }

    internal fun acknowledge(pair: Pairing, sent: Message) = synchronized(lock) {
        val ledger = checkNotNull(load(pair))
        clearCache()
        when (sent) {
            is SmsIncoming -> if (ledger.incoming.removeAll { it.id == sent.id }) TestEvidence.textIn(acknowledged = true)
            is SmsResult -> {
                val attempt = checkNotNull(ledger.outgoing[sent.id])
                // An older HTTP reply must not swallow a callback that
                // arrived while it was in flight.
                val latest = attempt.result(pair.claim.binding, sent.id)
                if (sent.send == latest.send && sent.delivery == latest.delivery) attempt.pending = false
            }
            else -> error("unexpected SMS response")
        }
        save(pair, ledger)
    }
}
