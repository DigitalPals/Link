package io.github.sparkcyf.voicesipagent.privileged

import io.github.sparkcyf.voicesipagent.voice.GapSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallAudioStatusTest {
    @Test fun tapTimingSurvivesBinderBundleRoundTrip() {
        val timing = TapTiming(
            down = GapSnapshot(samples = 1500, maxMs = 68, over40 = 2, over100 = 0, jitterMs = 4, maxJitterMs = 48),
            up = GapSnapshot(samples = 1498, maxMs = 44, over40 = 1, over100 = 0, jitterMs = 3, maxJitterMs = 24),
            write = GapSnapshot(samples = 1498, maxMs = 52, over40 = 1, over100 = 0, jitterMs = 0, maxJitterMs = 0),
            downFrames = 1500,
            upFrames = 1498,
        )
        val status = CallAudioStatus(active = true, backend = "redirection-helper", timing = timing)
        val restored = CallAudioStatus.fromBundle(status.toBundle())
        assertEquals(timing, restored.timing)
        val diag = checkNotNull(restored.toPortDiagnostics())
        assertEquals(timing.down, diag.tapDown)
        assertEquals(timing.up, diag.tapUp)
        assertEquals(timing.write, diag.tapWrite)
    }

    @Test fun statusWithoutTimingRoundTripsAsNull() {
        val restored = CallAudioStatus.fromBundle(CallAudioStatus(active = false).toBundle())
        assertNull(restored.timing)
        assertNull(restored.toPortDiagnostics())
    }
}
