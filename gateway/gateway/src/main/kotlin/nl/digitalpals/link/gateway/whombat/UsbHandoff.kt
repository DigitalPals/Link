package nl.digitalpals.link.gateway.whombat

import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.MGF1ParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** The only variable bytes in this DER SubjectPublicKeyInfo are the 256 bytes of the modulus. */
internal object UsbHandoff {
    private val prefix = Base64.getDecoder().decode("MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA")
    private val exponent = byteArrayOf(2, 3, 1, 0, 1)

    fun read(body: ByteArray): BigInteger {
        require(body.size <= WhombatUsb.MAX_PAIR_REQUEST)
        val fields = Fields(StrictJson.parse(body))
        fields.int("v", 1..1)
        val key = fields.string("public_key")
        fields.done()
        require(key.length == 392)
        val der = Base64.getDecoder().decode(key)
        require(der.size == 294 && Base64.getEncoder().encodeToString(der) == key)
        require(der.copyOfRange(0, prefix.size).contentEquals(prefix))
        val end = der.size - exponent.size
        require(der.copyOfRange(end, der.size).contentEquals(exponent))
        return BigInteger(1, der.copyOfRange(prefix.size, end)).also {
            require(it.bitLength() == 2048 && it.testBit(0))
        }
    }

    fun wrap(modulus: BigInteger, secret: ByteArray): ByteArray {
        val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, BigInteger.valueOf(65537)))
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        return cipher.doFinal(secret)
    }
}
