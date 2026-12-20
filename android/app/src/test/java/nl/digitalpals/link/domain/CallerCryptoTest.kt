package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The encrypted caller of call.incoming pushes against the vectors Go's contract tests read. */
class CallerCryptoTest {
    @Serializable
    data class Vector(val key: String, val callId: String, val nonce: String = "", val number: String = "", val caller: String, val why: String = "")

    @Serializable
    data class Vectors(val vectors: List<Vector>, val failures: List<Vector>)

    private val file: Vectors by lazy {
        LinkJson.decodeFromString(Vectors.serializer(), RepoFiles.text("server/callsvc/contract/testdata/push_caller.json"))
    }

    @Test
    fun everyVectorDecrypts() {
        assertTrue("expected the shared vectors", file.vectors.size >= 5)
        assertTrue("expected a withheld vector", file.vectors.any { it.number.isEmpty() })
        for (v in file.vectors) {
            assertTrue(v.key, CallerCrypto.validKey(v.key))
            assertEquals("vector with nonce ${v.nonce}", v.number, CallerCrypto.decrypt(v.key, v.callId, v.caller))
            // The nonce travels in front of the ciphertext.
            assertTrue(v.caller.startsWith(v.nonce))
        }
    }

    @Test
    fun everyFailureIsRefused() {
        val whys = file.failures.map { it.why }.toSet()
        for (expected in listOf("wrong_call_id", "wrong_key", "flipped_tag_byte", "flipped_ciphertext_byte", "too_short", "too_long", "padded", "not_base64url")) {
            assertTrue("vectors cover $expected", expected in whys)
        }
        for (f in file.failures) {
            assertNull(f.why, CallerCrypto.decrypt(f.key, f.callId, f.caller))
        }
    }

    @Test
    fun keysMustHaveTheIssuedShape() {
        val good = file.vectors.first().key
        assertTrue(CallerCrypto.validKey(good))
        assertFalse(CallerCrypto.validKey(null))
        assertFalse(CallerCrypto.validKey(""))
        assertFalse(CallerCrypto.validKey(good.dropLast(1)))
        assertFalse(CallerCrypto.validKey("$good="))
        assertFalse(CallerCrypto.validKey(good.replace('-', '+').replace('_', '/').replaceRange(0, 1, "+")))
        // Non-zero trailing bits: the same bytes Go's Strict decoder refuses.
        assertFalse(CallerCrypto.validKey(good.dropLast(1) + "f"))
        // A bad key never decrypts anything.
        val v = file.vectors.first()
        assertNull(CallerCrypto.decrypt(good.dropLast(1), v.callId, v.caller))
    }

    @Test
    fun aPushCallerNeverPrintsItsNumberOrName() {
        val shown = PushCaller("+31612345678", ContactMatch("Anna de Vries", "Mobile")).toString()
        assertFalse(shown.contains("12345678"))
        assertFalse(shown.contains("Anna"))
        assertEquals("PushCaller(no number)", PushCaller("").toString())
    }
}
