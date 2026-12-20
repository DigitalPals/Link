package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.PrivateStorage

/**
 * One encrypted record in this app's no-backup folder, under its own Android Keystore key.
 *
 * From 0.10.0 (design 5.2): the pairing lives in device-protected storage under a key without an
 * unlocked-device or user-authentication requirement, so calls come back after a restart before
 * anyone unlocks the Pixel. The text journal stays in credential-protected storage, under a key
 * that also works while the screen is locked. The 0.8.0 and 0.9.x records are only read to move them.
 */
internal class AndroidStorage private constructor(
    private val context: Context,
    private val name: String,
    private val alias: String,
    private val maximum: Int,
    private val unlockRequired: Boolean,
) : PrivateStorage {
    internal val directory: File get() = context.noBackupFilesDir
    private val file get() = File(directory, name)
    private val keyLock = Any()
    @Volatile private var cachedKeyStore: KeyStore? = null
    private var cachedKey: SecretKey? = null

    private fun keyStore(): KeyStore = cachedKeyStore ?: synchronized(keyLock) {
        cachedKeyStore ?: KeyStore.getInstance(PROVIDER).apply { load(null) }.also { cachedKeyStore = it }
    }

    override fun read(): ByteArray? {
        if (!file.exists()) {
            synchronized(keyLock) { cachedKey = null }
            check(!keyStore().containsAlias(alias))
            return null
        }
        check(file.length() in 29L..maximum.toLong())
        return file.readBytes()
    }

    override fun key(create: Boolean): SecretKey? {
        // Only the old records were created with the unlock requirement. Nothing creates them any more.
        check(!create || !unlockRequired)
        synchronized(keyLock) {
            cachedKey?.let { return it }
            val existing = keyStore().getKey(alias, null) as? SecretKey
            if (existing != null) {
                cachedKey = existing
                return existing
            }
            if (!create) return null
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(spec(alias))
                generateKey()
            }.also { cachedKey = it }
        }
    }

    override fun replace(bytes: ByteArray) {
        check(bytes.size <= maximum)
        val temp = File(directory, "$name.new")
        try {
            temp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Os.rename(temp.path, file.path)
            sync()
        } finally {
            temp.delete()
        }
    }

    override fun erase() {
        // Either deletion prevents reuse. Attempt both even if one store fails.
        synchronized(keyLock) { cachedKey = null }
        try {
            keyStore().deleteEntry(alias)
        } finally {
            synchronized(keyLock) { cachedKey = null }
            check(!file.exists() || file.delete())
            File(directory, "$name.new").delete()
            sync()
        }
    }

    private fun sync() {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }

    internal companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val PAIRING_MAX = 2048
        const val TEXTS_MAX = 16 * 1024 * 1024
        const val WHOMBAT_MAX = 256

        /** The key for every record from 0.10.0: AES-256-GCM, no unlock or authentication requirement. */
        fun spec(alias: String): KeyGenParameterSpec =
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUnlockedDeviceRequired(false)
                .setUserAuthenticationRequired(false)
                .build()

        /** The pairing, readable from boot. */
        fun pairing(context: Context) =
            AndroidStorage(Device.context(context), "pairing2", "link.gateway.pairing.v2", PAIRING_MAX, false)

        /** The pairing as 0.8.0 and 0.9.x saved it, readable after the first unlock. Only for the move. */
        fun keptPairing(context: Context) =
            AndroidStorage(credential(context), "pairing", "link.gateway.pairing.v1", PAIRING_MAX, true)

        /**
         * Whombat over USB's secret, readable from boot like the pairing, under a key of its own. Separate
         * from the Link pairing: making, replacing or erasing it never touches Link's record or key.
         */
        fun whombat(context: Context) =
            AndroidStorage(Device.context(context), "whombat_usb", "link.gateway.whombat.usb.v1", WHOMBAT_MAX, false)

        /** Received texts and send results: after the first unlock, also while the screen is locked. */
        fun texts(context: Context) = AndroidStorage(credential(context), "sms2", "link.gateway.sms.v2", TEXTS_MAX, false)

        /** The text journal as 0.8.0 and 0.9.x saved it. Only for the move. */
        fun keptTexts(context: Context) = AndroidStorage(credential(context), "sms", "link.gateway.sms.v1", TEXTS_MAX, true)

        private fun credential(context: Context) = context.applicationContext.also { require(!it.isDeviceProtectedStorage) }
    }
}
