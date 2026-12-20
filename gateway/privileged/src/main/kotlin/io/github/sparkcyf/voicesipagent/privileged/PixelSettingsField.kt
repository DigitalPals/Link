package io.github.sparkcyf.voicesipagent.privileged

/** Android SettingsProvider namespace for an allowlisted setting field. */
internal enum class SettingsTable(val cliName: String, val perUser: Boolean) {
    SECURE("secure", perUser = true),
    SYSTEM("system", perUser = true),
    GLOBAL("global", perUser = false),
}

private const val RINGER_SILENT_VALUE: Int = 0
private const val RINGER_VIBRATE_VALUE: Int = 1
private const val RINGER_NORMAL_VALUE: Int = 2
private const val MAX_VIBRATION_INTENSITY_VALUE: Int = 3
private const val MIN_SCREEN_OFF_TIMEOUT_MS_VALUE: Int = 10_000
private const val MAX_STAY_ON_PLUGGED_MASK_VALUE: Int = 15

/**
 * Closed allowlist of Pixel management fields. Every public field key maps to a fixed numeric ID
 * across Binder and a fixed Android API or SettingsProvider table+key inside the root service.
 * Caller-supplied strings never reach Android Settings or a subprocess.
 */
internal enum class PixelSettingsField(
    val id: Int,
    val key: String,
    val table: SettingsTable?,
    val minValue: Int,
    val maxValue: Int,
) {
    // AudioManager controls (not Android Settings entries; Int.MIN_VALUE is never valid).
    RINGER(1, "ringer", table = null, minValue = RINGER_SILENT_VALUE, maxValue = RINGER_NORMAL_VALUE),
    MEDIA(2, "media", table = null, minValue = 0, maxValue = Int.MAX_VALUE),

    // Settings.Secure (per-user)
    CHARGING_SOUNDS_ENABLED(3, "charging_sounds_enabled", SettingsTable.SECURE, 0, 1),
    CHARGING_VIBRATION_ENABLED(4, "charging_vibration_enabled", SettingsTable.SECURE, 0, 1),
    DOZE_ALWAYS_ON(5, "doze_always_on", SettingsTable.SECURE, 0, 1),
    DOZE_PULSE_ON_PICK_UP(6, "doze_pulse_on_pick_up", SettingsTable.SECURE, 0, 1),
    DOZE_TAP_GESTURE(7, "doze_tap_gesture", SettingsTable.SECURE, 0, 1),
    DOZE_PULSE_ON_DOUBLE_TAP(8, "doze_pulse_on_double_tap", SettingsTable.SECURE, 0, 1),
    DOZE_ENABLED(9, "doze_enabled", SettingsTable.SECURE, 0, 1),
    SCREENSAVER_ENABLED(10, "screensaver_enabled", SettingsTable.SECURE, 0, 1),

    // Settings.System (per-user)
    VIBRATE_WHEN_RINGING(11, "vibrate_when_ringing", SettingsTable.SYSTEM, 0, 1),
    RING_VIBRATION_INTENSITY(12, "ring_vibration_intensity", SettingsTable.SYSTEM, 0, MAX_VIBRATION_INTENSITY_VALUE),
    NOTIFICATION_VIBRATION_INTENSITY(13, "notification_vibration_intensity", SettingsTable.SYSTEM, 0, MAX_VIBRATION_INTENSITY_VALUE),
    HAPTIC_FEEDBACK_ENABLED(14, "haptic_feedback_enabled", SettingsTable.SYSTEM, 0, 1),
    SOUND_EFFECTS_ENABLED(15, "sound_effects_enabled", SettingsTable.SYSTEM, 0, 1),
    LOCKSCREEN_SOUNDS_ENABLED(16, "lockscreen_sounds_enabled", SettingsTable.SYSTEM, 0, 1),
    DTMF_TONE(17, "dtmf_tone", SettingsTable.SYSTEM, 0, 1),
    SCREEN_OFF_TIMEOUT(18, "screen_off_timeout", SettingsTable.SYSTEM, MIN_SCREEN_OFF_TIMEOUT_MS_VALUE, Int.MAX_VALUE),

    // Settings.Global (device-wide)
    STAY_ON_WHILE_PLUGGED_IN(19, "stay_on_while_plugged_in", SettingsTable.GLOBAL, 0, MAX_STAY_ON_PLUGGED_MASK_VALUE),
    ;

    val isSetting: Boolean get() = table != null

    /** Whether [value] is a valid concrete (non-absent) value for this field. */
    fun isValidConcreteValue(value: Int): Boolean =
        value != ABSENT && value in minValue..maxValue

    /** Whether [value] is acceptable as a write argument (including delete sentinel for settings). */
    fun isValidWriteValue(value: Int): Boolean =
        (isSetting && value == ABSENT) || isValidConcreteValue(value)

    /** Whether [value] is acceptable as a read result (including absent sentinel for settings). */
    fun isValidReadValue(value: Int): Boolean =
        (isSetting && value == ABSENT) || isValidConcreteValue(value)

    companion object {
        /** Sentinel returned by read() for an absent setting and passed to write() to delete it. */
        const val ABSENT: Int = Int.MIN_VALUE

        /** Out-of-band AIDL return value for readField() indicating a failure. */
        const val READ_FAILED: Long = Long.MIN_VALUE

        const val RINGER_SILENT: Int = RINGER_SILENT_VALUE
        const val RINGER_VIBRATE: Int = RINGER_VIBRATE_VALUE
        const val RINGER_NORMAL: Int = RINGER_NORMAL_VALUE
        const val MAX_VIBRATION_INTENSITY: Int = MAX_VIBRATION_INTENSITY_VALUE
        const val MIN_SCREEN_OFF_TIMEOUT_MS: Int = MIN_SCREEN_OFF_TIMEOUT_MS_VALUE
        const val MAX_STAY_ON_PLUGGED_MASK: Int = MAX_STAY_ON_PLUGGED_MASK_VALUE

        private val byKeyMap: Map<String, PixelSettingsField> = entries.associateBy { it.key }.also {
            check(it.size == entries.size) { "duplicate PixelSettingsField key" }
        }

        private val byIdMap: Map<Int, PixelSettingsField> = entries.associateBy { it.id }.also {
            check(it.size == entries.size) { "duplicate PixelSettingsField id" }
        }

        fun byKey(key: String): PixelSettingsField? = byKeyMap[key]

        fun byId(id: Int): PixelSettingsField? = byIdMap[id]
    }
}
