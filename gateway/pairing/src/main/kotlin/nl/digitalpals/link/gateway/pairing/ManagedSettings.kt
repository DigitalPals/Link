package nl.digitalpals.link.gateway.pairing

import android.content.Context
import nl.digitalpals.link.gateway.contract.Management
import nl.digitalpals.link.gateway.contract.SettingState

/** Only this fixed table reaches the settings helper. Int.MIN_VALUE denotes a missing Android value. */
internal enum class Profile(val targets: Map<String, Int>) {
    silent(mapOf(
        "ringer" to 0, "vibrate_when_ringing" to 0, "ring_vibration_intensity" to 0,
        "notification_vibration_intensity" to 0, "charging_sounds_enabled" to 0,
        "charging_vibration_enabled" to 0, "haptic_feedback_enabled" to 0,
        "sound_effects_enabled" to 0, "lockscreen_sounds_enabled" to 0, "dtmf_tone" to 0,
    )),
    screen(mapOf(
        "screen_off_timeout" to 15_000, "stay_on_while_plugged_in" to 0,
        "screensaver_enabled" to 0, "doze_always_on" to 0, "doze_enabled" to 0,
        "doze_pulse_on_pick_up" to 0, "doze_tap_gesture" to 0, "doze_pulse_on_double_tap" to 0,
    )),
    media(mapOf("media" to 0));

    fun enabled(choice: Management) = when (this) {
        silent -> choice.silent
        screen -> choice.screen
        media -> choice.media
    }
}

/** App implementation binds a root-only service for one batch, even with Calls switched off. */
interface SettingsAccess {
    fun open(retry: Boolean): Boolean
    fun read(field: String): Int?
    fun write(field: String, value: Int): Boolean
    fun close()
}

internal data class Backup(val values: Map<String, Int>, val complete: Boolean)

internal interface Backups {
    fun read(profile: Profile): Backup?
    fun save(profile: Profile, backup: Backup?)
}

internal class AndroidBackups(context: Context) : Backups {
    private val app = Device.context(context)
    private fun prefs(profile: Profile) = Device.prefs(app, "original_${profile.name}")

    override fun read(profile: Profile): Backup? {
        val prefs = prefs(profile)
        if (!prefs.contains("complete")) return null
        val values = profile.targets.keys.filter { prefs.contains(it) }.associateWith { prefs.getInt(it, 0) }
        return Backup(values, prefs.getBoolean("complete", false))
    }

    override fun save(profile: Profile, backup: Backup?) {
        val edit = prefs(profile).edit().clear()
        if (backup != null) {
            edit.putBoolean("complete", backup.complete)
            backup.values.forEach { (key, value) -> edit.putInt(key, value) }
        }
        check(edit.commit())
    }
}

/**
 * One worker. A partial write is always rolled back before a new apply. Mark each owned field
 * before writing it. This also covers a process death between Android accepting a change and our
 * read-back. A field that was already at target needs no restore.
 */
internal class ManagedSettings(
    private val access: SettingsAccess,
    private val backups: Backups,
    private val idle: () -> Boolean,
) {
    fun check(profile: Profile, enabled: Boolean, reapply: Boolean): SettingState {
        val old = backups.read(profile)
        if (!enabled) return restore(profile, old)
        if (old != null && !old.complete) {
            val result = restore(profile, old)
            if (result != SettingState.off) return result
        }
        val targets = profile.targets
        val current = targets.keys.associateWith { access.read(it) ?: return SettingState.unavailable }
        val changed = current.filter { (key, value) -> targets[key] != value }
        if (old?.complete == true && !reapply) {
            return if (changed.isEmpty()) SettingState.applied else SettingState.changed
        }
        if (!idle()) return SettingState.pending
        // Explicit reapply takes a new baseline only for fields the owner changed manually.
        val original = old?.takeIf { it.complete }?.values.orEmpty().toMutableMap()
        if (changed.isEmpty()) {
            backups.save(profile, Backup(original, true))
            return SettingState.applied
        }
        try {
            for ((key, value) in changed) {
                if (!idle()) return SettingState.pending
                if (access.read(key) != value) return SettingState.changed
                original[key] = value
                backups.save(profile, Backup(original.toMap(), false))
                val target = targets.getValue(key)
                if (!idle()) return SettingState.pending
                if (!access.write(key, target) || access.read(key) != target) return SettingState.unavailable
            }
            if (targets.any { (key, value) -> access.read(key) != value }) return SettingState.unavailable
            backups.save(profile, Backup(original, true))
            return SettingState.applied
        } finally {
            // If a call interrupted this batch, leave the rollback pending until idle again.
            backups.read(profile)?.takeUnless { it.complete }?.let { restore(profile, it) }
        }
    }

    private fun restore(profile: Profile, backup: Backup?): SettingState {
        if (backup == null) return SettingState.off
        if (!idle()) return SettingState.pending
        val remaining = backup.values.toMutableMap()
        backups.save(profile, Backup(remaining.toMap(), false))
        for ((key, original) in backup.values.entries.reversed()) {
            val current = access.read(key) ?: return SettingState.unavailable
            if (current == profile.targets.getValue(key)) {
                if (!idle()) return SettingState.pending
                if (!access.write(key, original) || access.read(key) != original) return SettingState.unavailable
            }
            // A change made outside Gateway belongs to the owner. Never overwrite it.
            remaining.remove(key)
            backups.save(profile, Backup(remaining.toMap(), false))
        }
        backups.save(profile, null)
        return SettingState.off
    }
}
