package io.github.sparkcyf.voicesipagent.privileged.shell

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsField
import io.github.sparkcyf.voicesipagent.privileged.SettingsTable

/**
 * Fixed audio and settings operations executed inside the root service after caller and UID 0
 * verification and Binder identity clearing. Never touches call audio, voice/alarm streams,
 * audio mode, or Do Not Disturb policies.
 */
internal class PixelSettingsEngine(
    private val audio: AudioControl,
    private val settings: SettingsStore,
) {
    /** Narrow AudioManager + NotificationManager facade: ringer mode, DND read, STREAM_MUSIC only. */
    internal interface AudioControl {
        fun ringerMode(): Int?
        fun setRingerMode(mode: Int): Boolean
        fun interruptionFilter(): Int?
        fun mediaVolume(): Int?
        fun mediaVolumeRange(): IntRange?
        fun setMediaVolume(index: Int): Boolean
    }

    /** Narrow SettingsProvider facade taking only enum-owned table and key constants. */
    internal interface SettingsStore {
        fun get(table: SettingsTable, key: String): ReadResult
        fun put(table: SettingsTable, key: String, value: Int): Boolean
        fun delete(table: SettingsTable, key: String): Boolean

        sealed interface ReadResult {
            data class Value(val raw: String) : ReadResult
            data object Absent : ReadResult
            data object Error : ReadResult
        }
    }

    fun read(field: PixelSettingsField): Int? = when (field) {
        PixelSettingsField.RINGER -> readRinger()
        PixelSettingsField.MEDIA -> readMedia()
        else -> readSetting(field)
    }

    fun write(field: PixelSettingsField, value: Int): Boolean {
        if (!field.isValidWriteValue(value)) return false
        return when (field) {
            PixelSettingsField.RINGER -> writeRinger(value)
            PixelSettingsField.MEDIA -> writeMedia(value)
            else -> writeSetting(field, value)
        }
    }

    private fun readRinger(): Int? =
        audio.ringerMode()?.takeIf { PixelSettingsField.RINGER.isValidConcreteValue(it) }

    private fun writeRinger(value: Int): Boolean {
        if (!PixelSettingsField.RINGER.isValidConcreteValue(value)) return false
        // Refuse whenever Do Not Disturb is active or its state cannot be confirmed off.
        if (audio.interruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) return false
        val before = readRinger() ?: return false
        if (before == value) return true
        if (!audio.setRingerMode(value)) return false
        if (audio.interruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) {
            // Changing ringer mode changed DND: revert ringer mode without touching DND APIs.
            runCatching { audio.setRingerMode(before) }
            return false
        }
        return readRinger() == value
    }

    private fun readMedia(): Int? {
        val range = validMediaRange() ?: return null
        return audio.mediaVolume()?.takeIf { it in range }
    }

    private fun writeMedia(value: Int): Boolean {
        if (!PixelSettingsField.MEDIA.isValidConcreteValue(value)) return false
        val range = validMediaRange() ?: return false
        if (value !in range) return false
        if (!audio.setMediaVolume(value)) return false
        return audio.mediaVolume() == value
    }

    private fun validMediaRange(): IntRange? {
        val range = audio.mediaVolumeRange() ?: return null
        if (range.first < 0 || range.last < 0 || range.first > range.last) return null
        return range
    }

    private fun readSetting(field: PixelSettingsField): Int? {
        val table = field.table ?: return null
        return when (val result = settings.get(table, field.key)) {
            SettingsStore.ReadResult.Absent -> PixelSettingsField.ABSENT
            SettingsStore.ReadResult.Error -> null
            is SettingsStore.ReadResult.Value ->
                parseStrictInt(result.raw)?.takeIf { field.isValidConcreteValue(it) }
        }
    }

    private fun writeSetting(field: PixelSettingsField, value: Int): Boolean {
        val table = field.table ?: return false
        if (value == PixelSettingsField.ABSENT) {
            if (!settings.delete(table, field.key)) return false
            return settings.get(table, field.key) == SettingsStore.ReadResult.Absent
        }
        if (!field.isValidConcreteValue(value)) return false
        if (!settings.put(table, field.key, value)) return false
        return readSetting(field) == value
    }

    companion object {
        private val STRICT_INT = Regex("-?[0-9]{1,10}")

        internal fun parseStrictInt(raw: String): Int? {
            val trimmed = raw.trim()
            if (!STRICT_INT.matches(trimmed)) return null
            return trimmed.toIntOrNull()?.takeIf { it != PixelSettingsField.ABSENT }
        }
    }
}

/**
 * Production AudioManager + NotificationManager adapter for the root service. Uses Android's
 * system context when present in the root process so AudioService checks system policy access
 * without mutating process-global audio attribution or touching call audio.
 */
internal class AndroidAudioControl internal constructor(
    private val audioManager: AudioManager?,
    private val notificationManager: NotificationManager?,
    private val commands: CmdSettingsStore,
) : PixelSettingsEngine.AudioControl {
    constructor(context: Context) : this(
        audioManager = systemOrFallbackContext(context).getSystemService(AudioManager::class.java),
        notificationManager = systemOrFallbackContext(context).getSystemService(NotificationManager::class.java),
        commands = CmdSettingsStore(UserHandleCompat.userId(context.applicationInfo.uid)),
    )

    override fun ringerMode(): Int? = runCatching { audioManager?.ringerMode }.getOrNull()

    override fun setRingerMode(mode: Int): Boolean = commands.setRingerMode(mode)

    override fun interruptionFilter(): Int? =
        runCatching { notificationManager?.currentInterruptionFilter }.getOrNull()

    override fun mediaVolume(): Int? =
        runCatching { audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()

    override fun mediaVolumeRange(): IntRange? = runCatching {
        val am = checkNotNull(audioManager)
        val min = am.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (min < 0 || max < 0 || min > max) null else min..max
    }.getOrNull()

    override fun setMediaVolume(index: Int): Boolean = runCatching {
        checkNotNull(audioManager).setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
        true
    }.getOrDefault(false)

    companion object {
        private fun systemOrFallbackContext(fallback: Context): Context {
            val system = try {
                val at = Class.forName("android.app.ActivityThread")
                val thread = at.getMethod("currentActivityThread").invoke(null) ?: return fallback
                at.getMethod("getSystemContext").invoke(thread) as? Context
            } catch (_: Throwable) {
                null
            }
            return system ?: fallback
        }
    }
}

/**
 * Production SettingsProvider adapter for the root app_process. Uses fixed `cmd settings` argv
 * arrays (never a shell string, never caller-supplied keys) because a standalone app_process is
 * not an ActivityManager ProcessRecord and cannot acquire ContentProviders via ContentResolver.
 */
internal class CmdSettingsStore(
    private val userId: Int,
    private val run: (List<String>) -> ShellEnv.Result = { cmd ->
        ShellEnv.run(*cmd.toTypedArray(), timeoutSec = CMD_TIMEOUT_SECONDS)
    },
) : PixelSettingsEngine.SettingsStore {
    override fun get(table: SettingsTable, key: String): PixelSettingsEngine.SettingsStore.ReadResult {
        if (userId < 0) return PixelSettingsEngine.SettingsStore.ReadResult.Error
        val result = safeRun(commandForGet(table, key, userId))
            ?: return PixelSettingsEngine.SettingsStore.ReadResult.Error
        if (result.exit != 0) return PixelSettingsEngine.SettingsStore.ReadResult.Error
        val trimmed = result.out.trim()
        return when {
            trimmed == "null" -> PixelSettingsEngine.SettingsStore.ReadResult.Absent
            trimmed.isEmpty() -> PixelSettingsEngine.SettingsStore.ReadResult.Error
            else -> PixelSettingsEngine.SettingsStore.ReadResult.Value(trimmed)
        }
    }

    override fun put(table: SettingsTable, key: String, value: Int): Boolean {
        if (userId < 0) return false
        val result = safeRun(commandForPut(table, key, value, userId)) ?: return false
        return result.exit == 0
    }

    override fun delete(table: SettingsTable, key: String): Boolean {
        if (userId < 0) return false
        val result = safeRun(commandForDelete(table, key, userId)) ?: return false
        return result.exit == 0
    }

    /**
     * Android 17's public setter uses the external ringer path, which also starts
     * Do Not Disturb when entering Silent. The audio service command uses the
     * internal path like System UI. Refuse even that if System UI links the two.
     */
    fun setRingerMode(mode: Int): Boolean {
        val name = when (mode) {
            AudioManager.RINGER_MODE_NORMAL -> "NORMAL"
            AudioManager.RINGER_MODE_VIBRATE -> "VIBRATE"
            AudioManager.RINGER_MODE_SILENT -> {
                when (val policy = get(SettingsTable.SECURE, "sysui_do_not_disturb")) {
                    PixelSettingsEngine.SettingsStore.ReadResult.Absent -> Unit // Android 17 defaults to false.
                    is PixelSettingsEngine.SettingsStore.ReadResult.Value -> if (policy.raw != "0") return false
                    PixelSettingsEngine.SettingsStore.ReadResult.Error -> return false
                }
                "SILENT"
            }
            else -> return false
        }
        return safeRun(listOf("cmd", "audio", "set-ringer-mode", name))?.exit == 0
    }

    private fun safeRun(command: List<String>): ShellEnv.Result? =
        runCatching { run(command) }.getOrNull()

    companion object {
        const val CMD_TIMEOUT_SECONDS: Long = 5L

        internal fun commandForGet(table: SettingsTable, key: String, userId: Int): List<String> =
            if (table.perUser) listOf("cmd", "settings", "get", "--user", userId.toString(), table.cliName, key)
            else listOf("cmd", "settings", "get", table.cliName, key)

        internal fun commandForPut(table: SettingsTable, key: String, value: Int, userId: Int): List<String> =
            if (table.perUser) listOf("cmd", "settings", "put", "--user", userId.toString(), table.cliName, key, value.toString())
            else listOf("cmd", "settings", "put", table.cliName, key, value.toString())

        internal fun commandForDelete(table: SettingsTable, key: String, userId: Int): List<String> =
            if (table.perUser) listOf("cmd", "settings", "delete", "--user", userId.toString(), table.cliName, key)
            else listOf("cmd", "settings", "delete", table.cliName, key)
    }
}
