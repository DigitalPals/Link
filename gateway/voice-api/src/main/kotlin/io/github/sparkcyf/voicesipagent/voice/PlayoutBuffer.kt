package io.github.sparkcyf.voicesipagent.voice

import kotlin.math.abs

/**
 * One call, one direction. The modem delivers and consumes several frames in one burst.
 * The SIP mixer ticks every 20 ms. Depth alone cannot distinguish three frames arriving
 * together from 60 ms of lead, so toward Link we wait a real tick after the first push.
 * In reverse the producer is steady and we prime for a burst plus jitter margin.
 *
 * Once playing, a frame's slack is how much later it could have arrived (toward Link), or how
 * much earlier the modem could have asked for it (toward the phone), without a gap. A 32 s window
 * keeps each modem burst's least slack, read against the schedule before any correction, so a
 * correction never hides what it corrected. The latest burst in the window keeps at least 20 ms
 * and the earliest at least 30 ms, so two consecutive bursts each 14 ms late still play. Recent
 * bursts keep at most 80 ms. Latency comes back only when the whole window shows a spare frame.
 *
 * Each correction moves playout by one frame. Over voiced audio it resamples by 0.6 %, or 1.9 %
 * when urgent, so drift between the two clocks never becomes a gap or a skip. In a quiet stretch
 * it finishes within one or two frames. Speech is never repeated, nothing older than 200 ms plays,
 * and [pull] reports a frame played only when it was made from at least half a frame of real PCM.
 *
 * The producer and consumer own their scratch frames. No allocation, I/O or callbacks under
 * this lock. The clock arguments are monotonic milliseconds, local to this port.
 */
class PlayoutBuffer(private val towardLink: Boolean) {
    private val size = PcmFormat.WIDEBAND.frameSamples
    private val slots = Array(CAPACITY) { PcmFormat.WIDEBAND.silence() }
    private val arrival = LongArray(CAPACITY)
    private val number = LongArray(CAPACITY)
    private var head = 0
    private var depth = 0
    /** Samples of the head frame already played. */
    private var offset = 0
    private var running = false
    private var activeAt: Long? = null
    private var priming = true
    private var join = true
    private var previous = 0
    private var lastPull = -1L

    // The playout clock: pulls while running, frames pushed, and samples played or shed.
    private var ticks = 0L
    private var pushed = 0L
    private var used = 0L
    /** Correction still to make, in samples: positive sheds audio, negative stretches it. */
    private var pending = 0
    private var trimmed = 0
    /** An underrun's deadline, scored when the frame it waited for arrives. */
    private var missed = false
    private var missedAt = 0L
    private var missedTick = 0L

    // Slack window: BLOCKS of BLOCK_MS, each with its lowest slack and its highest burst minimum.
    private val lowest = LongArray(BLOCKS) { Long.MAX_VALUE }
    private val highest = LongArray(BLOCKS) { Long.MIN_VALUE }
    private var block = 0
    private var blockAt = 0L
    private var filled = false
    private var filledAt = 0L
    private var inBurst = false
    private var burstAt = 0L
    private var burstLow = 0L
    // Set by span(), under the current schedule: the window's least slack, the recent bursts'
    // greatest, and the least slack to keep.
    private var worst = 0L
    private var best = 0L
    private var floor = 0L

    @Volatile var drops = 0L
        private set
    @Volatile var underruns = 0L
        private set
    @Volatile var activeDrops = 0L
        private set
    @Volatile var activeUnder = 0L
        private set
    @Volatile var firstGapMs = 0L
        private set
    @Volatile var maxDepth = 0L
        private set
    @Volatile var maxPullMs = 0L
        private set

    @Synchronized fun start() { running = true }

    @Synchronized fun verified(nowMs: Long) {
        if (running && activeAt == null) activeAt = nowMs
    }

    @Synchronized fun stop() {
        running = false
        depth = 0
        offset = 0
        previous = 0
        priming = true
        join = true
        activeAt = null
        lastPull = -1L
        ticks = 0L
        pushed = 0L
        used = 0L
        pending = 0
        trimmed = 0
        missed = false
        clearWindow()
        inBurst = false
        for (frame in slots) frame.fill(0)
    }

    private fun dropped() {
        drops++
        if (activeAt != null) activeDrops++
    }

    private fun discard() {
        used += size - offset
        offset = 0
        head = (head + 1) % slots.size
        depth--
        dropped()
        join = true
    }

    @Synchronized fun push(frame: ShortArray, nowMs: Long) {
        if (!running) return
        require(frame.size == size)
        if (depth == slots.size) discard()
        val tail = (head + depth) % slots.size
        frame.copyInto(slots[tail])
        arrival[tail] = nowMs
        number[tail] = pushed
        depth++
        maxDepth = maxOf(maxDepth, depth.toLong())
        if (missed) {
            missed = false
            note(missedAt - nowMs - FRAME * (missedTick - 1 - pushed), if (towardLink) nowMs else missedAt, nowMs)
        }
        pushed++
    }

    /** Always fills out. Only true means a real frame (including genuine silence) was played. */
    @Synchronized fun pull(out: ShortArray, nowMs: Long): Boolean {
        require(out.size == size)
        if (!running) {
            out.fill(0)
            return false
        }
        if (lastPull >= 0) maxPullMs = maxOf(maxPullMs, nowMs - lastPull)
        lastPull = nowMs
        ticks++
        while (depth > 0 && nowMs - arrival[head] >= slots.size * VoiceFormat.FRAME_MS) discard()
        val available = depth * size - offset
        if (!priming && available < size) {
            underruns++
            activeAt?.let {
                activeUnder++
                if (activeUnder == 1L) firstGapMs = maxOf(1L, nowMs - it)
            }
            priming = true
            pending = 0
            missed = true
            missedAt = nowMs
            missedTick = ticks
            // Toward Link the mixer sends whatever we write: finish the stretched remainder.
            if (towardLink && available > 0) return drain(out, available)
        }
        if (priming) {
            val ready = if (towardLink) depth >= 2 && nowMs - arrival[head] >= VoiceFormat.FRAME_MS
                else depth >= 5
            if (!ready) {
                // A short continuation to zero, never repeat a frame of private speech.
                out.fill(0)
                if (previous != 0) blend(out, previous)
                previous = 0
                join = true
                return false
            }
            priming = false
        }
        val n = size + if (join) 0 else step(nowMs, available)
        measure(n, nowMs)
        read(out, n)
        if (join) blend(out, previous)
        join = false
        // The tap accepts only real PCM. Taper the last real frame if the burst
        // exhausts our reserve, so a missing write never needs a fake acknowledgement.
        if (!towardLink && depth * size - offset < size) {
            for (i in 0 until FADE) {
                val j = out.lastIndex - i
                out[j] = (out[j] * i / FADE).toShort()
            }
            join = true
        }
        previous = out.last().toInt()
        return true
    }

    /** Plays the last [left] samples of a stretched frame, then continues to zero. Never acknowledged. */
    private fun drain(out: ShortArray, left: Int): Boolean {
        for (i in 0 until left) out[i] = at(i).toShort()
        advance(left)
        val from = out[left - 1].toInt()
        val end = minOf(size, maxOf(FADE, left + FADE / 2))
        for (i in left until size) out[i] = if (i < end) (from * (end - i) / (end - left + 1)).toShort() else 0
        previous = out.last().toInt()
        join = true
        return false
    }

    /** This frame's correction in samples: positive sheds audio, negative stretches it. */
    private fun step(nowMs: Long, available: Int): Int {
        slide(nowMs)
        val known = span()
        val over = depth >= slots.size - 2 || known && best > MAX_SLACK
        if (over) {
            if (pending <= 0) pending = size
        } else if (known) {
            // A late burst during a shed: keep what is left.
            if (pending > 0 && worst < floor) pending = 0
            if (pending == 0) {
                if (worst < floor) {
                    if (best + FRAME <= MAX_SLACK) pending = -size
                } else if (worst >= floor + FRAME + HYSTERESIS && nowMs - filledAt >= SETTLE_MS) {
                    pending = size
                }
            }
        }
        if (pending == 0) return 0
        val shed = pending > 0
        val most = if (shed) minOf(pending, available - size) else minOf(-pending, size / 2)
        if (most <= 0) return 0
        if (abs(previous) < QUIET && quiet(if (shed) size + most else size - most)) {
            if (shed) {
                trimmed += most
                while (trimmed >= size) {
                    trimmed -= size
                    dropped()
                }
            }
            return take(if (shed) most else -most)
        }
        val urgent = if (shed) over || known && worst >= floor + 2 * FRAME + HYSTERESIS
            else known && worst < MIN_SLACK
        val rate = minOf(most, if (urgent) FAST else SLOW)
        return take(if (shed) rate else -rate)
    }

    private fun take(adjust: Int): Int {
        pending -= adjust
        return adjust
    }

    /** Scores every frame whose first sample this pull plays: the pull is its deadline. */
    private fun measure(n: Int, nowMs: Long) {
        var k = if (offset == 0) 0 else 1
        while (k < depth && k * size < offset + n) {
            val s = (head + k) % slots.size
            note(nowMs - arrival[s] - FRAME * (ticks - 1 - number[s]), if (towardLink) arrival[s] else nowMs, nowMs)
            k++
        }
    }

    /**
     * Records a frame's slack. Callers subtract a frame time for each frame of delay that
     * corrections, fill and drops had added by then ([ticks] - 1 - its number), so all entries
     * read against one schedule. Frames of one modem burst ([modemAt]) also make one entry for
     * the burst: its least slack.
     */
    private fun note(slack: Long, modemAt: Long, nowMs: Long) {
        slide(nowMs)
        if (!filled) {
            filled = true
            filledAt = nowMs
        }
        lowest[block] = minOf(lowest[block], slack)
        if (inBurst && abs(modemAt - burstAt) <= BURST_MS) {
            burstLow = minOf(burstLow, slack)
        } else {
            if (inBurst) highest[block] = maxOf(highest[block], burstLow)
            inBurst = true
            burstAt = modemAt
            burstLow = slack
        }
    }

    private fun slide(nowMs: Long) {
        if (!filled) {
            blockAt = nowMs
            return
        }
        val steps = (nowMs - blockAt) / BLOCK_MS
        if (steps <= 0) return
        if (steps >= BLOCKS) {
            clearWindow()
            blockAt = nowMs
            return
        }
        repeat(steps.toInt()) {
            block = (block + 1) % BLOCKS
            lowest[block] = Long.MAX_VALUE
            highest[block] = Long.MIN_VALUE
        }
        blockAt += steps * BLOCK_MS
        if (lowest.all { it == Long.MAX_VALUE }) filled = false
    }

    private fun clearWindow() {
        lowest.fill(Long.MAX_VALUE)
        highest.fill(Long.MIN_VALUE)
        filled = false
    }

    /** False until the window holds a slack. */
    private fun span(): Boolean {
        var lo = Long.MAX_VALUE
        var hi = Long.MIN_VALUE
        for (b in 0 until BLOCKS) {
            lo = minOf(lo, lowest[b])
            hi = maxOf(hi, highest[b])
        }
        if (lo == Long.MAX_VALUE) return false
        if (hi < lo) hi = lo
        // Drift spreads a long window, so the latency cap reads only bursts of the last two blocks.
        var recent = maxOf(highest[block], highest[(block + BLOCKS - 1) % BLOCKS])
        if (recent < lo) recent = lo
        // Frames of delay added so far by corrections, fill and drops, for the next frame to start.
        val shift = Math.floorDiv(size * (ticks - 1) - used, size.toLong()) * FRAME
        worst = lo + shift
        best = recent + shift
        // Small variations in the mixer clock do not buy a reserve for a late
        // modem burst. Allow 6 ms either side of the tick before using the
        // observed spread to reduce the startup margin.
        val spread = (hi - lo - MIXER_SPREAD).coerceAtLeast(0L)
        floor = maxOf(MIN_SLACK, PRIOR_SLACK - spread)
        return true
    }

    private fun quiet(n: Int): Boolean {
        for (k in 0 until n) if (abs(at(k)) >= QUIET) return false
        return true
    }

    private fun at(k: Int): Int {
        val p = offset + k
        return slots[(head + p / size) % slots.size][p % size].toInt()
    }

    /** Plays the next [n] samples as one frame, by linear interpolation when [n] differs. */
    private fun read(out: ShortArray, n: Int) {
        if (n == out.size) {
            for (i in out.indices) out[i] = at(i).toShort()
        } else {
            val last = (out.size - 1).toLong()
            for (i in out.indices) {
                val x = i * (n - 1).toLong()
                val k = (x / last).toInt()
                val frac = (x % last).toInt()
                val a = at(k)
                out[i] = if (frac == 0) a.toShort() else (a + (at(k + 1) - a) * frac / last).toInt().toShort()
            }
        }
        advance(n)
    }

    private fun advance(n: Int) {
        offset += n
        used += n
        while (offset >= size && depth > 0) {
            offset -= size
            head = (head + 1) % slots.size
            depth--
        }
    }

    private fun blend(out: ShortArray, start: Int) {
        for (i in 0 until FADE) out[i] = (start + (out[i] - start) * i / FADE).toShort()
    }

    private companion object {
        const val CAPACITY = 10
        const val QUIET = 100 // about -50 dBFS
        const val FADE = 80 // 5 ms at 16 kHz
        const val FRAME = VoiceFormat.FRAME_MS.toLong()
        const val MIN_SLACK = 20L
        const val PRIOR_SLACK = 30L
        const val MIXER_SPREAD = 12L
        const val MAX_SLACK = 80L
        const val HYSTERESIS = 10L
        const val SETTLE_MS = 4_000L
        const val BLOCKS = 16
        const val BLOCK_MS = 2_000L
        const val BURST_MS = 10L
        const val SLOW = 2 // samples per frame: 0.6 %
        const val FAST = 6 // 1.9 %
    }
}
