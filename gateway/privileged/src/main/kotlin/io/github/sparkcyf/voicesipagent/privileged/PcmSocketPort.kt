// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.DigitalPort
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import io.github.sparkcyf.voicesipagent.voice.PortDiagnostics
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

// Android NDK sys/socket.h. This per-send flag is absent from the public Java constants.
private const val MSG_DONTWAIT = 0x40

/**
 * App-side [MediaPort] over the SEQPACKET socket returned by openCallAudio(). It is a clock source:
 * every downlink frame from the modem ticks the listener, which keeps the bridge in the modem's
 * clock domain.
 */
class PcmSocketPort(
    private val pfd: ParcelFileDescriptor,
    override val format: PcmFormat,
    private val injected: () -> Long,
    private val onClosed: (String) -> Unit,
    private val timing: () -> PortDiagnostics? = { null },
    boost: Boolean = true,
) : DigitalPort, Closeable {
    private val fd = pfd.fileDescriptor
    private val scratch = format.silence()
    private val downlink = DownlinkGain(boost)
    // The listener drains this slot synchronously, on the reader thread.
    private var ready = false
    @Volatile private var active = false
    @Volatile private var socketDrops = 0L
    @Volatile private var listener: FrameClockListener? = null
    private val closed = AtomicBoolean()
    private val writeBuf = ByteArray(format.frameBytes)

    @Volatile var framesIn = 0L; private set
    @Volatile var framesOut = 0L; private set

    private val reader = Thread(::readLoop, "pcm-socket-rx").apply {
        priority = Thread.MAX_PRIORITY
        isDaemon = true
    }

    fun start() = reader.start()

    override val isClockSource: Boolean get() = true

    override fun setClockListener(listener: FrameClockListener?) {
        this.listener = listener
    }

    override fun capture(): ShortArray? {
        if (!ready) return null
        ready = false
        return scratch
    }

    override fun audioVerified() { active = true }
    override fun bridgeStopped() { active = false }
    override fun played() = if (closed.get()) -1L else injected()
    override fun diagnostics() = (runCatching { timing() }.getOrNull() ?: PortDiagnostics()).copy(
        gainPeak = downlink.peak, gainCuts = downlink.cuts, toPhoneDrop = socketDrops,
    )
    override fun readFrame(): ShortArray = capture() ?: format.silence()

    override fun writeFrame(frame: ShortArray) {
        if (closed.get()) return
        // Only the clock thread writes. A stalled injection track must never
        // hold up the opposite direction. A SEQPACKET send is all or nothing.
        format.encodeLe(frame, writeBuf)
        try {
            val n = Os.sendto(fd, writeBuf, 0, writeBuf.size, MSG_DONTWAIT, null, 0)
            check(n == writeBuf.size) { "short PCM packet write" }
            framesOut++
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAGAIN) {
                if (active) socketDrops++
            } else closeWith("write failed")
        } catch (_: Exception) {
            closeWith("write failed")
        }
    }

    private fun readLoop() {
        preferAudioPriority()
        // One extra byte detects oversized packets instead of silently truncating them.
        val buf = ByteArray(format.frameBytes + 1)
        var reason = "eof"
        try {
            while (!closed.get()) {
                val n = Os.read(fd, buf, 0, buf.size)
                if (n <= 0) break
                check(n == format.frameBytes) { "PCM packet size $n, expected ${format.frameBytes}" }
                framesIn++
                val target = listener ?: continue
                format.decodeLe(buf, out = scratch)
                downlink.apply(scratch)
                ready = true
                target.onFrame()
                ready = false
            }
        } catch (e: Exception) {
            reason = "read: ${e.message}"
        }
        closeWith(reason)
    }

    private fun closeWith(reason: String) {
        if (release()) onClosed(reason)
    }

    override fun close() {
        release()
    }

    private fun release(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        listener = null
        try { Os.shutdown(fd, OsConstants.SHUT_RDWR) } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
        return true
    }
}

// Some Android builds deny negative nice values. Keep the existing Java
// priority on those devices. Never abort a call over a scheduling hint.
internal fun preferAudioPriority() {
    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
}
