// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.voice

import kotlin.math.abs

/**
 * Immutable summary of inter-frame timing (or blocking durations) for one 20 ms PCM stream.
 * All values are non-negative counters/milliseconds; never audio, numbers or identities.
 */
data class GapSnapshot(
    val samples: Long = 0,
    val maxMs: Long = 0,
    val over40: Long = 0,
    val over100: Long = 0,
    val jitterMs: Long = 0,
    val maxJitterMs: Long = 0,
) {
    override fun toString() = "max=${maxMs}ms >40=$over40 >100=$over100 jitter=${jitterMs}/${maxJitterMs}ms"
}

/**
 * Lock-free, single-writer timing tracker for one 20 ms frame stream (or blocking operation).
 *
 * Uses monotonic nanoseconds passed by the caller (e.g. `SystemClock.elapsedRealtimeNanos`,
 * which includes deep sleep) so wall-clock adjustments cannot skew gaps or jitter.
 *
 * Smoothed inter-arrival jitter follows RFC 3550's 1/16 EWMA over `|gap - expectedMs|` in
 * microseconds, initialized on the first measured gap so short runs report jitter accurately.
 */
class FrameGapStats(private val expectedMs: Long = VoiceFormat.FRAME_MS.toLong()) {
    private var lastNanos = -1L
    private var jitterUsec = 0L

    @Volatile var samples = 0L; private set
    @Volatile var maxMs = 0L; private set
    @Volatile var over40 = 0L; private set
    @Volatile var over100 = 0L; private set
    @Volatile var maxJitterMs = 0L; private set
    @Volatile private var windowMaxMs = 0L

    /** Smoothed RFC 3550-style inter-arrival jitter in whole milliseconds (rounded). */
    val jitterMs: Long get() = (jitterUsec + 500L) / 1_000L

    /** Records the gap since the previous [mark]; the first mark only sets the reference. */
    fun mark(nowNanos: Long) {
        if (lastNanos >= 0L) {
            val deltaNanos = nowNanos - lastNanos
            if (deltaNanos >= 0L) {
                val deltaUsec = deltaNanos / 1_000L
                val devUsec = abs(deltaUsec - expectedMs * 1_000L)
                val nextSamples = samples + 1L
                jitterUsec = if (nextSamples == 1L) devUsec else jitterUsec + (devUsec - jitterUsec) / 16L
                val devMs = (devUsec + 500L) / 1_000L
                if (devMs > maxJitterMs) maxJitterMs = devMs
                // Ceiling to whole ms only past exact whole-ms boundaries so 40.0 ms stays 40
                // while 40.5 ms counts as > 40 ms, matching maxMs.
                val ms = (deltaNanos + 500_000L) / 1_000_000L
                recordInternal(ms, countSample = true)
            }
        }
        lastNanos = nowNanos
    }

    /** Records one blocking duration in milliseconds (negative values ignored). */
    fun record(ms: Long) {
        if (ms < 0L) return
        recordInternal(ms, countSample = true)
    }

    private fun recordInternal(ms: Long, countSample: Boolean) {
        if (countSample) samples++
        if (ms > maxMs) maxMs = ms
        if (ms > windowMaxMs) windowMaxMs = ms
        if (ms > OVER_40_MS) over40++
        if (ms > OVER_100_MS) over100++
    }

    /** Largest value since the previous call (resets the window maximum). */
    fun takeWindowMax(): Long = windowMaxMs.also { windowMaxMs = 0L }

    fun snapshot() = GapSnapshot(
        samples = samples,
        maxMs = maxMs,
        over40 = over40,
        over100 = over100,
        jitterMs = jitterMs,
        maxJitterMs = maxJitterMs,
    )

    override fun toString() = "max=${maxMs}ms >40=$over40 >100=$over100"

    companion object {
        const val OVER_40_MS = 40L
        const val OVER_100_MS = 100L
    }
}

/**
 * Privacy-safe numeric audio diagnostics exposed by a [DigitalPort] (cellular tap or SIP/RTP port).
 * Never carries numbers, addresses, identities or audio samples.
 */
data class PortDiagnostics(
    val tapDown: GapSnapshot? = null,
    val tapUp: GapSnapshot? = null,
    val tapWrite: GapSnapshot? = null,
    val rtpJitterMeanMs: Long = 0,
    val rtpJitterMaxMs: Long = 0,
    val rtpLoss: Long = 0,
    val jbufMaxMs: Long = 0,
    val jbufEmpty: Long = 0,
    val rttMs: Long = 0,
    val fifoDrops: Long = 0,
    val fifoUnderruns: Long = 0,
    /** Active gaps and drops exclude priming, call setup and teardown. */
    val toLinkUnder: Long = 0,
    val toPhoneUnder: Long = 0,
    val toLinkDrop: Long = 0,
    val toPhoneDrop: Long = 0,
    val toLinkMaxDepth: Long = 0,
    val toPhoneMaxDepth: Long = 0,
    val toLinkFirstGapMs: Long = 0,
    val toPhoneFirstGapMs: Long = 0,
    val peerLoss: Long = 0,
    val gainCuts: Long = 0,
    val gainPeak: Long = 0,
    val pumpMaxMs: Long = 0,
)
