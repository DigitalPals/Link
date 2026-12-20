package nl.digitalpals.link.sip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import nl.digitalpals.link.domain.VoiceBoost
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Louder: up to +3 or +6 dB on the other person's voice, with the guard that keeps it from
 * clipping. The samples go through [MsVolumeModel], Linphone 5.5.47's receive-side
 * volume filter, in 20 ms chunks at 16 kHz, and the guard reads the level every
 * 20 ms, as [LinphoneSipEngine] does on the phone.
 */
class LouderVoiceTest {
    // ---- the numbers ---------------------------------------------------------------------

    @Test
    fun linphoneTakesHalfTheRealDecibels() {
        // MSVolume multiplies the samples by 10^(dB/10): 1.5 there is x1.41, a real +3 dB.
        assertEquals(1.5f, LouderVoice.linphoneDb(VoiceBoost.LOW.db.toFloat()), 0f)
        val factor = 10.0.pow(LouderVoice.linphoneDb(3f) / 10.0)
        assertEquals(3.0, 20 * log10(factor), 0.001)
        assertEquals(0f, LouderVoice.linphoneDb(0f), 0f)
    }

    @Test
    fun readsTheIncomingLevelLinphoneReports() {
        for (rms in listOf(-40f, -30f, -20f, -10f)) {
            val model = MsVolumeModel()
            chunks(tone(rmsDbfs = rms, ms = 600)).forEach(model::process)
            assertEquals("tone at $rms dBFS", rms, LouderVoice.levelDbfs(model.playVolume()), 0.2f)
        }
        // Nothing through the filter yet (Linphone's lowest value), or no reading: no level, so no boost.
        assertEquals(MsVolumeModel.MS_VOLUME_DB_LOWEST, LouderVoice.NO_AUDIO, 0f)
        assertTrue(LouderVoice.levelDbfs(MsVolumeModel().playVolume()).isNaN())
        assertTrue(LouderVoice.levelDbfs(Float.NaN).isNaN())
        // Silence after audio is a level: the filter's meter never goes back to its lowest value.
        val model = MsVolumeModel()
        chunks(tone(rmsDbfs = -30f, ms = 200)).forEach(model::process)
        chunks(ShortArray(RATE)).forEach(model::process)
        assertTrue(LouderVoice.levelDbfs(model.playVolume()) < -80f)
    }

    @Test
    fun roomShrinksAsTheIncomingLevelRises() {
        assertEquals(3f, LouderVoice.room(-40f, VoiceBoost.LOW), 0f)
        assertEquals(3f, LouderVoice.room(-22f, VoiceBoost.LOW), 0f)
        assertEquals(2.5f, LouderVoice.room(-21.9f, VoiceBoost.LOW), 0f) // rounded down to the next half decibel
        assertEquals(1f, LouderVoice.room(-20f, VoiceBoost.LOW), 0f)
        assertEquals(0f, LouderVoice.room(-19f, VoiceBoost.LOW), 0f)
        assertEquals(0f, LouderVoice.room(-3f, VoiceBoost.LOW), 0f)
        assertEquals(3f, LouderVoice.room(Float.NEGATIVE_INFINITY, VoiceBoost.LOW), 0f)
        // The newest chunk on its own: a peak stands less far above it than above the smoothed level.
        assertEquals(6f, LouderVoice.chunkRoom(-19f, VoiceBoost.HIGH), 0f)
        assertEquals(3f, LouderVoice.chunkRoom(-16f, VoiceBoost.HIGH), 0f)
        assertEquals(0f, LouderVoice.chunkRoom(-13f, VoiceBoost.HIGH), 0f)
    }

    @Test
    fun theNewestChunkUndoesLinphonesSmoothing() {
        val model = MsVolumeModel()
        chunks(tone(rmsDbfs = -40f, ms = 600)).forEach(model::process)
        val before = LouderVoice.levelDbfs(model.playVolume())
        // One loud chunk: the smoothed level has moved only part of the way.
        model.process(tone(rmsDbfs = -12f, ms = CHUNK_MS))
        val now = LouderVoice.levelDbfs(model.playVolume())
        assertTrue("smoothed $now", now < -24f)
        assertEquals(-12f, LouderVoice.newestChunkDbfs(now, before), 0.3f)
        // No new chunk between the readings, a falling level, or no reading before: the smoothed level.
        assertEquals(now, LouderVoice.newestChunkDbfs(now, now), 0.01f)
        assertEquals(-30f, LouderVoice.newestChunkDbfs(-30f, -20f), 0f)
        assertEquals(-30f, LouderVoice.newestChunkDbfs(-30f, Float.NaN), 0f)
    }

    // ---- the guard over time -------------------------------------------------------------

    @Test
    fun guardFadesInCutsAtOnceHoldsThenComesBackInHalfDecibelSteps() {
        val g = LouderGuard()
        // Turned on: half a decibel per reading, from the first one.
        assertEquals(0.5f, g.turn(VoiceBoost.LOW, rmsDbfs = -35f, nowMs = 0), 0f)
        var t = 0L
        for (step in 2..6) {
            t += LouderVoice.POLL_MS
            assertEquals(step * 0.5f, g.onLevel(-35f, t), 0f)
        }
        assertEquals("never above the limit", 3f, g.onLevel(-35f, t + LouderVoice.POLL_MS), 0f)
        // Loud: down at once, as far as the level needs.
        t = 200
        assertEquals(0f, g.onLevel(-12f, t), 0f)
        assertEquals(1, g.cuts)
        // Quiet again, but held for HOLD_MS after the cut.
        assertEquals(0f, g.onLevel(-35f, t + 50), 0f)
        assertEquals(0f, g.onLevel(-35f, t + LouderVoice.HOLD_MS - 1), 0f)
        // Then up by STEP_DB every RELEASE_EVERY_MS, no faster.
        t += LouderVoice.HOLD_MS
        assertEquals(0.5f, g.onLevel(-35f, t), 0f)
        assertEquals(0.5f, g.onLevel(-35f, t + 50), 0f)
        for (step in 2..6) {
            t += LouderVoice.RELEASE_EVERY_MS
            assertEquals(step * 0.5f, g.onLevel(-35f, t), 0f)
        }
        t += LouderVoice.RELEASE_EVERY_MS
        assertEquals("never above the boost", 3f, g.onLevel(-35f, t), 0f)
    }

    @Test
    fun aLoudStartIsCutAtTheFirstReadingThatHearsIt() {
        // Quiet, then one loud chunk: Linphone's smoothed level alone would still leave room.
        val model = MsVolumeModel()
        chunks(tone(rmsDbfs = -40f, ms = 600)).forEach(model::process)
        val g = LouderGuard()
        g.turn(VoiceBoost.HIGH, LouderVoice.levelDbfs(model.playVolume()), 0)
        var t = 0L
        repeat(15) { g.onLevel(LouderVoice.levelDbfs(model.playVolume()), ++t * LouderVoice.POLL_MS) }
        assertEquals(6f, g.boostDb, 0f)
        model.process(tone(rmsDbfs = -12f, ms = CHUNK_MS))
        val smoothed = LouderVoice.levelDbfs(model.playVolume())
        assertTrue("smoothed $smoothed still leaves room", LouderVoice.room(smoothed, VoiceBoost.HIGH) > 0f)
        assertEquals(0f, g.onLevel(smoothed, ++t * LouderVoice.POLL_MS), 0f)
    }

    @Test
    fun rockerStepsFadeUpAndDownWithoutJumps() {
        val g = LouderGuard()
        var t = 0L
        val seen = mutableListOf(g.turn(VoiceBoost.LOW, -40f, t))
        repeat(10) { seen += g.onLevel(-40f, ++t * LouderVoice.POLL_MS) }
        assertEquals(3f, g.boostDb, 0f)
        seen += g.turn(VoiceBoost.HIGH, -40f, ++t * LouderVoice.POLL_MS)
        repeat(10) { seen += g.onLevel(-40f, ++t * LouderVoice.POLL_MS) }
        assertEquals(6f, g.boostDb, 0f)
        seen += g.turn(VoiceBoost.LOW, -40f, ++t * LouderVoice.POLL_MS)
        repeat(5) { seen += g.onLevel(-40f, ++t * LouderVoice.POLL_MS) }
        assertEquals(3f, g.boostDb, 0f)
        seen += g.turn(VoiceBoost.OFF, -40f, ++t * LouderVoice.POLL_MS)
        assertTrue("fading out", g.active)
        repeat(5) { seen += g.onLevel(-40f, ++t * LouderVoice.POLL_MS) }
        assertEquals(0f, g.boostDb, 0f)
        assertFalse(g.active)
        val steps = seen.zipWithNext { a, b -> b - a }
        assertTrue("up in half decibels: $seen", steps.filter { it > 0 }.all { it <= LouderVoice.STEP_DB })
        assertTrue("down a decibel at most: $seen", steps.filter { it < 0 }.all { it >= -LouderVoice.FADE_DOWN_DB })
    }

    @Test
    fun steadySpeechAtTheCeilingCannotPreventTurningLouderDownOrOff() {
        val g = LouderGuard()
        // -23 dBFS leaves exactly 4 dB of room.
        g.turn(VoiceBoost.HIGH, -23f, 0)
        repeat(10) { g.onLevel(-23f, (it + 1) * LouderVoice.POLL_MS) }
        assertEquals(4f, g.boostDb, 0f)
        assertEquals(3f, g.turn(VoiceBoost.LOW, -23f, 240), 0f)
        assertEquals(3f, g.onLevel(-22f, 260), 0f)
        assertEquals(2f, g.turn(VoiceBoost.OFF, -22f, 280), 0f)
        assertEquals(1f, g.onLevel(-22f, 300), 0f)
        assertEquals(0f, g.onLevel(-22f, 320), 0f)
        assertFalse(g.active)
    }

    @Test
    fun loweringTheLimitDuringAProtectiveCutCannotIncreaseVolume() {
        val g = LouderGuard()
        g.turn(VoiceBoost.HIGH, -40f, 0)
        assertEquals(0f, g.onLevel(-10f, 20), 0f)
        assertEquals(0f, g.turn(VoiceBoost.LOW, -40f, 40), 0f)
        assertEquals(0f, g.onLevel(-40f, 60), 0f)
        // Raising it again during the hold changes nothing either.
        assertEquals(0f, g.turn(VoiceBoost.HIGH, -40f, 80), 0f)
        assertEquals(0f, g.onLevel(-40f, 100), 0f)
    }

    @Test
    fun guardNeverRisesAboveTheRoomTheLevelLeaves() {
        val g = LouderGuard()
        assertEquals("turned on while loud: a step at a time", 0.5f, g.turn(VoiceBoost.LOW, rmsDbfs = -20f, nowMs = 0), 0f)
        var t = 0L
        repeat(200) {
            t += LouderVoice.POLL_MS
            assertTrue(g.onLevel(-20f, t) <= 1f)
        }
        assertEquals(1f, g.boostDb, 0f)
        assertEquals(0, g.cuts)
    }

    @Test
    fun withoutALevelLouderAddsNothingAndANewStreamStartsOver() {
        val g = LouderGuard()
        assertEquals("no audio yet: nothing", 0f, g.turn(VoiceBoost.LOW, Float.NaN, 0), 0f)
        assertEquals(0f, g.onLevel(Float.NaN, 20), 0f)
        // Audio arrives: the fade-in starts.
        assertEquals(0.5f, g.onLevel(-40f, 40), 0f)
        var t = 40L
        repeat(5) {
            t += LouderVoice.POLL_MS
            g.onLevel(-40f, t)
        }
        t = 200
        assertEquals(3f, g.onLevel(-40f, t), 0f)
        // A new stream (Linphone's meter back at its lowest): no boost until it has played a while.
        assertEquals(0f, g.onLevel(Float.NaN, t + 20), 0f)
        assertEquals(0f, g.onLevel(-40f, t + 40), 0f)
        assertEquals(0f, g.onLevel(-40f, t + 20 + LouderVoice.ROUTE_SETTLE_MS - 1), 0f)
        assertEquals(0.5f, g.onLevel(-40f, t + 20 + LouderVoice.ROUTE_SETTLE_MS), 0f)
        assertEquals(0, g.cuts)
        assertEquals(1, g.reroutes)
        g.reset()
        assertEquals(0f, g.boostDb, 0f)
        assertEquals(false, g.on)
        assertEquals(false, g.active)
    }

    @Test
    fun aNewOutputTakesTheBoostAwayUntilItSettles() {
        val g = LouderGuard()
        assertEquals("off: nothing to take away", 0f, g.rerouted(0), 0f)
        assertEquals(0, g.reroutes)
        var t = 0L
        g.turn(VoiceBoost.HIGH, -40f, t)
        repeat(12) { g.onLevel(-40f, ++t * LouderVoice.POLL_MS) }
        assertEquals(6f, g.boostDb, 0f)
        val switchedAt = 400L
        assertEquals(0f, g.rerouted(switchedAt), 0f)
        assertEquals(1, g.reroutes)
        assertEquals(0f, g.onLevel(-40f, switchedAt + 20), 0f)
        assertEquals(0f, g.onLevel(-40f, switchedAt + LouderVoice.ROUTE_SETTLE_MS - 1), 0f)
        // Then the same fade-in as when it was turned on.
        t = switchedAt + LouderVoice.ROUTE_SETTLE_MS
        assertEquals(0.5f, g.onLevel(-40f, t), 0f)
        repeat(11) { t += LouderVoice.POLL_MS; g.onLevel(-40f, t) }
        assertEquals(6f, g.boostDb, 0f)
        assertEquals("the limit stays as the person set it", VoiceBoost.HIGH, g.limit)
        assertEquals(0, g.cuts)
    }

    @Test
    fun guardSumsUpWhatItAllowedForTheEndOfCallLog() {
        val g = LouderGuard()
        assertEquals("unused", g.summary())
        g.turn(VoiceBoost.LOW, rmsDbfs = -40f, nowMs = 0)
        // Six quiet readings while it fades in, then four loud ones that cut it.
        var t = 0L
        repeat(6) { g.onLevel(-40.5f, ++t * 50) }
        repeat(4) { g.onLevel(-10.2f, ++t * 50) }
        g.rerouted(t * 50)
        assertEquals("cuts=1 reroutes=0 readings=10 full=20% avg=1.3dB level_p50=-41dBFS level_p90=-11dBFS", g.summary())
        // A new output while there is a boost counts.
        repeat(20) { g.onLevel(-40f, ++t * 50) }
        g.rerouted(t * 50)
        assertTrue(g.summary(), g.summary().startsWith("cuts=1 reroutes=1 readings=30 "))
        // Turned off again: still summed up for this call, until the reset.
        g.turn(VoiceBoost.OFF, -40f, ++t * 50)
        assertTrue(g.summary().startsWith("cuts=1 reroutes=1 readings=30"))
        g.reset()
        assertEquals("unused", g.summary())
    }

    // ---- what reaches the speaker --------------------------------------------------------

    @Test
    fun offLeavesEverySampleAsItWas() {
        val input = speech(peakDbfs = -1f, ms = 2_000)
        assertArrayEquals(input, simulate(input, boost = VoiceBoost.OFF).output)
        // On and off again: Linphone's gain back at 0 dB is x1, and MSVolume then skips the samples.
        val model = MsVolumeModel()
        model.setDbGain(LouderVoice.linphoneDb(3f))
        model.setDbGain(LouderVoice.linphoneDb(0f))
        val after = input.copyOf()
        chunks(after).forEach(model::process)
        assertArrayEquals(input, after)
    }

    @Test
    fun quietSpeechGetsThreeDecibelsWithoutClipping() {
        val input = speech(peakDbfs = -20f, ms = 4_000)
        val run = simulate(input, boost = VoiceBoost.LOW)
        assertEquals(0, run.clipped)
        assertEquals("never cut after the fade-in", 3f, run.boostPerChunk.drop(FADE_CHUNKS).min(), 0f)
        assertEquals(3.0, gainDb(input, run.output, fromChunk = FADE_CHUNKS), 0.05)
    }

    @Test
    fun turningLouderOnFadesInWithoutAStep() {
        val input = speech(peakDbfs = -20f, ms = 2_000)
        val run = simulate(input, boost = VoiceBoost.HIGH, onAtMs = 500)
        val steps = run.boostPerChunk.zipWithNext { a, b -> b - a }
        assertTrue("half a decibel at a time: ${run.boostPerChunk}", steps.all { it in 0f..LouderVoice.STEP_DB })
        assertEquals(0f, run.boostPerChunk[500 / CHUNK_MS - 1], 0f)
        assertEquals("full within 300 ms", 6f, run.boostPerChunk[(500 + 300) / CHUNK_MS], 0f)
        assertEquals(0, run.clipped)
    }

    @Test
    fun highBoostDoublesQuietSpeechAndRecoversAfterALoudSyllable() {
        val quiet = speech(peakDbfs = -20f, ms = 2_000)
        val run = simulate(quiet, boost = VoiceBoost.HIGH)
        assertEquals(0, run.clipped)
        assertEquals(6.0, gainDb(quiet, run.output, fromChunk = FADE_CHUNKS), 0.05)
        val transition = simulate(quiet + speech(peakDbfs = -1f, ms = 600) + quiet, boost = VoiceBoost.HIGH)
        assertEquals(0f, transition.lowestBoostDb, 0f)
        assertEquals(6f, transition.boostPerChunk.last(), 0f)
        assertTrue("less than 5 ms clipped at the loud onset (${transition.clipped})", transition.clipped < RATE / 200)
    }

    @Test
    fun loudSpeechIsNotBoostedIntoClipping() {
        val input = speech(peakDbfs = -1f, ms = 4_000)
        // What a plain +3 dB would do: most syllable peaks cut off.
        val plain = MsVolumeModel().also { it.setDbGain(LouderVoice.linphoneDb(3f)) }
        chunks(input.copyOf()).forEach(plain::process)
        assertTrue("plain +3 dB clips (${plain.clipped})", plain.clipped > 1_000)
        // Louder turned on while the other person talks loudly: nothing clips.
        val run = simulate(input, boost = VoiceBoost.LOW, onAtMs = 400)
        assertEquals(0, run.clipped)
        assertEquals(0f, run.lowestBoostDb, 0f)
        assertEquals(0, simulate(input, boost = VoiceBoost.HIGH, onAtMs = 400).clipped)
    }

    /**
     * The Gateway may already have raised a quiet caller (up to +3 dB, its peaks kept
     * below -3 dBFS) before this phone hears them. Louder measures what arrives, so
     * whatever came before, the result never clips, a quiet caller still gets the full
     * +6 dB, and a loud one gets nothing more.
     */
    @Test
    fun whateverArrivesTheBoostedVoiceStaysBelowFullScale() {
        for (peak in -40..-1 step 3) {
            val input = speech(peakDbfs = peak.toFloat(), ms = 3_000)
            val run = simulate(input, boost = VoiceBoost.HIGH)
            assertEquals("speech peaking at $peak dBFS clips", 0, run.clipped)
            val outPeak = 20 * log10(run.output.maxOf { abs(it.toInt()) } / 32768.0)
            assertTrue("speech peaking at $peak dBFS reaches $outPeak dBFS", outPeak <= maxOf(LouderVoice.CEILING_DBFS.toDouble(), peak + 0.01))
            if (peak <= -20) assertEquals("quiet caller at $peak dBFS", 6f, run.boostPerChunk.last(), 0f)
        }
        // A caller the Gateway already brought close to its own -3 dBFS limit: no more here.
        assertEquals(0f, simulate(speech(peakDbfs = -3f, ms = 3_000), boost = VoiceBoost.HIGH).boostPerChunk.drop(FADE_CHUNKS).max(), 0f)
    }

    @Test
    fun aSuddenLoudVoiceClipsOnlyUntilTheGuardHearsIt() {
        // Quiet for 2 s, then loud for 3 s, then quiet again: Louder on from the start.
        val quiet = speech(peakDbfs = -20f, ms = 2_000)
        val loud = speech(peakDbfs = -1f, ms = 3_000)
        val quietAgain = speech(peakDbfs = -20f, ms = 6_000)
        val input = quiet + loud + quietAgain
        for (limit in listOf(VoiceBoost.LOW, VoiceBoost.HIGH)) {
            val run = simulate(input, boost = limit)
            val onsetChunk = 2_000 / CHUNK_MS
            // Before the loud part: nothing clipped. In its first 100 ms: a little. After that: nothing.
            assertEquals(0, run.clippedPerChunk.take(onsetChunk).sum())
            val first100ms = run.clippedPerChunk.drop(onsetChunk).take(100 / CHUNK_MS).sum()
            assertEquals(0, run.clippedPerChunk.drop(onsetChunk + 100 / CHUNK_MS).sum())
            assertTrue("only the onset clips at +${limit.db} dB ($first100ms samples)", first100ms < ONSET_CLIP_LIMIT)
            // Held off through the loud speech, and the full boost again after it.
            val endOfLoud = (2_000 + 3_000) / CHUNK_MS
            assertTrue(run.boostPerChunk.subList(onsetChunk + 5, endOfLoud).all { it == 0f })
            assertEquals(limit.db.toFloat(), run.boostPerChunk.last(), 0f)
        }
    }

    // ---- helpers -------------------------------------------------------------------------

    private class Run(
        val output: ShortArray,
        val clipped: Int,
        val clippedPerChunk: List<Int>,
        val boostPerChunk: List<Float>,
        val lowestBoostDb: Float,
    )

    /**
     * [input] through Linphone's filter in 20 ms chunks; with [boost], the guard is
     * turned on at [onAtMs] and polled every [LouderVoice.POLL_MS], and its boost set
     * on the filter, as the engine sets `Core.playbackGainDb`. The lowest boost counts
     * from the end of the fade-in.
     */
    private fun simulate(input: ShortArray, boost: VoiceBoost, onAtMs: Long = 0): Run {
        val model = MsVolumeModel()
        val guard = LouderGuard()
        val out = input.copyOf()
        var applied = 0f
        var lastPoll = 0L
        var lowest = Float.MAX_VALUE
        var full = false
        val clippedPer = mutableListOf<Int>()
        val boostPer = mutableListOf<Float>()
        fun apply(db: Float) {
            if (db != applied) {
                model.setDbGain(LouderVoice.linphoneDb(db))
                applied = db
            }
        }
        fun level() = LouderVoice.levelDbfs(model.playVolume())
        var t = 0L
        for (chunk in chunks(out)) {
            if (boost != VoiceBoost.OFF && !guard.on && t >= onAtMs) {
                apply(guard.turn(boost, level(), t))
                lastPoll = t
            } else if (guard.on && t - lastPoll >= LouderVoice.POLL_MS) {
                apply(guard.onLevel(level(), t))
                lastPoll = t
            }
            val before = model.clipped
            model.process(chunk)
            clippedPer += model.clipped - before
            boostPer += applied
            if (guard.on && (full || t >= onAtMs + FADE_CHUNKS * CHUNK_MS)) {
                full = true
                lowest = minOf(lowest, applied)
            }
            t += CHUNK_MS
        }
        return Run(out, model.clipped, clippedPer, boostPer, if (lowest == Float.MAX_VALUE) 0f else lowest)
    }

    /** Views of [signal] in 20 ms chunks that write through to it. */
    private fun chunks(signal: ShortArray): Sequence<ShortArray> = sequence {
        var i = 0
        while (i < signal.size) {
            val end = minOf(signal.size, i + CHUNK)
            val c = signal.copyOfRange(i, end)
            yield(c)
            c.copyInto(signal, i)
            i = end
        }
    }

    private fun tone(rmsDbfs: Float, ms: Int, hz: Double = 440.0): ShortArray {
        val amp = 32768 * 10.0.pow(rmsDbfs / 20.0) * sqrt(2.0)
        return ShortArray(RATE * ms / 1000) { (amp * sin(2 * PI * hz * it / RATE)).roundToInt().toShort() }
    }

    /**
     * Speech-like: 180 ms syllables with 120 ms gaps, each a voiced sound (five
     * harmonics of 140 Hz) under a Hann envelope, its loudest sample at [peakDbfs].
     */
    private fun speech(peakDbfs: Float, ms: Int): ShortArray {
        val n = RATE * ms / 1000
        val raw = DoubleArray(n) { i ->
            val t = i.toDouble() / RATE
            val inSyllable = (i % (RATE * 300 / 1000)).toDouble() / RATE
            if (inSyllable > 0.180) 0.0 else {
                val env = 0.5 - 0.5 * cos(2 * PI * inSyllable / 0.180)
                env * (1..5).sumOf { h -> sin(2 * PI * 140.0 * h * t + h) / h }
            }
        }
        val peak = raw.maxOf { abs(it) }
        val target = 32768 * 10.0.pow(peakDbfs / 20.0)
        return ShortArray(n) { (raw[it] / peak * target).roundToInt().coerceIn(-32767, 32767).toShort() }
    }

    private fun rms(s: ShortArray): Double = sqrt(s.sumOf { it.toDouble() * it } / s.size)

    private fun gainDb(input: ShortArray, output: ShortArray, fromChunk: Int = 0): Double {
        val from = fromChunk * CHUNK
        return 20 * log10(rms(output.copyOfRange(from, output.size)) / rms(input.copyOfRange(from, input.size)))
    }

    private companion object {
        const val RATE = 16_000
        const val CHUNK_MS = 20
        const val CHUNK = RATE * CHUNK_MS / 1000

        /** The fade-in to +6 dB: 12 readings of half a decibel, and some margin. */
        const val FADE_CHUNKS = 300 / CHUNK_MS

        /**
         * Samples (16 kHz) that may clip in the first 100 ms of a sudden loud voice: 12 at
         * +6 dB and none at +3 dB with the newest-chunk reading, 32 and 11 without it.
         */
        const val ONSET_CLIP_LIMIT = 40
    }
}
