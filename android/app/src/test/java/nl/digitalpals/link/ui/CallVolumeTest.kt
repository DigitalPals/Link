package nl.digitalpals.link.ui

import android.app.Application
import android.media.AudioManager
import android.view.KeyEvent
import nl.digitalpals.link.domain.VoiceBoost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [CallVolumeTest.StreamAudioManager::class])
class CallVolumeTest {
    // Robolectric 4.16.1's adjustStreamVolume writes the new index to *all* streams.
    // Model Android's per-stream adjustment so the check for unchanged music is meaningful.
    @Implements(AudioManager::class)
    class StreamAudioManager : ShadowAudioManager() {
        @Implementation
        override fun adjustStreamVolume(streamType: Int, direction: Int, flags: Int) {
            assertEquals(AudioManager.FLAG_SHOW_UI, flags)
            setStreamVolume(streamType, getStreamVolume(streamType) + direction, flags)
        }
    }

    private val audio get() = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)!!
    private val stream = AudioManager.STREAM_VOICE_CALL
    private var boost = VoiceBoost.OFF

    private fun key(code: Int, repeat: Int = 0, action: Int = KeyEvent.ACTION_DOWN) =
        audio.handleCallVolume(KeyEvent(0, 0, action, code, repeat), boost) { boost = it }

    @Test
    fun rockerUsesCallVolumeThenTwoDeliberateExtraStepsAndBack() {
        val max = audio.getStreamMaxVolume(stream)
        val music = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(stream, max - 1, 0)
        assertTrue(key(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(max, audio.getStreamVolume(stream))
        assertTrue(key(KeyEvent.KEYCODE_VOLUME_UP, repeat = 1))
        assertTrue(key(KeyEvent.KEYCODE_VOLUME_UP, action = KeyEvent.ACTION_UP))
        assertEquals(VoiceBoost.OFF, boost)
        for (expected in listOf(VoiceBoost.LOW, VoiceBoost.HIGH, VoiceBoost.HIGH)) {
            assertTrue(key(KeyEvent.KEYCODE_VOLUME_UP))
            assertEquals(expected, boost)
        }
        for (expected in listOf(VoiceBoost.LOW, VoiceBoost.OFF)) {
            assertTrue(key(KeyEvent.KEYCODE_VOLUME_DOWN))
            assertEquals(expected, boost)
            assertEquals(max, audio.getStreamVolume(stream))
        }
        assertTrue(key(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(max - 1, audio.getStreamVolume(stream))
        assertEquals(music, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertFalse(key(KeyEvent.KEYCODE_BACK))
    }
}
