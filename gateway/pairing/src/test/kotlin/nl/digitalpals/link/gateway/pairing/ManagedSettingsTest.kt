package nl.digitalpals.link.gateway.pairing

import nl.digitalpals.link.gateway.contract.Panel
import nl.digitalpals.link.gateway.contract.SettingState
import org.junit.Assert.*
import org.junit.Test

class ManagedSettingsTest {
    private val saved = mutableMapOf<Profile, Backup>()
    private val original = Profile.entries.flatMap { it.targets.keys }.associateWith {
        when (it) {
            "ringer" -> 2
            "screen_off_timeout" -> 1_800_000
            "media" -> 25
            "doze_always_on", "notification_vibration_intensity" -> Int.MIN_VALUE
            "screensaver_enabled" -> 0
            else -> 1
        }
    }
    private val android = original.toMutableMap()
    private var idle = true
    private var failSave = false
    private var reject: String? = null
    private var refuseRead: String? = null
    private var interrupt: String? = null
    private val writes = mutableListOf<String>()
    private val access = object : SettingsAccess {
        override fun open(retry: Boolean) = true
        override fun close() = Unit
        override fun read(field: String) = android[field]?.takeUnless { field == refuseRead }
        override fun write(field: String, value: Int): Boolean {
            assertTrue(idle)
            assertTrue(saved.values.any { field in it.values })
            writes += field
            if (field == reject) return false
            android[field] = value
            if (field == interrupt) idle = false
            return true
        }
    }
    private val store = object : Backups {
        override fun read(profile: Profile) = saved[profile]
        override fun save(profile: Profile, backup: Backup?) {
            check(!failSave)
            if (backup == null) saved.remove(profile) else saved[profile] = backup
        }
    }

    private fun apply(profile: Profile, on: Boolean = true, reapply: Boolean = false) =
        ManagedSettings(access, store) { idle }.check(profile, on, reapply)

    @Test fun independentChoicesAndRestoreEvenAfterRestart() {
        for (profile in Profile.entries) {
            assertEquals(SettingState.applied, apply(profile))
            assertTrue(profile.targets.all { android[it.key] == it.value })
        }
        assertFalse("screensaver_enabled" in writes)
        writes.clear()
        for (profile in Profile.entries) assertEquals(SettingState.applied, apply(profile))
        assertTrue(writes.isEmpty())
        assertEquals(SettingState.off, apply(Profile.silent, false))
        assertEquals(0, android["media"])
        assertEquals(15_000, android["screen_off_timeout"])
        assertEquals(SettingState.off, apply(Profile.screen, false))
        assertEquals(SettingState.off, apply(Profile.media, false))
        assertEquals(original, android)
        assertTrue(saved.isEmpty())
    }

    @Test fun preservesManualChangesAndReapplyTakesANewBaseline() {
        apply(Profile.silent)
        android["ringer"] = 1
        writes.clear()
        assertEquals(SettingState.changed, apply(Profile.silent))
        assertTrue(writes.isEmpty())
        assertEquals(SettingState.applied, apply(Profile.silent, reapply = true))
        assertEquals(listOf("ringer"), writes)
        android["charging_sounds_enabled"] = Int.MIN_VALUE
        assertEquals(SettingState.off, apply(Profile.silent, false))
        assertEquals(original + mapOf("ringer" to 1, "charging_sounds_enabled" to Int.MIN_VALUE), android)
    }

    @Test fun failedWritesRollBackAndAnInterruptedRestoreCanResume() {
        reject = "charging_sounds_enabled"
        assertEquals(SettingState.unavailable, apply(Profile.silent))
        assertEquals(original, android)
        assertTrue(saved.isEmpty())
        reject = null
        apply(Profile.screen)
        reject = "doze_always_on"
        assertEquals(SettingState.unavailable, apply(Profile.screen, false))
        assertFalse(saved.getValue(Profile.screen).complete)
        reject = null
        assertEquals(SettingState.off, apply(Profile.screen, false))
        assertEquals(original, android)
    }

    @Test fun aCallInterruptingWritesDefersRecoveryUntilIdle() {
        interrupt = "screen_off_timeout"
        assertEquals(SettingState.pending, apply(Profile.screen))
        assertEquals(SettingState.pending, apply(Profile.screen, false))
        assertEquals(listOf(interrupt), writes)
        assertFalse(saved.getValue(Profile.screen).complete)
        idle = true
        interrupt = null
        assertEquals(SettingState.off, apply(Profile.screen, false))
        assertEquals(original, android)
    }

    @Test fun failedSnapshotOrSaveChangesNothing() {
        refuseRead = "doze_enabled"
        assertEquals(SettingState.unavailable, apply(Profile.screen))
        failSave = true
        assertTrue(runCatching { apply(Profile.media) }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun panelTimeExcludesDozeAndDoesNotCountStartingAsAWake() {
        var time = 0L
        val watch = ScreenWatch { time }
        watch.observe(Panel.on)
        time += 1_500
        watch.observe(Panel.doze)
        time += 200_000
        watch.observe(Panel.off)
        assertEquals(ScreenWatch.Snapshot(Panel.off, 1, 0), watch.snapshot())
        watch.observe(Panel.on)
        watch.observe(Panel.on)
        time += 5_500
        assertEquals(ScreenWatch.Snapshot(Panel.on, 7, 1), watch.snapshot())
    }
}
