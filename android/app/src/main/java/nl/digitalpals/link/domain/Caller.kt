package nl.digitalpals.link.domain

import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The phone's side of the encrypted caller in a `call.incoming` push
 * (contract section 5.1; contract.DecryptCaller in
 * server/callsvc/contract/caller.go). Tested against
 * server/callsvc/contract/testdata/push_caller.json. Runs in the push handler
 * with no network: the number is known when the call is first shown, which is
 * what lets Do Not Disturb's “calls from contacts” decide.
 */
object CallerCrypto {
    const val AD_PREFIX = "link-caller-v1:"
    private const val KEY_BYTES = 32
    private const val NONCE_BYTES = 12
    private const val PLAIN_BYTES = 16
    private const val TAG_BYTES = 16
    private const val CALLER_BYTES = NONCE_BYTES + PLAIN_BYTES + TAG_BYTES

    /** 43: base64url without padding of 32 bytes. */
    const val KEY_LENGTH = 43

    /** 59: base64url without padding of 44 bytes. */
    const val CALLER_LENGTH = 59

    /** Whether [pushKey] has the push key's shape (what the server issues). */
    fun validKey(pushKey: String?): Boolean = pushKey != null && decodeStrict(pushKey, KEY_LENGTH, KEY_BYTES) != null

    /**
     * The caller's number, `""` for a withheld or unavailable caller, or null
     * when [caller] doesn't decrypt with this key for this call (the app then
     * treats it as absent).
     */
    fun decrypt(pushKey: String, callId: String, caller: String): String? {
        val key = decodeStrict(pushKey, KEY_LENGTH, KEY_BYTES) ?: return null
        val raw = decodeStrict(caller, CALLER_LENGTH, CALLER_BYTES) ?: return null
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, raw, 0, NONCE_BYTES))
            cipher.updateAAD((AD_PREFIX + callId).toByteArray(Charsets.US_ASCII))
            cipher.doFinal(raw, NONCE_BYTES, raw.size - NONCE_BYTES)
        } catch (e: GeneralSecurityException) {
            return null
        }
        val end = plain.indexOf(0.toByte()).let { if (it < 0) plain.size else it }
        return String(plain, 0, end, Charsets.ISO_8859_1)
    }

    /**
     * Go's base64.RawURLEncoding.Strict with an exact length: the URL alphabet,
     * no padding, and zero trailing bits (checked by encoding back).
     */
    private fun decodeStrict(s: String, length: Int, bytes: Int): ByteArray? {
        if (s.length != length) return null
        if (!s.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) return null
        val out = try {
            Base64.getUrlDecoder().decode(s)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (out.size != bytes) return null
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(out) != s) return null
        return out
    }
}

/**
 * The caller as known when the phone starts ringing, before any request: the
 * push's decrypted `caller`, or the event stream's view when its `call` event
 * came first. [number] is `""` when the caller is withheld or unavailable.
 */
data class PushCaller(val number: String, val contact: ContactMatch? = null) {
    /** Never prints the number or the name. */
    override fun toString(): String = "PushCaller(${if (number.isEmpty()) "no number" else Redact.number(number)})"
}
