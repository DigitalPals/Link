package io.github.sparkcyf.voicesipagent.privileged

import kotlin.math.abs
import kotlin.math.min

/**
 * One call, mobile caller to Link only. A 5 ms delay lets the gain fall smoothly
 * BEFORE a loud attack, including one at the first sample of the next packet.
 * Keep at least 3 dB of headroom on boosted speech, and pass already loud peaks
 * at unity. The automatic lift is capped at +3 dB before optional handset gain.
 */
internal class DownlinkGain(private val enabled: Boolean = true) {
    private val samples = ShortArray(FRAME + LOOKAHEAD)
    private val ceiling = FloatArray(FRAME)
    private var gain = MAX_GAIN
    @Volatile var cuts = 0L
        private set
    @Volatile var peak = 0L
        private set

    fun apply(frame: ShortArray) {
        require(frame.size == FRAME)
        frame.copyInto(samples, LOOKAHEAD)
        // Preserve the same delay and input metering for a controlled comparison.
        if (!enabled) {
            var highest = peak
            for (sample in frame) highest = maxOf(highest, abs(sample.toLong()))
            peak = highest
            samples.copyInto(frame, 0, 0, FRAME)
            samples.copyInto(samples, 0, FRAME)
            return
        }
        var limit = MAX_GAIN
        var largest = 0
        // Propagate approaching peaks backwards one attack step per sample.
        // Leave the final LOOKAHEAD samples unrendered until the next call.
        for (i in samples.lastIndex downTo 0) {
            val magnitude = abs(samples[i].toInt())
            if (i >= LOOKAHEAD) largest = maxOf(largest, magnitude)
            limit = min(MAX_GAIN, limit + ATTACK)
            if (magnitude > QUIET) limit = min(limit, (HEADROOM / magnitude).coerceAtLeast(1f))
            if (i < FRAME) ceiling[i] = limit
        }
        var cut = false
        for (i in frame.indices) {
            if (ceiling[i] < gain) cut = true
            gain = min(gain + RELEASE, ceiling[i])
            frame[i] = (samples[i] * gain).toInt().toShort()
        }
        if (cut) cuts++
        peak = maxOf(peak, largest.toLong())
        samples.copyInto(samples, 0, FRAME)
    }

    private companion object {
        const val FRAME = 320
        const val LOOKAHEAD = 80
        const val MAX_GAIN = 1.4125376f
        const val HEADROOM = 23170f
        const val QUIET = HEADROOM / MAX_GAIN
        const val ATTACK = (MAX_GAIN - 1f) / LOOKAHEAD
        const val RELEASE = (MAX_GAIN - 1f) / 8000 // 500 ms at 16 kHz
    }
}
