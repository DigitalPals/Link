package io.github.sparkcyf.voicesipagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameTimingTest {
    private val ms = 1_000_000L

    @Test fun steady20msCadenceHasZeroJitterAndZeroGaps() {
        val g = FrameGapStats()
        var t = 10_000 * ms
        g.mark(t)
        repeat(100) {
            t += 20 * ms
            g.mark(t)
        }
        val s = g.snapshot()
        assertEquals(100L, s.samples)
        assertEquals(20L, s.maxMs)
        assertEquals(0L, s.over40)
        assertEquals(0L, s.over100)
        assertEquals(0L, s.jitterMs)
        assertEquals(0L, s.maxJitterMs)
    }

    @Test fun alternatingJitterAndGapsOver40And100Ms() {
        val g = FrameGapStats()
        var t = 0L
        g.mark(t)
        // Alternating 10 ms / 30 ms -> constant 10 ms deviation from 20 ms cadence, no > 40 ms gap.
        repeat(16) { i ->
            t += (if (i % 2 == 0) 10L else 30L) * ms
            g.mark(t)
        }
        assertEquals(10L, g.jitterMs)
        assertEquals(10L, g.maxJitterMs)
        assertEquals(0L, g.over40)

        // Exact 40 ms boundary is not over 40 ms; 41 ms and 120 ms are.
        t += 40 * ms; g.mark(t)
        assertEquals(0L, g.over40)
        t += 41 * ms; g.mark(t)
        assertEquals(1L, g.over40)
        assertEquals(0L, g.over100)
        t += 120 * ms; g.mark(t)
        assertEquals(2L, g.over40)
        assertEquals(1L, g.over100)
        assertEquals(120L, g.maxMs)
        assertEquals(100L, g.maxJitterMs)
        assertTrue(g.jitterMs > 10L)
    }

    @Test fun negativeClockStepIsIgnoredWithoutCorruptingCounters() {
        val g = FrameGapStats()
        g.mark(100 * ms)
        g.mark(120 * ms)
        // Backwards step ignored cleanly; subsequent forward step measures from new reference.
        g.mark(50 * ms)
        g.mark(110 * ms)
        assertEquals(2L, g.samples)
        assertEquals(60L, g.maxMs)
        assertEquals(1L, g.over40)
        g.record(-5)
        assertEquals(2L, g.samples)
    }
}
