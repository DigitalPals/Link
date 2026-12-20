package io.github.sparkcyf.voicesipagent.telephony

import android.media.AudioManager
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.*

class AudioModeMonitorTest {
    @Test fun api31PlusRegistersOnExecutorDeliversModesAndUnregistersOnce() {
        val audio = mock(AudioManager::class.java)
        val queue = ArrayDeque<Runnable>()
        val monitor = SystemAudioModeMonitor({ audio }, Executor { queue.add(it) }, sdk = 34)
        val seen = mutableListOf<Int>()

        val watch = monitor.watch { seen += it }
        assertNotNull(watch)

        val execCaptor = ArgumentCaptor.forClass(Executor::class.java)
        val listenerCaptor = ArgumentCaptor.forClass(AudioManager.OnModeChangedListener::class.java)
        verify(audio).addOnModeChangedListener(execCaptor.capture(), listenerCaptor.capture())

        execCaptor.value.execute { listenerCaptor.value.onModeChanged(AudioManager.MODE_RINGTONE) }
        execCaptor.value.execute { listenerCaptor.value.onModeChanged(AudioManager.MODE_IN_CALL) }
        assertTrue("callbacks wait for executor dispatch", seen.isEmpty())

        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL), seen)

        watch!!.close()
        watch.close()
        verify(audio, times(1)).removeOnModeChangedListener(listenerCaptor.value)

        // A queued or late callback arriving after close is suppressed.
        execCaptor.value.execute { listenerCaptor.value.onModeChanged(AudioManager.MODE_IN_CALL) }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(2, seen.size)
    }

    @Test fun queuedCallbackPostedBeforeCloseIsSuppressedWhenExecutedLate() {
        val audio = mock(AudioManager::class.java)
        val queue = ArrayDeque<Runnable>()
        val monitor = SystemAudioModeMonitor({ audio }, Executor { queue.add(it) }, sdk = 34)
        val seen = mutableListOf<Int>()

        val watch = checkNotNull(monitor.watch { seen += it })
        val execCaptor = ArgumentCaptor.forClass(Executor::class.java)
        val listenerCaptor = ArgumentCaptor.forClass(AudioManager.OnModeChangedListener::class.java)
        verify(audio).addOnModeChangedListener(execCaptor.capture(), listenerCaptor.capture())

        execCaptor.value.execute { listenerCaptor.value.onModeChanged(AudioManager.MODE_IN_CALL) }
        watch.close()
        while (queue.isNotEmpty()) queue.removeFirst().run()

        assertTrue(seen.isEmpty())
        verify(audio, times(1)).removeOnModeChangedListener(listenerCaptor.value)
    }

    @Test fun unsupportedApiReturnsNullWithoutTouchingAudioManager() {
        val audio = mock(AudioManager::class.java)
        val monitor = SystemAudioModeMonitor({ audio }, Executor { it.run() }, sdk = 30)

        assertNull(monitor.watch { fail("should not fire") })
        verifyNoInteractions(audio)
    }

    @Test fun missingAudioManagerReturnsNullSafely() {
        val monitor = SystemAudioModeMonitor({ null }, Executor { it.run() }, sdk = 34)
        assertNull(monitor.watch { fail("should not fire") })
    }

    @Test fun failingRegistrationFallsBackToNullWithoutThrowing() {
        val audio = mock(AudioManager::class.java)
        doThrow(SecurityException("denied")).`when`(audio)
            .addOnModeChangedListener(any(Executor::class.java), any(AudioManager.OnModeChangedListener::class.java))
        val monitor = SystemAudioModeMonitor({ audio }, Executor { it.run() }, sdk = 34)

        assertNull(monitor.watch { fail("should not fire") })
    }

    @Test fun failingUnregistrationIsSwallowedAndNotRepeated() {
        val audio = mock(AudioManager::class.java)
        doThrow(IllegalArgumentException("already removed")).`when`(audio)
            .removeOnModeChangedListener(any(AudioManager.OnModeChangedListener::class.java))
        val monitor = SystemAudioModeMonitor({ audio }, Executor { it.run() }, sdk = 34)

        val watch = checkNotNull(monitor.watch {})
        watch.close()
        watch.close()
        verify(audio, times(1)).removeOnModeChangedListener(any(AudioManager.OnModeChangedListener::class.java))
    }
}
