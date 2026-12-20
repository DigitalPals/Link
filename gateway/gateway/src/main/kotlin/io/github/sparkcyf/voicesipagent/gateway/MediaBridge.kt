// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.gateway

import io.github.sparkcyf.voicesipagent.voice.DigitalPort
import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.FrameGapStats
import io.github.sparkcyf.voicesipagent.voice.GapSnapshot
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import io.github.sparkcyf.voicesipagent.voice.VoiceFormat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Privacy-safe frame cadence, gap (> 40 ms), jitter and starvation counters recorded by
 * [MediaBridge] in the app process, using a monotonic nanosecond clock.
 */
data class BridgeDiagnostics(
    /** Cadence of the clock-source pump() ticks in the app process. */
    val pump: GapSnapshot = GapSnapshot(),
    /** Gaps between frames actually transferred from the clock source (cellular) toward the peer (SIP). */
    val fromClock: GapSnapshot = GapSnapshot(),
    /** Gaps between frames actually transferred from the peer (SIP) toward the clock source (cellular). */
    val fromPeer: GapSnapshot = GapSnapshot(),
    val fromClockFrames: Long = 0,
    val fromPeerFrames: Long = 0,
    /** Clock ticks where the clock-source port had no frame ready. */
    val fromClockEmpty: Long = 0,
    /** Clock ticks where the peer (SIP) port had no frame ready (starvation toward mobile). */
    val fromPeerEmpty: Long = 0,
)

/**
 * Cross-connects two media ports. If either is a clock source (the cellular tap), its capture
 * cadence drives both directions so the path stays in a single clock domain; otherwise an
 * internal 20 ms ticker is used.
 */
class MediaBridge(
    private val a: MediaPort,
    private val b: MediaPort,
    private val elapsedNanos: () -> Long = System::nanoTime,
) {
    init {
        require(a.format == b.format) { "Media formats differ: ${a.format} / ${b.format}" }
    }
    private val master: MediaPort? = if (a.isClockSource) a else if (b.isClockSource) b else null
    private val clockPort: MediaPort = master ?: a
    private var ticker: ScheduledExecutorService? = null

    @Volatile var failed = false
        private set
    @Volatile private var stopped = false
    @Volatile var frames = 0L
        private set
    @Volatile var peakA = 0
        private set
    @Volatile var peakB = 0
        private set
    private var windowPeakA = 0
    private var windowPeakB = 0

    // Single-writer on the clock thread; readers sample volatile counters via diagnostics().
    private val pumpGap = FrameGapStats()
    private val fromClockGap = FrameGapStats()
    private val fromPeerGap = FrameGapStats()
    @Volatile private var fromClockFrames = 0L
    @Volatile private var fromPeerFrames = 0L
    @Volatile private var fromClockEmpty = 0L
    @Volatile private var fromPeerEmpty = 0L

    fun start() {
        (a as? DigitalPort)?.bridgeStarted()
        (b as? DigitalPort)?.bridgeStarted()
        val m = master
        if (m != null) {
            m.setClockListener(FrameClockListener { pump() })
        } else {
            ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "media-bridge").apply { isDaemon = true } }
                .also { it.scheduleAtFixedRate(::pump, 0, VoiceFormat.FRAME_MS.toLong(), TimeUnit.MILLISECONDS) }
        }
    }

    fun stop() {
        stopped = true
        (a as? DigitalPort)?.bridgeStopped()
        (b as? DigitalPort)?.bridgeStopped()
        master?.setClockListener(null)
        ticker?.shutdownNow()
        ticker = null
    }

    fun diagnostics() = BridgeDiagnostics(
        pump = pumpGap.snapshot(),
        fromClock = fromClockGap.snapshot(),
        fromPeer = fromPeerGap.snapshot(),
        fromClockFrames = fromClockFrames,
        fromPeerFrames = fromPeerFrames,
        fromClockEmpty = fromClockEmpty,
        fromPeerEmpty = fromPeerEmpty,
    )

    private fun pump() {
        try {
            if (failed || stopped) return
            val now = elapsedNanos()
            pumpGap.mark(now)
            if (a is DigitalPort && b is DigitalPort) {
                val aIsClock = a === clockPort
                recordTransfer(transfer(a, b), aIsClock, now)
                recordTransfer(transfer(b, a), !aIsClock, now)
                return
            }
            val fa = a.readFrame()
            val fb = b.readFrame()
            b.writeFrame(fa)
            a.writeFrame(fb)
            windowPeakA = maxOf(windowPeakA, VoiceFormat.peak(fa))
            windowPeakB = maxOf(windowPeakB, VoiceFormat.peak(fb))
            if (++frames % 50 == 0L) {
                peakA = windowPeakA; peakB = windowPeakB
                windowPeakA = 0; windowPeakB = 0
            }
        } catch (_: Throwable) {
            failed = true
        }
    }

    private fun recordTransfer(moved: Boolean, fromClock: Boolean, now: Long) {
        if (fromClock) {
            if (moved) {
                fromClockGap.mark(now)
                fromClockFrames++
            } else {
                fromClockEmpty++
            }
        } else {
            if (moved) {
                fromPeerGap.mark(now)
                fromPeerFrames++
            } else {
                fromPeerEmpty++
            }
        }
    }

    private fun transfer(source: DigitalPort, sink: DigitalPort): Boolean {
        val frame = source.capture() ?: return false
        check(frame.size == source.format.frameSamples)
        if (!stopped) sink.writeFrame(frame)
        return true
    }

    companion object {
        /** Echo test: whatever [port] captures is sent straight back to it. */
        fun loopback(port: MediaPort): MediaBridge = MediaBridge(port, LoopbackPort(port.format))
    }

    /** Clockless port that returns what was last written to it (one frame of delay). */
    private class LoopbackPort(override val format: PcmFormat) : MediaPort {
        @Volatile private var last = format.silence()
        override val isClockSource = false
        override fun setClockListener(listener: FrameClockListener?) {}
        override fun readFrame(): ShortArray = last
        override fun writeFrame(frame: ShortArray) { last = frame }
    }
}
