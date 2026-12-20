package io.github.sparkcyf.voicesipagent.privileged

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class DownlinkGainTest {
    private fun DownlinkGain.run(input: ShortArray): ShortArray {
        val out = ShortArray(input.size + 320)
        for (pos in out.indices step 320) {
            val frame = if (pos < input.size) input.copyOfRange(pos, pos + 320) else ShortArray(320)
            apply(frame)
            frame.copyInto(out, pos)
        }
        assertTrue(out.take(80).all { it.toInt() == 0 })
        return out.copyOfRange(80, input.size + 80)
    }

    @Test fun bypassPreservesEverySampleWithTheSameDelayAndMetering() {
        val gain = DownlinkGain(enabled = false)
        val input = ShortArray(320 * 5) { (it * 1531).toShort() }.apply { this[319] = Short.MIN_VALUE }
        assertArrayEquals(input, gain.run(input))
        assertEquals(32768L, gain.peak)
        assertEquals(0L, gain.cuts)
    }

    @Test fun boostsQuietSpeechByThreeDbAndPreservesSilence() {
        val input = shortArrayOf(0, 1000, -3000, 11000, -11000).copyOf(320)
        val gain = DownlinkGain()
        assertArrayEquals(shortArrayOf(0, 1412, -4237, 15537, -15537).copyOf(320), gain.run(input))
        assertEquals(0L, gain.cuts)
        assertEquals(11000L, gain.peak)
    }

    @Test fun protectsBothPolaritiesAtEveryFrameOffsetWithoutGainSteps() {
        for (peak in listOf(Short.MIN_VALUE, Short.MAX_VALUE)) for (offset in 0 until 320) {
            val i = 320 + offset
            val input = ShortArray(960) { 10000 }.apply { this[i] = peak }
            val gain = DownlinkGain()
            val out = gain.run(input)
            assertEquals(peak, out[i])
            assertEquals(10000, out[i + 1].toInt())
            assertTrue(gain.cuts in 1..2)
            assertEquals(abs(peak.toLong()), gain.peak)
            for (j in i - 82 until i) {
                val next = if (j + 1 == i) 10000 else out[j + 1].toInt()
                assertTrue(abs(out[j] - next) <= 53)
            }
        }
        val speech = DownlinkGain().run(shortArrayOf(-20000, 20000).copyOf(320))
        assertTrue(speech[1].toInt() in 23169..23170)
        assertEquals(-speech[1].toInt(), speech[0].toInt())
    }

    @Test fun returnsGraduallyAfterALoudPeakAndStartsFreshOnNextCall() {
        val input = ShortArray(320 * 27) { 1000 }.apply { this[0] = 32000 }
        val out = DownlinkGain().run(input)
        assertEquals(1000, out[1].toInt())
        assertTrue(out[320].toInt() in 1015..1017)
        assertEquals(1412, out.last().toInt())
        assertEquals(1412, DownlinkGain().run(ShortArray(320) { 1000 }).first().toInt())
    }
}
