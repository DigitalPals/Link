package io.github.sparkcyf.voicesipagent.privileged.shell

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsBridge
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsField
import io.github.sparkcyf.voicesipagent.privileged.SettingsTable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidAudioControlTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    private val unusedSettings = object : PixelSettingsEngine.SettingsStore {
        override fun get(table: SettingsTable, key: String) = error("settings should not be called")
        override fun put(table: SettingsTable, key: String, value: Int) = error("settings should not be called")
        override fun delete(table: SettingsTable, key: String) = error("settings should not be called")
    }

    @Test fun ringerAndMediaUseAudioManagerAndPreserveVoiceAlarmsAndDnd() {
        val am = checkNotNull(app.getSystemService(AudioManager::class.java))
        val nm = checkNotNull(app.getSystemService(NotificationManager::class.java))

        fun setDndFilter(filter: Int) {
            shadowOf(nm).setNotificationPolicyAccessGranted(true)
            nm.setInterruptionFilter(filter)
            shadowOf(nm).setNotificationPolicyAccessGranted(false)
        }

        setDndFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        am.ringerMode = AudioManager.RINGER_MODE_NORMAL
        am.mode = AudioManager.MODE_NORMAL
        val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        assertTrue(maxMusic > 0)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, maxMusic, 0)
        val initialVoiceVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val initialVoiceMuted = am.isStreamMute(AudioManager.STREAM_VOICE_CALL)
        val initialAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)

        val commands = CmdSettingsStore(0) { argv ->
            when (argv) {
                listOf("cmd", "settings", "get", "--user", "0", "secure", "sysui_do_not_disturb") -> ShellEnv.Result(0, "null")
                listOf("cmd", "audio", "set-ringer-mode", "SILENT") -> {
                    am.ringerMode = AudioManager.RINGER_MODE_SILENT
                    ShellEnv.Result(0, "")
                }
                listOf("cmd", "audio", "set-ringer-mode", "NORMAL") -> {
                    am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                    ShellEnv.Result(0, "")
                }
                else -> error("unexpected command")
            }
        }
        val engine = PixelSettingsEngine(AndroidAudioControl(am, nm, commands), unusedSettings)

        assertEquals(AudioManager.RINGER_MODE_NORMAL, engine.read(PixelSettingsField.RINGER))
        assertEquals(maxMusic, engine.read(PixelSettingsField.MEDIA))

        // Silence ringer and mute media stream.
        assertTrue(engine.write(PixelSettingsField.RINGER, AudioManager.RINGER_MODE_SILENT))
        assertTrue(engine.write(PixelSettingsField.MEDIA, 0))
        assertEquals(AudioManager.RINGER_MODE_SILENT, am.ringerMode)
        assertEquals(0, am.getStreamVolume(AudioManager.STREAM_MUSIC))

        // Out-of-range media volume rejected.
        assertFalse(engine.write(PixelSettingsField.MEDIA, maxMusic + 1))
        assertFalse(engine.write(PixelSettingsField.MEDIA, -1))
        assertFalse(engine.write(PixelSettingsField.MEDIA, Int.MIN_VALUE))

        // Voice call stream, alarm stream, audio mode, and DND filter are untouched.
        assertEquals(initialVoiceVol, am.getStreamVolume(AudioManager.STREAM_VOICE_CALL))
        assertEquals(initialVoiceMuted, am.isStreamMute(AudioManager.STREAM_VOICE_CALL))
        assertEquals(initialAlarmVol, am.getStreamVolume(AudioManager.STREAM_ALARM))
        assertEquals(AudioManager.MODE_NORMAL, am.mode)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, nm.currentInterruptionFilter)
        assertFalse(nm.isNotificationPolicyAccessGranted)

        // When DND is active, ringer write is refused and DND stays unchanged.
        setDndFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        assertFalse(engine.write(PixelSettingsField.RINGER, AudioManager.RINGER_MODE_NORMAL))
        assertEquals(AudioManager.RINGER_MODE_SILENT, am.ringerMode)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, nm.currentInterruptionFilter)

        // Restoring once DND is off works.
        setDndFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        assertTrue(engine.write(PixelSettingsField.RINGER, AudioManager.RINGER_MODE_NORMAL))
        assertTrue(engine.write(PixelSettingsField.MEDIA, maxMusic))
        assertEquals(AudioManager.RINGER_MODE_NORMAL, am.ringerMode)
        assertEquals(maxMusic, am.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test fun silentRefusesLinkedOrUnreadableDoNotDisturbPolicy() {
        var policy = ShellEnv.Result(0, "1")
        val audio = mutableListOf<List<String>>()
        val commands = CmdSettingsStore(10) { argv ->
            if (argv == listOf("cmd", "settings", "get", "--user", "10", "secure", "sysui_do_not_disturb")) {
                policy
            } else {
                audio += argv
                ShellEnv.Result(0, "")
            }
        }
        assertFalse(commands.setRingerMode(AudioManager.RINGER_MODE_SILENT))
        policy = ShellEnv.Result(1, "")
        assertFalse(commands.setRingerMode(AudioManager.RINGER_MODE_SILENT))
        policy = ShellEnv.Result(0, "unknown")
        assertFalse(commands.setRingerMode(AudioManager.RINGER_MODE_SILENT))
        assertFalse(commands.setRingerMode(55))
        assertTrue(audio.isEmpty())
        policy = ShellEnv.Result(0, "0")
        assertTrue(commands.setRingerMode(AudioManager.RINGER_MODE_SILENT))
        assertTrue(commands.setRingerMode(AudioManager.RINGER_MODE_VIBRATE))
        assertEquals(listOf("SILENT", "VIBRATE").map { listOf("cmd", "audio", "set-ringer-mode", it) }, audio)
    }

    @Test fun publicConstructorDoesNotPromptAndRefusesMainThreadOpen() {
        val bridge = PixelSettingsBridge(app)
        assertNull(bridge.read("ringer"))
        assertFalse(bridge.write("ringer", 0))
        // Robolectric runs on the main Looper; open() refuses cleanly without blocking or prompting.
        assertFalse(bridge.open(retry = false))
        bridge.close()
    }
}
