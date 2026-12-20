package nl.digitalpals.link.store

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlinx.serialization.Serializable
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.WhatsAppPending

/**
 * This phone's WhatsApp sends (texts, and photos by their caption only) whose outcome isn't known yet, each with its Idempotency-Key
 * (contract 4.20, "One message, one key"): kept durably until the outcome is known, so a send
 * is only ever looked up, never made again with another key by accident.
 */
interface WhatsAppOutbox {
    /** A previous read couldn't recover the keys. Block saves until a successful load or clear. */
    val needsReload: Boolean get() = false

    val damaged: Boolean get() = false
    /** Only after confirmation. Recheck the file before moving anything. */
    fun setAside() { error("No damaged outbox") }

    fun load(): List<WhatsAppPending>

    /** Throws when it can't keep them: then nothing is sent. */
    fun save(records: List<WhatsAppPending>)
    fun clear()

    companion object {
        /** In memory only: tests. */
        fun memory(): WhatsAppOutbox = object : WhatsAppOutbox {
            private var held = emptyList<WhatsAppPending>()
            override fun load() = held
            override fun save(records: List<WhatsAppPending>) {
                held = records
            }
            override fun clear() {
                held = emptyList()
            }
        }
    }
}

/**
 * The outbox in `noBackupFilesDir`, sealed by [box] (a Keystore key of its own): it holds the
 * texts, so it is never in plain text on disk, in a backup or in a log.
 */
class SealedWhatsAppOutbox(
    private val file: File,
    private val box: SecretBox,
    private val deviceId: () -> String?,
) : WhatsAppOutbox {
    private val tmp = File(file.parentFile, file.name + ".tmp")

    @Volatile
    override var needsReload = false
        private set

    @Volatile
    override var damaged = false
        private set
    private var invalidKey = false
    private var salvage = emptyList<WhatsAppPending>()

    @Synchronized
    override fun load(): List<WhatsAppPending> {
        // An unavailable Keystore or a failed read isn't evidence of an empty outbox.
        // No subsequent save, even an empty one, may replace keys we didn't recover.
        needsReload = true
        damaged = false
        invalidKey = false
        salvage = emptyList()
        if (Files.notExists(file.toPath())) {
            needsReload = false
            return emptyList()
        }
        val device = deviceId()?.takeIf { it.isNotBlank() } ?: return emptyList()
        val plain = try {
            box.open(file.readBytes())
        } catch (e: Exception) {
            invalidKey = e is KeyPermanentlyInvalidatedException
            damaged = invalidKey || e is MissingBoxKey || e is DamagedBoxFrame || e is AEADBadTagException
            return emptyList()
        }
        val saved = try {
            LinkJson.decodeFromString(Envelope.serializer(), plain.decodeToString())
        } catch (_: IllegalArgumentException) {
            damaged = true
            return emptyList()
        }
        val records = if (saved.deviceId == device) saved.records.mapNotNull { it.pending() } else emptyList()
        if (saved.deviceId == device && records.size != saved.records.size) {
            salvage = records
            damaged = true
            return emptyList()
        }
        needsReload = false
        return records
    }

    @Synchronized
    override fun setAside() {
        check(damaged)
        load()
        if (!damaged) return // Readable after all, or temporarily unavailable.
        val aside = File(file.parentFile, file.name + ".damaged." + UUID.randomUUID())
        Files.deleteIfExists(tmp.toPath())
        if (invalidKey) box.destroy()
        Files.move(file.toPath(), aside.toPath(), StandardCopyOption.ATOMIC_MOVE)
        needsReload = false
        damaged = false
        try {
            if (salvage.isNotEmpty()) save(salvage)
        } catch (e: Exception) {
            // Keep the original in place for another attempt if saving the good records failed.
            needsReload = true
            Files.move(aside.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            damaged = true
            throw e
        } finally {
            salvage = emptyList()
        }
    }

    @Synchronized
    override fun save(records: List<WhatsAppPending>) {
        check(!needsReload) { "WhatsApp outbox needs to be read first" }
        if (records.isEmpty()) {
            Files.deleteIfExists(tmp.toPath())
            Files.deleteIfExists(file.toPath())
            return
        }
        val device = checkNotNull(deviceId()?.takeIf { it.isNotBlank() }) { "No active enrollment" }
        val contents = Envelope(device, records.map(Record::of))
        val sealed = box.seal(LinkJson.encodeToString(Envelope.serializer(), contents).encodeToByteArray())
        file.parentFile?.mkdirs()
        try {
            tmp.outputStream().use {
                it.write(sealed)
                it.fd.sync()
            }
            // Until this succeeds the previous keys must still be there, even on a full disk.
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    override fun clear() {
        file.delete()
        tmp.delete()
        file.parentFile?.listFiles()?.filter { it.name.startsWith(file.name + ".damaged.") }?.forEach { it.delete() }
        damaged = false
        salvage = emptyList()
        runCatching { box.destroy() }
        needsReload = false
    }

    @Serializable
    private data class Envelope(val deviceId: String, val records: List<Record>)

    @Serializable
    private data class Record(
        val key: String,
        val chatId: String? = null,
        val to: String? = null,
        val text: String,
        val createdAt: String,
        val state: String,
        val reason: String? = null,
        val epoch: String? = null,
        /** A photo's caption in [text]; the picture itself is never written here. */
        val photo: Boolean = false,
    ) {
        fun pending(): WhatsAppPending? {
            val at = runCatching { Instant.parse(createdAt) }.getOrNull() ?: return null
            val s = WhatsAppPending.State.entries.firstOrNull { it.name == state } ?: WhatsAppPending.State.UNSURE
            return WhatsAppPending(key, chatId, to, text, at, s, reason, epoch, photo)
        }

        override fun toString(): String = "Record(key=$key)"

        companion object {
            fun of(p: WhatsAppPending) = Record(p.key, p.chatId, p.to, p.text, p.createdAt.toString(), p.state.name, p.reason, p.epoch, p.photo)
        }
    }
}
