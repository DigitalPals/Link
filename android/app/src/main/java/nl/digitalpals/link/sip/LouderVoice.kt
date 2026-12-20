package nl.digitalpals.link.sip

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import nl.digitalpals.link.domain.VoiceBoost

/**
 * Louder: up to +3 or +6 dB on the other person's voice only, for one call, off until the
 * person turns it on.
 *
 * Linphone 5.5.47 boosts what it receives in its receive-side volume filter
 * (mediastreamer2's MSVolume `volrecv`: after the decoder, before the speaker), the
 * one `Core.playbackGainDb` sets (`set_playback_gain_db`). The microphone, the
 * outgoing audio and the echo canceller have filters of their own and are not
 * touched. That filter takes its "dB" as power: it multiplies every sample by
 * 10^(dB/10), so a real +3 dB (x1.41) is 1.5 there ([linphoneDb]). At 0 it leaves
 * the samples as they are. It clips hard at full scale, and it applies a new gain
 * from the next chunk on, as one step: [LouderGuard] keeps the boost away from full
 * scale and moves it in small steps.
 *
 * The guard reads the incoming level that filter measures before its gain
 * (`Call.playVolume`) every [POLL_MS]. It assumes a speech peak stands up to
 * [CREST_DB] above that smoothed level, and up to [CHUNK_CREST_DB] above the newest
 * chunk's own level ([newestChunkDbfs]), and allows only the boost that keeps such a
 * peak below [CEILING_DBFS] ([room]): the full 6 dB up to -25 dBFS, none from
 * -19 dBFS. The level already holds whatever the Gateway added on the Pixel, so the
 * ceiling caps the boost of both together: a quiet caller still gets the full +6 dB
 * here, a caller the Gateway already brought up gets only what is left.
 *
 * When the level leaves less room it cuts at once; it comes back in [STEP_DB] steps
 * every [RELEASE_EVERY_MS] once the level has left more room for [HOLD_MS]. Turned
 * on or up, it fades in by [STEP_DB] per reading; turned down or off, it fades out by
 * [FADE_DOWN_DB] per reading. A new output (earpiece, speaker, Bluetooth) or a new
 * audio stream takes the boost away until it has played for [ROUTE_SETTLE_MS], then
 * it fades in again. It reacts to the level, so a sudden loud start can still clip
 * for a reading or two (LouderVoiceTest measures it).
 */
internal object LouderVoice {
    /** Where the boosted peaks have to stay below, in dBFS. */
    const val CEILING_DBFS = -1f

    /** How far a speech peak can stand above the smoothed level Linphone reports. */
    const val CREST_DB = 18f

    /** How far a peak can stand above the level of the newest 20 ms chunk on its own. */
    const val CHUNK_CREST_DB = 12f

    /** The boost moves up in these steps (rounded down: never more than the room). */
    const val STEP_DB = 0.5f

    /** How often the guard reads the incoming level. */
    const val POLL_MS = 20L

    /** Turned on or up, or after a new output: one [STEP_DB] at most this often. */
    const val FADE_EVERY_MS = POLL_MS

    /** Turned down or off by the person: at most this much less per reading. */
    const val FADE_DOWN_DB = 1f

    /** After the level last held the boost down, how long before it comes back. */
    const val HOLD_MS = 600L

    /** Coming back after the level held it down: one [STEP_DB] at most this often. */
    const val RELEASE_EVERY_MS = 100L

    /** After a new output or audio stream, how long before the boost fades in again. */
    const val ROUTE_SETTLE_MS = 600L

    /** `Call.playVolume` before any audio went through the filter (MSVolume's `MS_VOLUME_DB_LOWEST`). */
    const val NO_AUDIO = -120f

    /** MSVolume's smoothing: each chunk moves its level this share of the way (`COEF`). */
    const val METER_COEF = 0.2f

    /** MSVolume measures RMS / (0.7 x full scale) and reports 10·log10 of it. */
    private val RMS_FACTOR_DB = 20f * log10(0.7f)

    /** Linphone's playback gain for a real [realDb]: its MSVolume applies 10^(x/10) to the samples. */
    fun linphoneDb(realDb: Float): Float = realDb / 2f

    /** The incoming RMS level in dBFS from Linphone's `Call.playVolume`. */
    fun rmsDbfs(playVolume: Float): Float = 2f * playVolume + RMS_FACTOR_DB

    /**
     * The level the guard works with: [rmsDbfs], or [Float.NaN] while nothing has gone
     * through the filter ([NO_AUDIO]: before the first audio, or a stream Linphone has
     * just made again) or it can't be read. Without a level Louder adds nothing.
     */
    fun levelDbfs(playVolume: Float): Float =
        if (playVolume.isNaN() || playVolume <= NO_AUDIO) Float.NaN else rmsDbfs(playVolume)

    /** The most boost a smoothed level of [rmsDbfs] leaves room for, in [STEP_DB] steps. */
    fun room(rmsDbfs: Float, limit: VoiceBoost): Float = roomUnder(rmsDbfs, CREST_DB, limit)

    /** The most boost the newest chunk's level ([newestChunkDbfs]) leaves room for. */
    fun chunkRoom(chunkDbfs: Float, limit: VoiceBoost): Float = roomUnder(chunkDbfs, CHUNK_CREST_DB, limit)

    private fun roomUnder(level: Float, crest: Float, limit: VoiceBoost): Float {
        val free = (CEILING_DBFS - crest - level).coerceIn(0f, limit.db.toFloat())
        return floor(free / STEP_DB) * STEP_DB
    }

    /**
     * The newest chunk's level, from the smoothed level now ([nowDbfs]) and at the
     * reading before ([beforeDbfs]). MSVolume moves its level [METER_COEF] of the way to
     * each chunk's, so with one chunk between the readings this undoes the smoothing and
     * sees a loud start a few readings sooner. With more chunks it overshoots on a rising
     * level (an earlier cut, never a later one); a falling level gives [nowDbfs].
     */
    fun newestChunkDbfs(nowDbfs: Float, beforeDbfs: Float): Float {
        if (beforeDbfs.isNaN() || nowDbfs.isNaN()) return nowDbfs
        val now = 10.0.pow(nowDbfs / 20.0)
        val before = 10.0.pow(beforeDbfs / 20.0)
        val chunk = (now - (1 - METER_COEF) * before) / METER_COEF
        return if (chunk <= now) nowDbfs else (20 * log10(chunk)).toFloat()
    }
}

/**
 * The boost Louder allows now ([boostDb], real dB), from the incoming levels it is
 * given ([LouderVoice]). Pure: the engine reads the level and sets Linphone's gain.
 */
internal class LouderGuard {
    var limit = VoiceBoost.OFF
        private set
    val on get() = limit != VoiceBoost.OFF

    /** On, or still fading out after Off: the engine keeps reading until the boost is 0. */
    val active get() = on || boostDb > 0f

    var boostDb = 0f
        private set

    /** How often the level cut the boost since Louder was turned on. */
    var cuts = 0
        private set

    /** How often a new output or audio stream took the boost away. */
    var reroutes = 0
        private set

    /** Louder was on at some point in this call. */
    var used = false
        private set

    /** The boost rises no sooner than this. */
    private var holdUntilMs = 0L
    private var raisedAtMs = 0L

    /** One [LouderVoice.STEP_DB] up at most this often: fast when turned on, slow after a cut. */
    private var riseEveryMs = LouderVoice.FADE_EVERY_MS

    /** The smoothed level at the reading before, for [LouderVoice.newestChunkDbfs]. */
    private var lastLevel = Float.NaN

    // For the end-of-call log: what the guard allowed, and the levels it read (1 dB bins, 0 to -100 dBFS).
    private var readings = 0
    private var fullReadings = 0
    private var boostSum = 0.0
    private val levelBins = IntArray(LEVEL_BINS)

    /**
     * Turns Louder on, up, down or off at [nowMs], with the incoming level then
     * ([Float.NaN] when there is none yet: nothing until there is). On or up, the boost
     * fades in from where it is; down or off, it fades out. Returns [boostDb].
     */
    fun turn(limit: VoiceBoost, rmsDbfs: Float, nowMs: Long): Float {
        val before = this.limit
        // The reading before is from an earlier time Louder was on: not one to compare with.
        if (!active) lastLevel = Float.NaN
        this.limit = limit
        if (on) used = true
        // A rocker step during a protective cut keeps that cut's hold and slow way back.
        if (on && (before == VoiceBoost.OFF || boostDb >= before.db)) {
            riseEveryMs = LouderVoice.FADE_EVERY_MS
            raisedAtMs = nowMs - LouderVoice.FADE_EVERY_MS
        }
        return adjust(rmsDbfs, nowMs, reading = false)
    }

    /** The incoming level at [nowMs] ([Float.NaN]: none, so no boost). Returns [boostDb]. */
    fun onLevel(rmsDbfs: Float, nowMs: Long): Float {
        if (!active) return boostDb
        return adjust(rmsDbfs, nowMs, reading = true)
    }

    /**
     * The audio moved to another output at [nowMs]: the boost goes at once (the switch
     * itself interrupts the sound) and fades in again once the new output has played for
     * [LouderVoice.ROUTE_SETTLE_MS]. Returns [boostDb].
     */
    fun rerouted(nowMs: Long): Float {
        if (!active) return boostDb
        if (on && boostDb > 0f) reroutes++
        boostDb = 0f
        settle(nowMs)
        return boostDb
    }

    private fun adjust(rmsDbfs: Float, nowMs: Long, reading: Boolean): Float {
        if (rmsDbfs.isNaN()) {
            // Nothing went through the filter yet, or Linphone made the stream again.
            if (boostDb > 0f) {
                if (on) reroutes++
                boostDb = 0f
                settle(nowMs)
            }
            lastLevel = Float.NaN
            return boostDb
        }
        val chunk = LouderVoice.newestChunkDbfs(rmsDbfs, lastLevel)
        lastLevel = rmsDbfs
        // The room the level leaves, whatever the limit: below the most Louder ever adds, the level holds the boost.
        val room = minOf(LouderVoice.room(rmsDbfs, VoiceBoost.HIGH), LouderVoice.chunkRoom(chunk, VoiceBoost.HIGH))
        val levelHolds = room < VoiceBoost.HIGH.db
        val wanted = minOf(room, limit.db.toFloat())
        when {
            room < boostDb -> {
                boostDb = room
                if (on) cuts++
                hold(nowMs)
            }
            // A protective hold blocks increases only. A steady voice right
            // at the ceiling must never block the user's down or off step.
            boostDb > wanted -> boostDb = maxOf(wanted, boostDb - LouderVoice.FADE_DOWN_DB)
            levelHolds && room == boostDb -> hold(nowMs)
            boostDb < wanted && nowMs >= holdUntilMs && nowMs - raisedAtMs >= riseEveryMs -> {
                boostDb = minOf(wanted, boostDb + LouderVoice.STEP_DB)
                raisedAtMs = nowMs
            }
        }
        if (reading && on) {
            readings++
            if (boostDb >= limit.db.toFloat()) fullReadings++
            boostSum += boostDb
            levelBins[-floor(rmsDbfs).toInt().coerceIn(-(LEVEL_BINS - 1), 0)]++
        }
        return boostDb
    }

    /** The level held the boost down: it comes back slowly, [LouderVoice.HOLD_MS] after the last time. */
    private fun hold(nowMs: Long) {
        holdUntilMs = maxOf(holdUntilMs, nowMs + LouderVoice.HOLD_MS)
        riseEveryMs = LouderVoice.RELEASE_EVERY_MS
    }

    /** A new output or stream: nothing until it has played a while, then a fade-in. */
    private fun settle(nowMs: Long) {
        holdUntilMs = maxOf(holdUntilMs, nowMs + LouderVoice.ROUTE_SETTLE_MS)
        riseEveryMs = LouderVoice.FADE_EVERY_MS
        lastLevel = Float.NaN
    }

    /**
     * For the end-of-call log, numbers only: how often the guard cut, how often a new
     * output took the boost away, how much of the time it allowed the full boost, the
     * average boost, and the incoming level's median and 90th percentile (to tune
     * [LouderVoice.CREST_DB] from real calls).
     */
    fun summary(): String {
        if (!used) return "unused"
        if (readings == 0) return "cuts=$cuts reroutes=$reroutes readings=0"
        val full = (100.0 * fullReadings / readings).toInt()
        val avg = String.format(Locale.ROOT, "%.1f", boostSum / readings)
        return "cuts=$cuts reroutes=$reroutes readings=$readings full=$full% avg=${avg}dB " +
            "level_p50=${level(0.5)}dBFS level_p90=${level(0.9)}dBFS"
    }

    /** The level (whole dBFS, rounded down) that a [share] of the readings were at or below. */
    private fun level(share: Double): Int {
        val rank = ceil(share * readings).toInt().coerceAtLeast(1)
        var seen = 0
        for (i in LEVEL_BINS - 1 downTo 0) {
            seen += levelBins[i]
            if (seen >= rank) return -i
        }
        return 0
    }

    /** Off at once, for the next call (or the end of this one). */
    fun reset() {
        limit = VoiceBoost.OFF
        used = false
        boostDb = 0f
        cuts = 0
        reroutes = 0
        holdUntilMs = 0L
        raisedAtMs = 0L
        riseEveryMs = LouderVoice.FADE_EVERY_MS
        lastLevel = Float.NaN
        readings = 0
        fullReadings = 0
        boostSum = 0.0
        levelBins.fill(0)
    }

    private companion object {
        const val LEVEL_BINS = 101
    }
}
