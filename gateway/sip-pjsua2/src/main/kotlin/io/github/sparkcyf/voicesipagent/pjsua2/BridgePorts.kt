// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.pjsua2

import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.DigitalPort
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import io.github.sparkcyf.voicesipagent.voice.PlayoutBuffer
import io.github.sparkcyf.voicesipagent.voice.PortDiagnostics
import io.github.sparkcyf.voicesipagent.voice.VoiceFormat
import org.pjsip.pjsua2.AudioMediaPort
import org.pjsip.pjsua2.MediaFormatAudio
import org.pjsip.pjsua2.MediaFrame
import org.pjsip.pjsua2.pjmedia_frame_type

/** The gateway-facing side of a pjsip call: clockless, fed and drained by [ConfPort]. */
internal class PjsipMediaPort : DigitalPort {
    override val format = PcmFormat.WIDEBAND
    private val fromSip = PlayoutBuffer(towardLink = false)
    private val toSip = PlayoutBuffer(towardLink = true)
    private val playback = format.silence()

    private fun now() = System.nanoTime() / 1_000_000L

    override fun bridgeStarted() {
        fromSip.start()
        toSip.start()
    }

    override fun audioVerified() {
        val at = now()
        fromSip.verified(at)
        toSip.verified(at)
    }

    override fun bridgeStopped() {
        fromSip.stop()
        toSip.stop()
    }

    override val isClockSource = false
    override fun setClockListener(listener: FrameClockListener?) {}
    @Volatile var consumed = 0L
    @Volatile var rtpStats: PortDiagnostics? = null
    override fun played() = consumed
    override fun diagnostics(): PortDiagnostics {
        return (rtpStats ?: PortDiagnostics()).copy(
            fifoDrops = fromSip.drops + toSip.drops,
            fifoUnderruns = fromSip.underruns + toSip.underruns,
            toLinkUnder = toSip.activeUnder,
            toPhoneUnder = fromSip.activeUnder,
            toLinkDrop = toSip.activeDrops,
            toPhoneDrop = fromSip.activeDrops,
            toLinkMaxDepth = toSip.maxDepth,
            toPhoneMaxDepth = fromSip.maxDepth,
            toLinkFirstGapMs = toSip.firstGapMs,
            toPhoneFirstGapMs = fromSip.firstGapMs,
            pumpMaxMs = toSip.maxPullMs,
        )
    }

    override fun readFrame() = capture() ?: format.silence()
    override fun capture() = if (fromSip.pull(playback, now())) playback else null
    override fun writeFrame(frame: ShortArray) = toSip.push(frame, now())
    fun receive(frame: ShortArray) = fromSip.push(frame, now())
    fun render(out: ShortArray): Boolean = toSip.pull(out, now())

    fun stats() = "fromSipUnder=${fromSip.underruns} toSipUnder=${toSip.underruns}"
}

/**
 * A conference-bridge port that exchanges 16 kHz/20 ms PCM with [media]. Its callbacks run on pjmedia's
 * clock thread and only touch the FIFOs, never pjsua.
 */
internal class ConfPort(private val media: PjsipMediaPort) : AudioMediaPort() {
    private val format = media.format
    private val rx = ByteArray(format.frameBytes)
    private val incoming = format.silence()
    private val outgoing = format.silence()
    private val tx = ByteArray(format.frameBytes)
    private var priorityRequested = false

    /** Must run on the pjsua thread. */
    fun register(name: String) {
        val fmt = MediaFormatAudio()
        fmt.init(PJMEDIA_FORMAT_L16, format.sampleRate.toLong(), 1, VoiceFormat.FRAME_MS * 1000, 16, 0, 0)
        createPort(name, fmt)
        fmt.delete()
    }

    /** Conference wants audio to send towards the SIP peer. */
    override fun onFrameRequested(frame: MediaFrame) {
        if (!priorityRequested) {
            priorityRequested = true
            // The null device clocks this callback on its own mixer thread.
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        }
        val captured = media.render(outgoing)
        format.encodeLe(outgoing, tx)
        frame.buf.assignBytes(tx)
        frame.size = tx.size.toLong()
        frame.type = pjmedia_frame_type.PJMEDIA_FRAME_TYPE_AUDIO
        if (captured) media.consumed++
    }

    /** Audio from the SIP peer, already decoded and mixed by the conference bridge. */
    override fun onFrameReceived(frame: MediaFrame) {
        if (frame.type != pjmedia_frame_type.PJMEDIA_FRAME_TYPE_AUDIO) return
        if (frame.buf.copyBytes(rx) < format.frameBytes) return
        media.receive(format.decodeLe(rx, out = incoming))
    }

    companion object {
        /** PJMEDIA_FORMAT_L16 = PJMEDIA_FORMAT_PACK('L','1','6',' '). */
        private const val PJMEDIA_FORMAT_L16 = 0x2036314CL
    }
}
