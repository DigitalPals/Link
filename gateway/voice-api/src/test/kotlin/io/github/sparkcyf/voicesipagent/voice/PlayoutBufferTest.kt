package io.github.sparkcyf.voicesipagent.voice

import org.junit.Assert.*
import org.junit.Test

class PlayoutBufferTest {
    private val out = ShortArray(320)
    private fun tone(level: Int) = ShortArray(320) { level.toShort() }

    @Test fun threeFrameBurstsWith72msGapsAcrossAllMixerPhases() {
        for (phase in 0L until 60L) {
            val down = PlayoutBuffer(true)
            val up = PlayoutBuffer(false)
            down.start()
            up.start()
            val frame = tone(4_000)
            var tick = phase
            var nextPacket = phase % 20
            var firstDown = -1L
            var firstUp = -1L
            repeat(1000) { i ->
                val t = 60L * i + (if (i % 2 == 0) 0 else 12)
                while (tick < t) {
                    if (down.pull(out, tick)) {
                        if (firstDown < 0) firstDown = tick
                        assertEquals(4_000, out.last().toInt())
                    } else assertEquals(-1L, firstDown)
                    tick += 20
                }
                while (nextPacket <= t) {
                    up.push(frame, nextPacket)
                    nextPacket += 20
                }
                repeat(3) {
                    down.push(frame, t)
                    if (up.pull(out, t)) {
                        if (firstUp < 0) firstUp = t
                        assertEquals(4_000, out.last().toInt())
                    } else assertEquals(-1L, firstUp)
                }
                if (i == 4) {
                    down.verified(t)
                    up.verified(t)
                }
            }
            assertTrue(firstDown in 20..59)
            assertTrue(firstUp in 80..140)
            for (q in listOf(up, down)) {
                assertEquals(0L, q.underruns)
                assertEquals(0L, q.drops)
                assertTrue(q.maxDepth in 3..8)
            }
        }
    }

    @Test fun fadeOnceRefillAndResumeWithoutAcknowledgingSyntheticAudio() {
        val q = PlayoutBuffer(true)
        val frame = tone(16_000)
        q.push(frame, 0) // before bridge
        q.start()
        repeat(3) { q.push(frame, 1) }
        frame.fill(-8_000) // producer can reuse its scratch frame immediately
        assertFalse(q.pull(out, 1))
        assertTrue(out.all { it == 0.toShort() })
        repeat(3) { assertTrue(q.pull(out, 21L + it * 20)) }
        assertEquals(16_000, out.last().toInt())
        q.verified(65)
        assertFalse(q.pull(out, 81))
        assertEquals(16_000, out.first().toInt())
        assertEquals(0, out[80].toInt())
        assertFalse(q.pull(out, 101))
        assertTrue(out.all { it == 0.toShort() })
        repeat(3) { q.push(frame, 102) }
        assertFalse(q.pull(out, 121))
        assertTrue(q.pull(out, 141))
        assertEquals(0, out.first().toInt())
        assertEquals(-8_000, out[80].toInt())
        assertEquals(1L, q.activeUnder)
        assertEquals(16L, q.firstGapMs)
        assertEquals(20L, q.maxPullMs)
        q.stop()
        q.push(frame, 142)
        assertFalse(q.pull(out, 161))
        assertTrue(out.all { it == 0.toShort() })
        assertEquals(1L, q.underruns)
    }

    @Test fun trimClockDriftOnlyInAQuietStretch() {
        for (amplitude in listOf(0, 10000)) {
            val q = PlayoutBuffer(true)
            q.start()
            q.verified(0)
            repeat(9) { q.push(tone(amplitude), it * 20L) }
            assertTrue(q.pull(out, 160))
            assertTrue(q.pull(out, 180))
            assertEquals(if (amplitude == 0) 1L else 0L, q.activeDrops)
            assertEquals(0L, q.underruns)
        }
    }

    @Test fun setupGapsOverflowAndExpiredSpeechAreDistinct() {
        val q = PlayoutBuffer(true)
        q.start()
        repeat(2) { q.push(tone(0), 0) }
        assertTrue(q.pull(out, 20)) // genuine digital silence counts
        assertTrue(q.pull(out, 40))
        assertFalse(q.pull(out, 60))
        assertEquals(0L, q.activeUnder)
        q.verified(70)
        repeat(11) { q.push(tone(it), 75) }
        assertEquals(1L, q.activeDrops)
        assertTrue(q.pull(out, 100))
        assertEquals(1, out.last().toInt())
        assertFalse(q.pull(out, 300))
        assertEquals(10L, q.activeDrops)
        assertEquals(1L, q.activeUnder)
        assertEquals(2L, q.underruns)
        assertEquals(230L, q.firstGapMs)
        assertEquals(10L, q.maxDepth)
    }
}
