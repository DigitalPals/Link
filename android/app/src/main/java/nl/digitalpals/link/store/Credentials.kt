package nl.digitalpals.link.store

import java.io.File
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import nl.digitalpals.link.api.LinkJson

/**
 * Everything enrollment hands the phone (design README section 7), and the
 * server address it uses now. Kept only inside [CredentialStore]'s encrypted
 * blob, never in preferences or logs.
 */
@Serializable
data class Credentials(
    val apiBase: String,
    val pin: String,
    val deviceId: String,
    val deviceName: String,
    val enrolledAt: String,
    val apiToken: String,
    val sipUsername: String,
    val sipPassword: String,
    val sipRealm: String,
    val sipPort: Int,
    val sipTransports: List<String>,
    /**
     * Decrypts the caller in call.incoming pushes (contract section 5.1). Null
     * for a phone enrolled before push keys existed, until it has asked for one.
     * Sealed with the rest, so the push handler reads it on a locked phone too.
     */
    val pushKey: String? = null,
    /**
     * The address this phone used before it was switched to [apiBase] (Settings ›
     * Server address), offered to switch back. Null until the first switch, and for
     * credentials saved by an older Link, which keep their address unchanged.
     */
    val previousApiBase: String? = null,
    /**
     * The server's addresses (contract 3.1, `server_addresses`) as `https://host:port/`, from the
     * enrollment answer and the last GET /v1/devices/self that listed any. Empty for credentials
     * saved by an older Link, or from an older server.
     */
    val serverAddresses: List<String> = emptyList(),
    /** The address enrolled with and those chosen in Settings › Server address, the latest first. */
    val chosenAddresses: List<String> = emptyList(),
) {
    /** Never prints the secrets. */
    override fun toString(): String = "Credentials(device=$deviceId)"
}

internal class MissingBoxKey : GeneralSecurityException("no key")
internal class DamagedBoxFrame : IllegalArgumentException("damaged credential blob")

/** Seals and opens small blobs. */
interface SecretBox {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
    fun destroy()
}

/**
 * AES-256-GCM under a non-exportable Android Keystore key: StrongBox when the
 * phone has it, and deliberately not bound to unlock or biometrics, so a
 * locked phone can still answer a call.
 */
class KeystoreSecretBox(private val alias: String = "link.credentials.v1") : SecretBox {
    private val keyStore: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return ByteBuffer.allocate(1 + iv.size + body.size).put(iv.size.toByte()).put(iv).put(body).array()
    }

    override fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < 14) throw DamagedBoxFrame()
        val buf = ByteBuffer.wrap(sealed)
        val ivLen = buf.get().toInt()
        if (ivLen !in 12..16 || sealed.size < 1 + ivLen + 16) throw DamagedBoxFrame()
        val iv = ByteArray(ivLen).also { buf.get(it) }
        val body = ByteArray(buf.remaining()).also { buf.get(it) }
        val key = keyStore.getKey(alias, null) as? SecretKey
            ?: if (!keyStore.containsAlias(alias)) throw MissingBoxKey() else throw GeneralSecurityException("key unavailable")
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }

    override fun destroy() {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun key(): SecretKey {
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        return try {
            generate(strongBox = true)
        } catch (e: ProviderException) {
            // No StrongBox on this phone (StrongBoxUnavailableException): the TEE key is next best.
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            alias,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .setUnlockedDeviceRequired(false)
            .setIsStrongBoxBacked(strongBox)
            .build()
        val gen = KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(spec)
        return gen.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}

/** The credential blob in `noBackupFilesDir`, sealed by [box]. */
class CredentialStore(private val file: File, private val box: SecretBox) {
    @Volatile
    private var cached: Credentials? = null

    @Synchronized
    fun load(): Credentials? {
        cached?.let { return it }
        if (!file.exists()) return null
        return try {
            val plain = box.open(file.readBytes())
            LinkJson.decodeFromString<Credentials>(plain.decodeToString()).also { cached = it }
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: ProviderException) {
            null
        } catch (e: BufferUnderflowException) {
            null
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    @Synchronized
    fun save(credentials: Credentials) {
        val sealed = box.seal(LinkJson.encodeToString(credentials).encodeToByteArray())
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(sealed)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("couldn't store credentials")
        }
        cached = credentials
    }

    /** Erases the blob and the key: the sign-out path. */
    @Synchronized
    fun clear() {
        cached = null
        file.delete()
        File(file.parentFile, file.name + ".tmp").delete()
        runCatching { box.destroy() }
    }
}
