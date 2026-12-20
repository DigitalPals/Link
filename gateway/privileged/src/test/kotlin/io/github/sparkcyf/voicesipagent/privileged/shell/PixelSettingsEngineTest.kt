package io.github.sparkcyf.voicesipagent.privileged.shell

import android.app.NotificationManager
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsField
import io.github.sparkcyf.voicesipagent.privileged.SettingsTable
import org.junit.Assert.*
import org.junit.Test

class PixelSettingsEngineTest {
    private class FakeAudio : PixelSettingsEngine.AudioControl {
        var ringer: Int? = 2
        var filter: Int? = NotificationManager.INTERRUPTION_FILTER_ALL
        var media: Int? = 10
        var mediaRange: IntRange? = 0..25
        var setRingerResult = true
        var setMediaResult = true
        /** Optional side effect when setRingerMode is invoked (e.g., simulate DND change or ignored write). */
        var onSetRinger: ((Int) -> Unit)? = null
        var onSetMedia: ((Int) -> Unit)? = null

        val ringerWrites = mutableListOf<Int>()
        val mediaWrites = mutableListOf<Int>()

        override fun ringerMode(): Int? = ringer

        override fun setRingerMode(mode: Int): Boolean {
            ringerWrites += mode
            if (!setRingerResult) return false
            val hook = onSetRinger
            if (hook != null) hook(mode) else ringer = mode
            return true
        }

        override fun interruptionFilter(): Int? = filter

        override fun mediaVolume(): Int? = media

        override fun mediaVolumeRange(): IntRange? = mediaRange

        override fun setMediaVolume(index: Int): Boolean {
            mediaWrites += index
            if (!setMediaResult) return false
            val hook = onSetMedia
            if (hook != null) hook(index) else media = index
            return true
        }
    }

    private class FakeSettings : PixelSettingsEngine.SettingsStore {
        val values = mutableMapOf<Pair<SettingsTable, String>, String>()
        val getCalls = mutableListOf<Pair<SettingsTable, String>>()
        val putCalls = mutableListOf<Triple<SettingsTable, String, Int>>()
        val deleteCalls = mutableListOf<Pair<SettingsTable, String>>()
        var forceGetError = false
        var forcePutFail = false
        var forceDeleteFail = false
        var ignorePut = false
        var ignoreDelete = false

        override fun get(table: SettingsTable, key: String): PixelSettingsEngine.SettingsStore.ReadResult {
            getCalls += table to key
            if (forceGetError) return PixelSettingsEngine.SettingsStore.ReadResult.Error
            val v = values[table to key]
                ?: return PixelSettingsEngine.SettingsStore.ReadResult.Absent
            return PixelSettingsEngine.SettingsStore.ReadResult.Value(v)
        }

        override fun put(table: SettingsTable, key: String, value: Int): Boolean {
            putCalls += Triple(table, key, value)
            if (forcePutFail) return false
            if (!ignorePut) values[table to key] = value.toString()
            return true
        }

        override fun delete(table: SettingsTable, key: String): Boolean {
            deleteCalls += table to key
            if (forceDeleteFail) return false
            if (!ignoreDelete) values.remove(table to key)
            return true
        }
    }

    private val audio = FakeAudio()
    private val settings = FakeSettings()
    private val engine = PixelSettingsEngine(audio, settings)

    @Test fun allowlistContainsExactExpectedFieldsAndMappings() {
        val expected = mapOf(
            "ringer" to null,
            "media" to null,
            "charging_sounds_enabled" to SettingsTable.SECURE,
            "charging_vibration_enabled" to SettingsTable.SECURE,
            "doze_always_on" to SettingsTable.SECURE,
            "doze_pulse_on_pick_up" to SettingsTable.SECURE,
            "doze_tap_gesture" to SettingsTable.SECURE,
            "doze_pulse_on_double_tap" to SettingsTable.SECURE,
            "doze_enabled" to SettingsTable.SECURE,
            "screensaver_enabled" to SettingsTable.SECURE,
            "vibrate_when_ringing" to SettingsTable.SYSTEM,
            "ring_vibration_intensity" to SettingsTable.SYSTEM,
            "notification_vibration_intensity" to SettingsTable.SYSTEM,
            "haptic_feedback_enabled" to SettingsTable.SYSTEM,
            "sound_effects_enabled" to SettingsTable.SYSTEM,
            "lockscreen_sounds_enabled" to SettingsTable.SYSTEM,
            "dtmf_tone" to SettingsTable.SYSTEM,
            "screen_off_timeout" to SettingsTable.SYSTEM,
            "stay_on_while_plugged_in" to SettingsTable.GLOBAL,
        )
        assertEquals(19, PixelSettingsField.entries.size)
        assertEquals(expected, PixelSettingsField.entries.associate { it.key to it.table })
        for (field in PixelSettingsField.entries) {
            assertSame(field, PixelSettingsField.byKey(field.key))
            assertSame(field, PixelSettingsField.byId(field.id))
        }
        for (bad in listOf(
            "", " ", "RINGER", "ringer ", " ringer", "alarm", "voice", "zen_mode",
            "airplane_mode_on", "doze_enabled; id", "../ringer", "screen_off_timeout\n",
        )) {
            assertNull("unexpected match for '$bad'", PixelSettingsField.byKey(bad))
        }
        assertNull(PixelSettingsField.byId(0))
        assertNull(PixelSettingsField.byId(-1))
        assertNull(PixelSettingsField.byId(20))
    }

    @Test fun ringerReadsWritesAndAvoidsRedundantWrite() {
        assertEquals(2, engine.read(PixelSettingsField.RINGER))
        assertTrue(engine.write(PixelSettingsField.RINGER, 0))
        assertEquals(0, engine.read(PixelSettingsField.RINGER))
        assertEquals(listOf(0), audio.ringerWrites)

        // Already silent with DND off: must NOT call setRingerMode(0) again.
        assertTrue(engine.write(PixelSettingsField.RINGER, 0))
        assertEquals(listOf(0), audio.ringerWrites)

        assertTrue(engine.write(PixelSettingsField.RINGER, 1))
        assertEquals(1, engine.read(PixelSettingsField.RINGER))
        assertTrue(engine.write(PixelSettingsField.RINGER, 2))
        assertEquals(2, engine.read(PixelSettingsField.RINGER))
        assertEquals(listOf(0, 1, 2), audio.ringerWrites)
    }

    @Test fun ringerRejectsInvalidValuesAndSentinel() {
        for (bad in listOf(Int.MIN_VALUE, -1, 3, 100, Int.MAX_VALUE)) {
            assertFalse("value $bad should fail", engine.write(PixelSettingsField.RINGER, bad))
        }
        assertTrue(audio.ringerWrites.isEmpty())

        audio.ringer = 3
        assertNull(engine.read(PixelSettingsField.RINGER))
        audio.ringer = -1
        assertNull(engine.read(PixelSettingsField.RINGER))
        audio.ringer = null
        assertNull(engine.read(PixelSettingsField.RINGER))
    }

    @Test fun ringerRefusesWhenDndIsActiveOrUnknown() {
        val blockedFilters = listOf(
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            99,
            null,
        )
        for (filter in blockedFilters) {
            audio.filter = filter
            audio.ringer = 2
            assertFalse("filter=$filter should refuse write to 0", engine.write(PixelSettingsField.RINGER, 0))
            // Refused even when target matches current mode while DND is active.
            assertFalse("filter=$filter should refuse no-op write", engine.write(PixelSettingsField.RINGER, 2))
            // Reading still works when DND is active.
            assertEquals(2, engine.read(PixelSettingsField.RINGER))
        }
        assertTrue(audio.ringerWrites.isEmpty())
    }

    @Test fun ringerRevertsAndFailsIfWriteChangesDnd() {
        audio.ringer = 2
        audio.filter = NotificationManager.INTERRUPTION_FILTER_ALL
        audio.onSetRinger = { mode ->
            audio.ringer = mode
            if (mode == 0) audio.filter = NotificationManager.INTERRUPTION_FILTER_PRIORITY
        }

        assertFalse(engine.write(PixelSettingsField.RINGER, 0))
        // Attempted 0, detected DND activation, reverted to 2 without touching DND APIs.
        assertEquals(listOf(0, 2), audio.ringerWrites)
        assertEquals(2, audio.ringer)
    }

    @Test fun ringerFailsWhenAudioManagerRefusesOrReadbackDiffers() {
        audio.setRingerResult = false
        assertFalse(engine.write(PixelSettingsField.RINGER, 0))

        audio.setRingerResult = true
        audio.ringer = 2
        audio.onSetRinger = { /* silently ignored by Android */ }
        assertFalse(engine.write(PixelSettingsField.RINGER, 0))
    }

    @Test fun mediaVolumeEnforcesDynamicZeroToMaxBoundsAndReadback() {
        audio.mediaRange = 0..25
        audio.media = 25
        assertEquals(25, engine.read(PixelSettingsField.MEDIA))

        assertTrue(engine.write(PixelSettingsField.MEDIA, 0))
        assertEquals(0, engine.read(PixelSettingsField.MEDIA))
        assertTrue(engine.write(PixelSettingsField.MEDIA, 25))
        assertEquals(25, engine.read(PixelSettingsField.MEDIA))

        for (bad in listOf(Int.MIN_VALUE, -1, 26, 100, Int.MAX_VALUE)) {
            assertFalse("media=$bad should fail", engine.write(PixelSettingsField.MEDIA, bad))
        }
        assertEquals(listOf(0, 25), audio.mediaWrites)

        // Respects smaller max (e.g., 15) and non-zero min.
        audio.mediaRange = 1..15
        assertFalse(engine.write(PixelSettingsField.MEDIA, 0))
        assertFalse(engine.write(PixelSettingsField.MEDIA, 16))
        assertTrue(engine.write(PixelSettingsField.MEDIA, 1))
        assertTrue(engine.write(PixelSettingsField.MEDIA, 15))

        // Invalid range or out-of-range read returns null/false.
        audio.media = 20
        assertNull(engine.read(PixelSettingsField.MEDIA))
        audio.mediaRange = null
        assertNull(engine.read(PixelSettingsField.MEDIA))
        assertFalse(engine.write(PixelSettingsField.MEDIA, 5))

        audio.mediaRange = 0..25
        audio.media = 10
        audio.setMediaResult = false
        assertFalse(engine.write(PixelSettingsField.MEDIA, 0))

        audio.setMediaResult = true
        audio.onSetMedia = { /* ignored */ }
        assertFalse(engine.write(PixelSettingsField.MEDIA, 0))
    }

    @Test fun settingsReadWriteDeleteAndBoundariesWorkAcrossAllTables() {
        // Absent setting reads as Int.MIN_VALUE sentinel.
        for (field in PixelSettingsField.entries.filter { it.isSetting }) {
            assertEquals("absent ${field.key}", PixelSettingsField.ABSENT, engine.read(field))
        }

        // Boolean secure & system fields: 0 and 1 valid; -1, 2 rejected.
        val booleans = PixelSettingsField.entries.filter {
            it.isSetting && it.minValue == 0 && it.maxValue == 1
        }
        assertEquals(13, booleans.size)
        for (field in booleans) {
            assertTrue(engine.write(field, 0))
            assertEquals(0, engine.read(field))
            assertTrue(engine.write(field, 1))
            assertEquals(1, engine.read(field))
            assertFalse(engine.write(field, -1))
            assertFalse(engine.write(field, 2))
            // Delete via Int.MIN_VALUE restores absence.
            assertTrue(engine.write(field, PixelSettingsField.ABSENT))
            assertEquals(PixelSettingsField.ABSENT, engine.read(field))
        }

        // Vibration intensities: 0..3.
        for (field in listOf(
            PixelSettingsField.RING_VIBRATION_INTENSITY,
            PixelSettingsField.NOTIFICATION_VIBRATION_INTENSITY,
        )) {
            for (valid in 0..3) {
                assertTrue(engine.write(field, valid))
                assertEquals(valid, engine.read(field))
            }
            for (bad in listOf(-1, 4, 10)) {
                assertFalse(engine.write(field, bad))
            }
            assertTrue(engine.write(field, PixelSettingsField.ABSENT))
            assertEquals(PixelSettingsField.ABSENT, engine.read(field))
        }

        // screen_off_timeout: 10_000..Int.MAX_VALUE.
        for (valid in listOf(10_000, 15_000, 60_000, 1_800_000, Int.MAX_VALUE)) {
            assertTrue(engine.write(PixelSettingsField.SCREEN_OFF_TIMEOUT, valid))
            assertEquals(valid, engine.read(PixelSettingsField.SCREEN_OFF_TIMEOUT))
        }
        for (bad in listOf(-1, 0, 15, 9_999)) {
            assertFalse("timeout=$bad should fail", engine.write(PixelSettingsField.SCREEN_OFF_TIMEOUT, bad))
        }
        assertTrue(engine.write(PixelSettingsField.SCREEN_OFF_TIMEOUT, PixelSettingsField.ABSENT))
        assertEquals(PixelSettingsField.ABSENT, engine.read(PixelSettingsField.SCREEN_OFF_TIMEOUT))

        // stay_on_while_plugged_in: global bitmask 0..15.
        for (valid in listOf(0, 1, 2, 3, 4, 7, 8, 15)) {
            assertTrue(engine.write(PixelSettingsField.STAY_ON_WHILE_PLUGGED_IN, valid))
            assertEquals(valid, engine.read(PixelSettingsField.STAY_ON_WHILE_PLUGGED_IN))
        }
        for (bad in listOf(-1, 16, 31)) {
            assertFalse(engine.write(PixelSettingsField.STAY_ON_WHILE_PLUGGED_IN, bad))
        }
        assertTrue(engine.write(PixelSettingsField.STAY_ON_WHILE_PLUGGED_IN, PixelSettingsField.ABSENT))
        assertEquals(PixelSettingsField.ABSENT, engine.read(PixelSettingsField.STAY_ON_WHILE_PLUGGED_IN))
    }

    @Test fun settingsFailureMalformedOutputAndReadbackMismatchReturnFailure() {
        val field = PixelSettingsField.DOZE_ALWAYS_ON
        val key = SettingsTable.SECURE to field.key

        // Malformed or out-of-range stored values return null.
        for (raw in listOf("", " ", "true", "false", "1.0", "2", "-1", "-2147483648", "1\n0", "99999999999")) {
            settings.values[key] = raw
            assertNull("raw='$raw' should fail", engine.read(field))
        }

        // Command error on read.
        settings.values[key] = "1"
        settings.forceGetError = true
        assertNull(engine.read(field))
        settings.forceGetError = false

        // Put fails or ignored on readback.
        settings.forcePutFail = true
        assertFalse(engine.write(field, 0))
        settings.forcePutFail = false

        settings.ignorePut = true
        assertFalse(engine.write(field, 0))
        settings.ignorePut = false

        // Delete fails or entry still present on readback.
        settings.forceDeleteFail = true
        assertFalse(engine.write(field, PixelSettingsField.ABSENT))
        settings.forceDeleteFail = false

        settings.ignoreDelete = true
        assertFalse(engine.write(field, PixelSettingsField.ABSENT))
        settings.ignoreDelete = false
    }

    @Test fun cmdSettingsStoreBuildsFixedArgvAndParsesOutput() {
        val invoked = mutableListOf<List<String>>()
        var nextResult = ShellEnv.Result(0, "null\n")
        val store = CmdSettingsStore(userId = 10) { cmd ->
            invoked += cmd
            nextResult
        }

        assertEquals(
            PixelSettingsEngine.SettingsStore.ReadResult.Absent,
            store.get(SettingsTable.SECURE, "doze_always_on"),
        )
        assertEquals(
            listOf("cmd", "settings", "get", "--user", "10", "secure", "doze_always_on"),
            invoked.removeLast(),
        )

        nextResult = ShellEnv.Result(0, "15000\n")
        assertEquals(
            PixelSettingsEngine.SettingsStore.ReadResult.Value("15000"),
            store.get(SettingsTable.SYSTEM, "screen_off_timeout"),
        )
        assertEquals(
            listOf("cmd", "settings", "get", "--user", "10", "system", "screen_off_timeout"),
            invoked.removeLast(),
        )

        // Global omits --user.
        nextResult = ShellEnv.Result(0, "0\n")
        assertEquals(
            PixelSettingsEngine.SettingsStore.ReadResult.Value("0"),
            store.get(SettingsTable.GLOBAL, "stay_on_while_plugged_in"),
        )
        assertEquals(
            listOf("cmd", "settings", "get", "global", "stay_on_while_plugged_in"),
            invoked.removeLast(),
        )

        nextResult = ShellEnv.Result(0, "")
        assertTrue(store.put(SettingsTable.SECURE, "doze_enabled", 0))
        assertEquals(
            listOf("cmd", "settings", "put", "--user", "10", "secure", "doze_enabled", "0"),
            invoked.removeLast(),
        )

        assertTrue(store.put(SettingsTable.GLOBAL, "stay_on_while_plugged_in", 0))
        assertEquals(
            listOf("cmd", "settings", "put", "global", "stay_on_while_plugged_in", "0"),
            invoked.removeLast(),
        )

        nextResult = ShellEnv.Result(0, "Deleted 1 rows\n")
        assertTrue(store.delete(SettingsTable.SYSTEM, "dtmf_tone"))
        assertEquals(
            listOf("cmd", "settings", "delete", "--user", "10", "system", "dtmf_tone"),
            invoked.removeLast(),
        )

        assertTrue(store.delete(SettingsTable.GLOBAL, "stay_on_while_plugged_in"))
        assertEquals(
            listOf("cmd", "settings", "delete", "global", "stay_on_while_plugged_in"),
            invoked.removeLast(),
        )

        // Errors, empty output, timeouts, exceptions, and negative userId fail cleanly.
        nextResult = ShellEnv.Result(1, "SecurityException")
        assertEquals(PixelSettingsEngine.SettingsStore.ReadResult.Error, store.get(SettingsTable.SECURE, "doze_enabled"))
        assertFalse(store.put(SettingsTable.SECURE, "doze_enabled", 0))
        assertFalse(store.delete(SettingsTable.SECURE, "doze_enabled"))

        nextResult = ShellEnv.Result(0, "   \n")
        assertEquals(PixelSettingsEngine.SettingsStore.ReadResult.Error, store.get(SettingsTable.SECURE, "doze_enabled"))

        nextResult = ShellEnv.Result(0, "null\nwarning: extra line\n")
        assertEquals(
            PixelSettingsEngine.SettingsStore.ReadResult.Value("null\nwarning: extra line"),
            store.get(SettingsTable.SECURE, "doze_enabled"),
        )

        val throwing = CmdSettingsStore(userId = 0) { error("exec failed") }
        assertEquals(PixelSettingsEngine.SettingsStore.ReadResult.Error, throwing.get(SettingsTable.GLOBAL, "stay_on_while_plugged_in"))
        assertFalse(throwing.put(SettingsTable.GLOBAL, "stay_on_while_plugged_in", 0))
        assertFalse(throwing.delete(SettingsTable.GLOBAL, "stay_on_while_plugged_in"))

        val negativeUser = CmdSettingsStore(userId = -1) { error("should not execute") }
        assertEquals(PixelSettingsEngine.SettingsStore.ReadResult.Error, negativeUser.get(SettingsTable.SECURE, "doze_enabled"))
        assertFalse(negativeUser.put(SettingsTable.SECURE, "doze_enabled", 0))
        assertFalse(negativeUser.delete(SettingsTable.SECURE, "doze_enabled"))
    }
}
