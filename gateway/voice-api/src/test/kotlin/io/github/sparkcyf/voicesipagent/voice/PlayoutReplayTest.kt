package io.github.sparkcyf.voicesipagent.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Replays the modem and the SIP mixer against one [PlayoutBuffer] for whole calls. The modem
 * moves three 20 ms frames at each burst time and the mixer one frame every 20 ms from its
 * phase. A modem burst wins a tie. Toward Link the modem pushes and the mixer pulls; toward the
 * phone the mixer pushes and the modem pulls.
 */
class PlayoutReplayTest {
    private class Replay(private val towardLink: Boolean, private val signal: Signal, bursts: Int) {
        val q = PlayoutBuffer(towardLink)
        private val frame = ShortArray(SIZE)
        private val out = ShortArray(SIZE)
        private val arrived = LongArray(bursts * 6 + 8)
        private var pushed = 0
        private var seen = -1
        private var last = 0
        private var burstSlack = Long.MAX_VALUE
        private var stopAt = Long.MAX_VALUE
        var real = 0L; private set
        val frames get() = pushed.toLong()
        /** Fill after the first real frame while the source still sends. */
        var gaps = 0L; private set
        private var firstAt = -1L
        private var lastPush = -1L
        var realAfterSource = 0L; private set
        /** Largest change between neighbouring played samples: a skip or a click shows here. */
        var maxStep = 0; private set
        /** Longest time a played frame had waited since it arrived. */
        var maxAge = 0L; private set
        var backwards = 0; private set
        /** Each modem burst's least slack in ms: how much later its frames could have come, or its request earlier. */
        val slack = ArrayList<Long>()

        fun run(bursts: LongArray, phase: Long, wobble: Int = 0, sourceUntil: Long = Long.MAX_VALUE) {
            stopAt = sourceUntil
            q.start()
            val rnd = Random(phase)
            var k = 0L
            var tick = phase
            for ((i, t) in bursts.withIndex()) {
                while (tick < t) {
                    if (towardLink) take(tick) else if (tick < stopAt) give(tick)
                    k++
                    tick = maxOf(tick + 1, phase + 20 * k + if (wobble > 0) rnd.nextInt(2 * wobble + 1) - wobble else 0)
                }
                repeat(3) { if (!towardLink) take(t) else if (t < stopAt) give(t) }
                if (!towardLink) closeBurst()
                if (i == 4) q.verified(t)
            }
        }

        private fun give(now: Long) {
            signal.frame(pushed.toLong(), frame)
            if (pushed < arrived.size) arrived[pushed] = now
            pushed++
            lastPush = now
            q.push(frame, now)
        }

        private fun take(now: Long) {
            if (!q.pull(out, now)) {
                if (firstAt >= 0 && now < stopAt) gaps++
                last = out.last().toInt()
                return
            }
            real++
            if (firstAt < 0) firstAt = now
            if (now >= stopAt && now > lastPush + AGE_LIMIT) realAfterSource++
            for (s in out) {
                maxStep = maxOf(maxStep, abs(s - last))
                last = s.toInt()
            }
            val raw = signal.decode(out.last().toInt()) ?: return
            // Stairs repeats its levels: take the frame nearest the last one heard.
            val base = maxOf(seen, 0) / Stairs.WRAP * Stairs.WRAP
            val newest = listOf(base - Stairs.WRAP + raw, base + raw, base + Stairs.WRAP + raw).minBy { abs(it - seen) }
            if (newest < seen) backwards++
            val age = now - arrived[newest]
            maxAge = maxOf(maxAge, age)
            if (towardLink) {
                // The first frame of each burst has the least slack.
                while (seen < newest) {
                    seen++
                    if (seen % 3 == 0) slack.add(now - arrived[seen])
                }
            } else {
                seen = maxOf(seen, newest)
                burstSlack = minOf(burstSlack, age)
            }
        }

        private fun closeBurst() {
            if (burstSlack != Long.MAX_VALUE) slack.add(burstSlack)
            burstSlack = Long.MAX_VALUE
        }
    }

    private interface Signal {
        fun frame(n: Long, into: ShortArray)
        /** The frame a played sample came from, modulo [Stairs.WRAP], if the signal names it. */
        fun decode(sample: Int): Int? = null
    }

    /** Sustained 160 Hz voicing with harmonics: never quiet, continuous across frames. */
    private object Voiced : Signal {
        val table = ShortArray(100) {
            val x = 2 * PI * it / 100
            (6_000 * sin(x) + 2_500 * sin(2 * x + 0.5) + 1_200 * sin(3 * x + 1.0)).toInt().toShort()
        }
        val step = table.indices.maxOf { abs(table[it] - table[(it + 1) % table.size]) }
        override fun frame(n: Long, into: ShortArray) {
            for (i in into.indices) into[i] = table[((n * SIZE + i) % table.size).toInt()]
        }
    }

    /** Voiced for 1.2 s, then 0.6 s of digital silence, like a talker pausing. */
    private object Talk : Signal {
        override fun frame(n: Long, into: ShortArray) {
            if (n % 90 < 60) Voiced.frame(n, into) else into.fill(0)
        }
    }

    private object Silence : Signal {
        override fun frame(n: Long, into: ShortArray) = into.fill(0)
    }

    /** Each frame holds one level that names it, so the listener can tell which frame it hears. */
    private object Stairs : Signal {
        const val WRAP = 3_500
        override fun frame(n: Long, into: ShortArray) = into.fill((1_000 + 8 * (n % WRAP)).toShort())
        override fun decode(sample: Int) = ((sample - 1_000) / 8).takeIf { sample >= 1_000 }
    }

    private fun schedule(intervals: List<Long>): LongArray {
        val at = LongArray(intervals.size + 1)
        for (i in intervals.indices) at[i + 1] = at[i] + intervals[i]
        return at
    }

    private fun regular(n: Int) = List(n) { 60L }
    private fun alternating(n: Int) = List(n) { if (it % 2 == 0) 74L else 46L }
    private fun cluster(base: List<Long>, at: Int, intervals: List<Long>) =
        base.toMutableList().also { for (i in intervals.indices) it[at + i] = intervals[i] }

    /** Modem bursts on a clock [ppm] slower (positive) or faster than the mixer's. */
    private fun drift(n: Int, ppm: Double) = LongArray(n) { 60L * it + (60.0 * it * ppm / 1e6).roundToLong() }

    private fun replay(towardLink: Boolean, bursts: LongArray, phase: Long, signal: Signal = Voiced, wobble: Int = 0) =
        Replay(towardLink, signal, bursts.size).also { it.run(bursts, phase, wobble) }

    private fun assertClean(r: Replay, what: String) {
        assertEquals("$what: fill after the first frame", 0L, r.gaps)
        assertEquals("$what: underruns", 0L, r.q.underruns)
        assertEquals("$what: drops", 0L, r.q.drops)
        assertTrue("$what: depth ${r.q.maxDepth}", r.q.maxDepth <= 8)
    }

    private fun assertSmooth(r: Replay, what: String) =
        assertTrue("$what: step ${r.maxStep}", r.maxStep <= Voiced.step * 103 / 100 + 2)

    @Test fun twoLateBurstsInARowPlayInEveryMixerPhase() {
        // 74, 74, 46, 46 ms toward Link: bursts 14 then 28 ms late. Toward the phone the
        // modem asks early instead: 46, 46, 74, 74. Mid-call, after a steady or a jittery start.
        val late = listOf(74L, 74L, 46L, 46L)
        val early = listOf(46L, 46L, 74L, 74L)
        for (link in listOf(true, false)) {
            for ((name, base) in listOf("steady" to regular(1_000), "alternating" to alternating(1_000))) {
                val bursts = schedule(cluster(base, 500, if (link) late else early))
                for (phase in 0L until 20L) {
                    val r = replay(link, bursts, phase)
                    assertClean(r, "$name link=$link phase=$phase")
                    assertSmooth(r, "$name link=$link phase=$phase")
                }
            }
            // The mixer's own clock may wobble too.
            val bursts = schedule(cluster(regular(1_000), 500, if (link) late else early))
            for (wobble in listOf(2, 4, 6)) for (phase in 0L until 20L) {
                assertClean(replay(link, bursts, phase, wobble = wobble), "wobble=$wobble link=$link phase=$phase")
            }
        }
    }

    @Test fun halfAnHourOfClockDriftEitherWayWithSustainedVoicing() {
        // The modem's clock 50 ppm slow, then fast: 90 ms apart after 30 minutes. Constant
        // voicing never offers a quiet frame, so corrections resample and never skip or fill.
        for (ppm in listOf(50.0, -50.0)) for (link in listOf(true, false)) {
            val bursts = drift(30_000, ppm)
            val phases = if (link && ppm > 0) 0L until 20L else 0L until 20L step 5
            for (phase in phases) {
                val r = replay(link, bursts, phase)
                assertClean(r, "ppm=$ppm link=$link phase=$phase")
                assertSmooth(r, "ppm=$ppm link=$link phase=$phase")
            }
        }
    }

    @Test fun heavyDriftAndRandomJitterStayGapFree() {
        val rnd = Random(7)
        val jitter = LongArray(3_000) { i ->
            val r = rnd.nextDouble()
            60L * i + when {
                r < 0.6 -> rnd.nextInt(4)
                r < 0.95 -> 10 + rnd.nextInt(8)
                r < 0.995 -> 25 + rnd.nextInt(10)
                else -> 40 + rnd.nextInt(15)
            }
        }
        for (link in listOf(true, false)) {
            for (phase in 0L until 20L) assertClean(replay(link, jitter, phase), "jitter link=$link phase=$phase")
            for (ppm in listOf(5_000.0, -5_000.0)) for (phase in 0L until 20L step 5) {
                val r = replay(link, drift(3_000, ppm), phase, Stairs)
                assertClean(r, "ppm=$ppm link=$link phase=$phase")
                // Latency stays near the cap even when drift outruns the window.
                assertTrue("ppm=$ppm link=$link ${r.slack.max()}", r.slack.drop(200).all { it in 0..MAX_SLACK + 10 })
            }
        }
    }

    @Test fun healthyCallsStayNearTheLeastSafeLatency() {
        val bursts = schedule(regular(1_000))
        for (link in listOf(true, false)) for (phase in 0L until 20L) {
            val r = replay(link, bursts, phase, Stairs)
            val what = "link=$link phase=$phase"
            assertClean(r, what)
            assertEquals(what, 0, r.backwards)
            // Every burst keeps 30 ms for two late bursts in a row, plus under a frame for the
            // mixer's phase. Toward the phone priming starts near 80 ms, then gives some back.
            val settled = r.slack.drop(400)
            val top = if (link) 49L else 59L
            assertTrue("$what ${settled.min()}..${settled.max()}", settled.all { it in 30..top })
            assertTrue(what, r.maxAge <= 120)
        }
    }

    @Test fun pausesInSpeechTakeCorrectionsAtOnce() {
        // 1000 ppm needs a frame every 20 s. The side that sheds does it in a pause and counts
        // each frame as a drop. The side that stretches never drops. No step exceeds the talker's own.
        val talkStep = (0 until 180).maxOf { n ->
            val a = ShortArray(SIZE).also { Talk.frame(n.toLong(), it) }
            val b = ShortArray(SIZE).also { Talk.frame(n + 1L, it) }
            maxOf(abs(b[0] - a.last()), (1 until SIZE).maxOf { abs(a[it] - a[it - 1]) })
        }
        for (ppm in listOf(1_000.0, -1_000.0)) for (link in listOf(true, false)) for (phase in 0L until 20L step 5) {
            val r = replay(link, drift(6_000, ppm), phase, Talk)
            val what = "ppm=$ppm link=$link phase=$phase"
            assertEquals(what, 0L, r.gaps)
            assertEquals(what, 0L, r.q.underruns)
            assertTrue("$what: step ${r.maxStep}", r.maxStep <= talkStep)
            if ((ppm < 0) == link) assertTrue("$what: drops ${r.q.drops}", r.q.drops in 12L..22L)
            else assertTrue("$what: drops ${r.q.drops}", r.q.drops <= 1)
        }
    }

    @Test fun aStallNeverPlaysStaleSpeechAndLatencyComesBack() {
        // Five bursts held back, then delivered with the sixth: 300 ms without audio, then a
        // flood. Nothing older than the age limit plays, nothing repeats, latency comes back.
        val bursts = LongArray(2_000) { i -> if (i in 330..334) 60L * 335 else 60L * i }
        for (link in listOf(true, false)) for (phase in 0L until 20L) {
            val r = replay(link, bursts, phase, Stairs)
            val what = "link=$link phase=$phase"
            assertTrue("$what: underruns ${r.q.underruns}", r.q.underruns in 1L..2L)
            assertTrue("$what: age ${r.maxAge}", r.maxAge < AGE_LIMIT)
            assertEquals(what, 0, r.backwards)
            assertTrue(what, r.q.maxDepth <= 10)
            // Within 4 s it sheds the flood back under the cap. Once the window forgets the
            // stall, it rests where any call settles: 30 ms, plus up to a frame and 10 ms.
            assertTrue(what, r.slack.drop(400).all { it in 0..MAX_SLACK })
            assertTrue(what, r.slack.drop(1_300).all { it in 30..59 })
        }
    }

    @Test fun stretchedFramesAreRealPcmAndNothingPlaysAfterTheSource() {
        // Digital silence from a source 5000 ppm slower than its listener: the buffer stretches
        // in quiet frames, each made from at least half a frame of real PCM, so each counts as
        // played. Once the source stops, nothing more is acknowledged.
        for (link in listOf(true, false)) for (phase in 0L until 20L step 5) {
            val r = Replay(link, Silence, 1_500)
            r.run(drift(1_500, if (link) 5_000.0 else -5_000.0), phase, sourceUntil = 60_000)
            val what = "link=$link phase=$phase"
            assertEquals(what, 0L, r.gaps)
            assertEquals(what, 0L, r.realAfterSource)
            // A stretch adds one played frame per frame of correction: 300 ms over the call.
            assertTrue("$what: ${r.real} played of ${r.frames}", r.real in r.frames - 10..r.frames + 16)
        }
    }

    private companion object {
        const val SIZE = 320
        const val MAX_SLACK = 80L
        const val AGE_LIMIT = 200L
    }
}
