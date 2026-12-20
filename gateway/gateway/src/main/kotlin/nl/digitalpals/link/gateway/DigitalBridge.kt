package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.gateway.CallBridge
import io.github.sparkcyf.voicesipagent.gateway.GatewayConfig
import io.github.sparkcyf.voicesipagent.voice.*
import nl.digitalpals.link.gateway.contract.*

/** Serialized on the call bridge worker. Read no PCM here. Both consumers
 * must keep acknowledging complete frames, including digital silence. */
internal class Flow(private val start: Long) {
    private class Path {
        var count = 0L
        var last = 0L
        /** First monotonic time this consumer acknowledged a played frame, or null. */
        var firstAt: Long? = null
        /** How long frames kept flowing this way, for the wizard's test only. */
        var flowing = 0L
        private var checked = -1L
        fun sample(port: DigitalPort?, now: Long): Signal {
            val signal = read(port, now)
            if (signal == Signal.ready && checked >= 0) flowing += (now - checked).coerceIn(0, 1_000)
            checked = now
            return signal
        }
        private fun read(port: DigitalPort?, now: Long): Signal {
            val current = port?.played() ?: return Signal.unknown
            if (current < count) return Signal.unavailable
            if (current > count) {
                if (firstAt == null) firstAt = now
                last = now
                count = current
            }
            return if (count > 0 && now - last in 0 until 1_000) Signal.ready else Signal.unknown
        }
    }

    private val toSip = Path()
    private val toCell = Path()
    /** Sound toward Link and toward the other phone, in milliseconds. */
    val toLinkMs get() = toSip.flowing
    val toPhoneMs get() = toCell.flowing
    /** Monotonic time from [start] until each direction first acknowledged a played frame. */
    val firstToLinkMs: Long? get() = toSip.firstAt?.let { (it - start).coerceAtLeast(0L) }
    val firstToPhoneMs: Long? get() = toCell.firstAt?.let { (it - start).coerceAtLeast(0L) }
    /** Monotonic time when both directions first became [MediaState.verified], or null. */
    var verifiedAtMs: Long? = null
        private set
    var state = MediaState.verifying
        private set

    fun check(now: Long, cell: DigitalPort?, sip: DigitalPort?): MediaState {
        val audio = try { DigitalAudio(toSip.sample(sip, now), toCell.sample(cell, now)) }
            catch (_: Exception) { DigitalAudio(Signal.unavailable, Signal.unavailable) }
        val next = audio.verify(state, now - start)
        if (next == MediaState.verified && verifiedAtMs == null) verifiedAtMs = now
        state = next
        return state
    }
}

class DigitalPolicy(
    val ready: () -> Boolean,
    val elapsed: () -> Long,
    /** Monotonic awake clock (e.g. SystemClock.uptimeMillis); defaults to [elapsed] when sleep isn't tracked. */
    val awake: () -> Long = elapsed,
    /** Monotonic nanosecond clock for frame gaps/jitter (e.g. SystemClock.elapsedRealtimeNanos). */
    val elapsedNanos: () -> Long = System::nanoTime,
    /** Called once per completed call with its privacy-safe timing and audio gap/jitter summary. */
    val onCallFinished: (CallTiming) -> Unit = {},
    /** Sequence allocator for [CallTiming.seq]; defaults to the process store's counter. */
    internal val nextSeq: () -> Int = PixelCallDiagnostics::nextSequence,
    /** Dispatch only. The bridge never waits for the network. */
    val onMediaReady: (String) -> Unit = {},
) {
    /** The wizard's test: how a connected call went. Never its parties. Uses monotonic duration. */
    internal fun observe(outgoing: Boolean, flow: Flow?, connectedElapsedMs: Long?, nowElapsedMs: Long, ended: Boolean) =
        TestEvidence.call(outgoing, connectedElapsedMs != null, flow?.toLinkMs ?: 0, flow?.toPhoneMs ?: 0,
            connectedElapsedMs?.let { (nowElapsedMs - it).coerceAtLeast(0L) } ?: 0, ended)
}

/** [log] takes free-form lines with every number redacted, for logcat only: never the diagnostic log. */
fun digitalBridge(cell: CallEndpoint, sip: CallEndpoint, policy: DigitalPolicy, log: (String) -> Unit = {}) = CallBridge(
    cell, sip, { INCOMING_TARGET }, { it.target?.takeIf(::dialTarget) },
    GatewayConfig(answerTimeoutMs = 65_000), log = log, digital = policy,
)
