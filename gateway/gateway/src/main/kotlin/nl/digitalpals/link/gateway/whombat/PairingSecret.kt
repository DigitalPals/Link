package nl.digitalpals.link.gateway.whombat

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The pairing secret: 16 random bytes this Pixel makes when the owner turns *Whombat over USB* on.
 * The owner types its [code] into Whombat; it never crosses a network. Keep it in device-protected
 * storage ([export]) so the listener works before the first unlock, and never log, copy, share or
 * notify it: [toString] hides it.
 */
class PairingSecret private constructor(private val bytes: ByteArray) {
    /** Names the pairing without revealing it: 16 lower-case hex characters, sent in the clear. */
    val keyId: String = hex(Hkdf.derive(bytes, ByteArray(HKDF_HASH), KEY_ID_INFO, KEY_ID_BYTES))
    internal val keyIdBytes: ByteArray = keyId.encodeToByteArray()

    /** The code as this Pixel shows it, on its own screen only: 8 groups of 4 lower-case hex characters. */
    fun code(): String = hex(bytes).chunked(4).joinToString(" ")

    /** A copy of the secret for device-protected storage. Wipe the copy once written. */
    fun export(): ByteArray = bytes.copyOf()

    /** Whether [keyId] (as sent, in ASCII) names this pairing, in constant time. */
    internal fun names(keyId: ByteArray): Boolean = MessageDigest.isEqual(keyIdBytes, keyId)

    internal fun seal(direction: Direction, exchange: Exchange, plain: ByteArray): ByteArray =
        Boxes.seal(bytes, keyId, direction, exchange, plain)

    internal fun open(direction: Direction, exchange: Exchange, box: ByteArray): ByteArray? =
        Boxes.open(bytes, keyId, direction, exchange, box)

    internal fun key(direction: Direction, exchange: Exchange): ByteArray = Boxes.key(bytes, direction, exchange)

    /** The same secret, compared in constant time. */
    override fun equals(other: Any?) = other is PairingSecret && MessageDigest.isEqual(bytes, other.bytes)

    override fun hashCode() = keyId.hashCode()

    override fun toString() = "PairingSecret(…)"

    companion object {
        const val SIZE = 16
        private const val KEY_ID_BYTES = 8
        private const val HKDF_HASH = 32
        private val KEY_ID_INFO = "whombat-link-gateway v1 key id".encodeToByteArray()
        /** The most characters [parse] reads, so a pasted page costs nothing. */
        private const val MAX_CODE_INPUT = 80

        /** A new secret from the system's secure random source. */
        fun generate(random: SecureRandom = SecureRandom()): PairingSecret =
            ByteArray(SIZE).also(random::nextBytes).let(::PairingSecret)

        /** The secret [export] gave, read back from storage. Copies [stored]. */
        fun fromBytes(stored: ByteArray): PairingSecret {
            require(stored.size == SIZE)
            return PairingSecret(stored.copyOf())
        }

        /**
         * A code as Whombat reads it: 32 hex characters in either case, with spaces, tabs, line breaks
         * or dashes between them, nothing else. Null for anything else.
         */
        fun parse(code: CharSequence): PairingSecret? {
            if (code.length > MAX_CODE_INPUT) return null
            val out = ByteArray(SIZE)
            var digits = 0
            for (c in code) {
                val value = when (c) {
                    ' ', '\t', '\r', '\n', '-' -> continue
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> return null
                }
                if (digits == 2 * SIZE) return null
                out[digits / 2] = (out[digits / 2].toInt() or (value shl if (digits % 2 == 0) 4 else 0)).toByte()
                digits++
            }
            return if (digits == 2 * SIZE) PairingSecret(out) else null
        }
    }
}

private val HEX = "0123456789abcdef".toCharArray()

internal fun hex(bytes: ByteArray): String {
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val b = bytes[i].toInt() and 0xff
        out[2 * i] = HEX[b ushr 4]
        out[2 * i + 1] = HEX[b and 0xf]
    }
    return String(out)
}

/** Lower-case hex of exactly [bytes] bytes, or null. */
internal fun unhex(text: String, bytes: Int): ByteArray? {
    if (text.length != 2 * bytes) return null
    val out = ByteArray(bytes)
    for (i in 0 until bytes) {
        val hi = nibble(text[2 * i])
        val lo = nibble(text[2 * i + 1])
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private fun nibble(c: Char) = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    else -> -1
}

internal fun isHex(text: String, bytes: Int) = unhex(text, bytes) != null
