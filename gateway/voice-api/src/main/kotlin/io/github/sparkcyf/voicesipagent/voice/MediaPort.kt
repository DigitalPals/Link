// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.voice

/** Called once per 20 ms frame by a port that owns a real-time audio clock. */
fun interface FrameClockListener {
    fun onFrame()
}

/**
 * The audio side of a [CallLeg], in the port's fixed [format].
 *
 * A port is either a clock source (e.g. the cellular downlink tap, paced by the modem) or
 * clockless (e.g. RTP, which arrives with network jitter and is smoothed by a jitter buffer).
 * Bridges drive clockless ports from a clock source so the whole path stays in one clock domain.
 */
interface MediaPort {
    /** Both ports in a bridge must agree; the bridge does not resample. */
    val format: PcmFormat get() = PcmFormat.NARROWBAND

    /** True if this port ticks [FrameClockListener] at real-time cadence. */
    val isClockSource: Boolean

    /** Only meaningful when [isClockSource]; the listener runs on the port's capture thread. */
    fun setClockListener(listener: FrameClockListener?)

    /** Next frame received from this leg's remote party. Never blocks; returns silence when starved. */
    fun readFrame(): ShortArray

    /** Sends one frame towards this leg's remote party. Must not block for more than a frame. */
    fun writeFrame(frame: ShortArray)
}

/** One call only. A missing capture is different from a full silent frame.
 * Playback counts completed frames at the consumer, not writes to a FIFO. */
interface DigitalPort : MediaPort {
    /** Clock-thread capture is borrowed until the next tick. Sinks copy before returning. */
    fun capture(): ShortArray?
    fun bridgeStarted() {}
    fun audioVerified() {}
    fun bridgeStopped() {}
    fun played(): Long

    /** Privacy-safe numeric audio diagnostics (gaps, jitter, RTP/FIFO counters), or null when unavailable. */
    fun diagnostics(): PortDiagnostics? = null
}
