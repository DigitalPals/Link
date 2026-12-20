// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged.shell

import io.github.sparkcyf.voicesipagent.voice.FrameGapStats
import io.github.sparkcyf.voicesipagent.voice.GapSnapshot

/**
 * Timing diagnostics for one 20 ms frame stream: gaps between events (or blocking durations) and
 * inter-arrival jitter, kept as counters only. One writer thread; readers may see slightly stale values.
 */
internal class GapStats {
    private val stats = FrameGapStats()

    val samples: Long get() = stats.samples
    val maxMs: Long get() = stats.maxMs
    val over40: Long get() = stats.over40
    val over100: Long get() = stats.over100
    val jitterMs: Long get() = stats.jitterMs
    val maxJitterMs: Long get() = stats.maxJitterMs

    /** Records the gap since the previous [mark]; the first mark only sets the reference. */
    fun mark(nowNanos: Long) = stats.mark(nowNanos)

    fun record(ms: Long) = stats.record(ms)

    /** Largest value since the previous call (the 5 s levels window). */
    fun takeWindowMax(): Long = stats.takeWindowMax()

    fun snapshot(): GapSnapshot = stats.snapshot()

    override fun toString() = stats.toString()
}
