package nl.digitalpals.link.gateway.whombat

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Who sealed a box. The two directions have their own keys and additional data, so a box sent back never opens. */
internal enum class Direction(info: String, aadPrefix: String) {
    /** A request from Whombat's daemon. */
    TO_PHONE("whombat-link-gateway v1 daemon to phone", "whombat-link-gateway v1 request "),
    /** This Pixel's reply. */
    TO_DAEMON("whombat-link-gateway v1 phone to daemon", "whombat-link-gateway v1 response ");

    val info = info.encodeToByteArray()
    val aadPrefix = aadPrefix
}

/** One exchange's fresh values: this Pixel's challenge and the daemon's nonce. Both go into every key. */
internal class Exchange(val challenge: ByteArray, val nonce: ByteArray) {
    init { require(challenge.size == 16 && nonce.size == 16) }
}

/**
 * The boxes: AES-256-GCM, a key per direction and exchange from HKDF-SHA256 with the challenge and
 * the nonce as salt, a fixed all-zero GCM nonce (safe because each key seals one message) and the
 * exchange named in the additional data.
 */
internal object Boxes {
    const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8
    private val ZERO_NONCE = ByteArray(12)

    fun key(secret: ByteArray, direction: Direction, exchange: Exchange): ByteArray =
        Hkdf.derive(secret, exchange.challenge + exchange.nonce, direction.info, 32)

    fun additionalData(keyId: String, direction: Direction, exchange: Exchange): ByteArray =
        (direction.aadPrefix + keyId + " " + hex(exchange.challenge) + " " + hex(exchange.nonce)).encodeToByteArray()

    fun seal(secret: ByteArray, keyId: String, direction: Direction, exchange: Exchange, plain: ByteArray): ByteArray {
        val cipher = cipher(Cipher.ENCRYPT_MODE, secret, keyId, direction, exchange)
        return cipher.doFinal(plain)
    }

    /** The plaintext, or null when the box doesn't open: another key, exchange or direction, or changed bytes. */
    fun open(secret: ByteArray, keyId: String, direction: Direction, exchange: Exchange, box: ByteArray): ByteArray? {
        if (box.size < TAG_BYTES) return null
        return try {
            cipher(Cipher.DECRYPT_MODE, secret, keyId, direction, exchange).doFinal(box)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, secret: ByteArray, keyId: String, direction: Direction, exchange: Exchange): Cipher {
        val key = key(secret, direction, exchange)
        try {
            // A new Cipher for every box: each key is used once.
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, ZERO_NONCE))
                updateAAD(additionalData(keyId, direction, exchange))
            }
        } finally {
            key.fill(0)
        }
    }
}

/** HKDF with HMAC-SHA256 (RFC 5869). */
internal object Hkdf {
    private const val HMAC = "HmacSHA256"

    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(salt.isNotEmpty() && length in 1..255 * 32)
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(salt, HMAC))
        val prk = mac.doFinal(ikm)
        try {
            mac.init(SecretKeySpec(prk, HMAC))
            val out = ByteArray(length)
            var block = ByteArray(0)
            var at = 0
            var counter = 1
            while (at < length) {
                mac.update(block)
                mac.update(info)
                mac.update(counter.toByte())
                block.fill(0)
                block = mac.doFinal()
                val n = minOf(block.size, length - at)
                System.arraycopy(block, 0, out, at, n)
                at += n
                counter++
            }
            block.fill(0)
            return out
        } finally {
            prk.fill(0)
        }
    }
}
