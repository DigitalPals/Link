package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.gateway.BridgeDiagnostics
import io.github.sparkcyf.voicesipagent.voice.GapSnapshot
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.PortDiagnostics
import java.util.ArrayDeque
import nl.digitalpals.link.gateway.contract.*

/** Maps a bridge hangup cause to the fixed wire word in [CallReport]. */
internal fun HangupCause.toCallEnd(): CallEnd = when (this) {
    HangupCause.NORMAL -> CallEnd.normal
    HangupCause.BUSY -> CallEnd.busy
    HangupCause.REJECTED -> CallEnd.rejected
    HangupCause.NO_ANSWER -> CallEnd.no_answer
    HangupCause.CANCELLED -> CallEnd.cancelled
    HangupCause.FORBIDDEN -> CallEnd.forbidden
    HangupCause.NOT_FOUND -> CallEnd.not_found
    HangupCause.UNAVAILABLE -> CallEnd.unavailable
    HangupCause.NETWORK_ERROR -> CallEnd.network
    HangupCause.INTERNAL_ERROR -> CallEnd.internal
}

/**
 * Privacy-safe timing and audio quality record of one completed call on the Pixel.
 *
 * Every duration is computed strictly from the Pixel's monotonic clocks (`elapsedRealtime`
 * including deep sleep, and `uptimeMillis` awake only) so wall-clock adjustments or cross-host
 * clock differences with Link cannot distort stage durations. Memory only: never persisted,
 * and never contains phone numbers, caller names, SIP accounts, addresses, tokens or audio.
 */
data class CallTiming(
    val seq: Int,
    val direction: CallDirection,
    val end: CallEnd,
    /** Monotonic elapsedRealtime (ms) when the call ended; used to compute agoMs at report time. */
    val endedElapsedMs: Long,
    val durationMs: Long,
    val asleepMs: Long,
    /** Queue delay between inbound leg callback and CallBridge worker processing. */
    val dispatchMs: Long? = null,
    /** Arrival -> outbound dial() requested. */
    val dialMs: Long? = null,
    /** Arrival -> outbound leg entered PROCEEDING. */
    val proceedingMs: Long? = null,
    /** Inbound: arrival -> SIP 180 received. Outbound: arrival -> cellular proceeding / SIP 180 sent. */
    val ringMs: Long? = null,
    /** Deep sleep elapsed during ringing (arrival -> answer requested, or arrival -> end if unanswered). */
    val ringAsleepMs: Long? = null,
    /** Arrival -> answer requested on the inbound leg. */
    val answerReqMs: Long? = null,
    /** Answer requested -> both legs reached CONNECTED. */
    val activeMs: Long? = null,
    /** Both legs CONNECTED -> cellular audio port published. */
    val cellMediaMs: Long? = null,
    /** Both legs CONNECTED -> SIP audio port published. */
    val sipMediaMs: Long? = null,
    /** Both legs CONNECTED -> MediaBridge started. */
    val mediaMs: Long? = null,
    /** Both legs CONNECTED -> first frame acknowledged played toward Link (SIP). */
    val firstToLinkMs: Long? = null,
    /** Both legs CONNECTED -> first frame acknowledged played toward mobile (cellular). */
    val firstToPhoneMs: Long? = null,
    /** Both legs CONNECTED -> two-way audio verified (both paths moving). */
    val connectToTwoWayMs: Long? = null,
    /** Answer requested -> two-way audio verified (headline time to two-way audio). */
    val twoWayMs: Long? = null,
    /** True when media opened (or audio stats were sampled) during this call. */
    val hadMedia: Boolean = false,
    val tapDown: GapSnapshot = GapSnapshot(),
    val tapUp: GapSnapshot = GapSnapshot(),
    val tapWrite: GapSnapshot = GapSnapshot(),
    val bridge: BridgeDiagnostics = BridgeDiagnostics(),
    val rtp: PortDiagnostics? = null,
    val fault: String? = null,
) {
    /**
     * Fixed `key=value` logcat line for tag `LinkCall` and `root-probe.sh call`.
     * Never carries numbers, caller names, accounts, addresses, tokens or raw error text.
     */
    fun toLogLine(): String = buildString {
        append("call seq=").append(seq)
        append(" dir=").append(if (direction == CallDirection.inbound) "in" else "out")
        append(" end=").append(end.name)
        append(" durMs=").append(durationMs)
        append(" asleepMs=").append(asleepMs)
        fault?.let { append(" fault=").append(it) }
        dispatchMs?.let { append(" dispatchMs=").append(it) }
        dialMs?.let { append(" dialMs=").append(it) }
        proceedingMs?.let { append(" procMs=").append(it) }
        ringMs?.let { append(" ringMs=").append(it) }
        ringAsleepMs?.let { append(" ringAsleepMs=").append(it) }
        answerReqMs?.let { append(" ansMs=").append(it) }
        activeMs?.let { append(" actMs=").append(it) }
        cellMediaMs?.let { append(" cellMediaMs=").append(it) }
        sipMediaMs?.let { append(" sipMediaMs=").append(it) }
        mediaMs?.let { append(" medMs=").append(it) }
        firstToLinkMs?.let { append(" toLinkMs=").append(it) }
        firstToPhoneMs?.let { append(" toPhoneMs=").append(it) }
        connectToTwoWayMs?.let { append(" connTwoWayMs=").append(it) }
        twoWayMs?.let { append(" twoWayMs=").append(it) }
        if (hadMedia) {
            append(" tapDownMaxMs=").append(tapDown.maxMs)
            append(" tapDownOver40=").append(tapDown.over40)
            append(" tapDownOver100=").append(tapDown.over100)
            append(" tapDownJitterMs=").append(tapDown.jitterMs)
            append(" tapUpMaxMs=").append(tapUp.maxMs)
            append(" tapUpOver40=").append(tapUp.over40)
            append(" tapUpOver100=").append(tapUp.over100)
            append(" tapUpJitterMs=").append(tapUp.jitterMs)
            append(" tapWriteMaxMs=").append(tapWrite.maxMs)
            append(" tapWriteOver40=").append(tapWrite.over40)
            append(" bridgeMaxMs=").append(bridge.pump.maxMs)
            append(" bridgeOver40=").append(bridge.pump.over40)
            append(" bridgeOver100=").append(bridge.pump.over100)
            append(" bridgeJitterMs=").append(bridge.pump.jitterMs)
            append(" bridgeToPhoneMaxMs=").append(bridge.fromPeer.maxMs)
            append(" bridgeToPhoneOver40=").append(bridge.fromPeer.over40)
            append(" bridgeStarved=").append(bridge.fromPeerEmpty)
            rtp?.let { r ->
                append(" rtpJitterMs=").append(r.rtpJitterMeanMs)
                append(" rtpJitterMaxMs=").append(r.rtpJitterMaxMs)
                append(" rtpLoss=").append(r.rtpLoss)
                append(" jbufMaxMs=").append(r.jbufMaxMs)
                append(" jbufEmpty=").append(r.jbufEmpty)
                append(" rttMs=").append(r.rttMs)
                append(" fifoDrops=").append(r.fifoDrops)
                append(" fifoUnderruns=").append(r.fifoUnderruns)
            }
        }
        // Each direction's flow counters, whenever the SIP port reported any, whatever Link accepts.
        rtp?.let { r ->
            append(" toLinkUnder=").append(r.toLinkUnder)
            append(" toPhoneUnder=").append(r.toPhoneUnder)
            append(" toLinkDrop=").append(r.toLinkDrop)
            append(" toPhoneDrop=").append(r.toPhoneDrop)
            append(" toLinkMaxDepth=").append(r.toLinkMaxDepth)
            append(" toPhoneMaxDepth=").append(r.toPhoneMaxDepth)
            append(" toLinkFirstGapMs=").append(r.toLinkFirstGapMs)
            append(" toPhoneFirstGapMs=").append(r.toPhoneFirstGapMs)
            append(" peerLoss=").append(r.peerLoss)
            append(" gainCuts=").append(r.gainCuts)
            append(" gainPeak=").append(r.gainPeak)
            append(" pumpMaxMs=").append(r.pumpMaxMs)
        }
    }

    /**
     * Converts to the compact wire [CallReport] at [nowElapsedMs] (monotonic). Returns null when
     * the call is older than [MAX_CALL_AGO_MS] or the monotonic clock moved backward. Carries
     * [CallReport.flow] whenever [rtp] is known; [PixelGateway] leaves it out for a Link that
     * doesn't accept it.
     */
    fun toWire(nowElapsedMs: Long): CallReport? {
        val ago = nowElapsedMs - endedElapsedMs
        if (ago !in 0..MAX_CALL_AGO_MS) return null
        val boundedSeq = ((seq - 1).coerceAtLeast(0) % MAX_CALL_SEQ) + 1
        val dur = durationMs.coerceIn(0L, MAX_CALL_MS)
        val sleep = asleepMs.coerceIn(0L, dur)
        fun stage(v: Long?, limit: Long = dur) = v?.coerceIn(0L, limit)
        fun audioMs(v: Long) = v.coerceIn(0L, MAX_AUDIO_MS)
        fun audioCount(v: Long) = v.coerceIn(0L, MAX_AUDIO_COUNT)
        val audio = if (hadMedia) CallAudioReport(
            dnMax = audioMs(tapDown.maxMs),
            dn40 = audioCount(tapDown.over40),
            dnJit = audioMs(tapDown.jitterMs),
            upMax = audioMs(tapUp.maxMs),
            up40 = audioCount(tapUp.over40),
            upJit = audioMs(tapUp.jitterMs),
            wrMax = audioMs(tapWrite.maxMs),
            wr40 = audioCount(tapWrite.over40),
            brMax = audioMs(bridge.pump.maxMs),
            br40 = audioCount(bridge.pump.over40),
            brJit = audioMs(bridge.pump.jitterMs),
            brStv = audioCount(bridge.fromPeerEmpty),
            rtpJit = audioMs(rtp?.rtpJitterMeanMs ?: 0L),
            rtpMax = audioMs(rtp?.rtpJitterMaxMs ?: 0L),
            rtpLoss = audioCount(rtp?.rtpLoss ?: 0L),
            jbMax = audioMs(rtp?.jbufMaxMs ?: 0L),
            jbEmpty = audioCount(rtp?.jbufEmpty ?: 0L),
            rtt = audioMs(rtp?.rttMs ?: 0L),
            fDrop = audioCount(rtp?.fifoDrops ?: 0L),
            fUnder = audioCount(rtp?.fifoUnderruns ?: 0L),
        ) else null
        val flow = rtp?.let { r ->
            CallFlowReport(
                lkUnder = audioCount(r.toLinkUnder),
                phUnder = audioCount(r.toPhoneUnder),
                lkDrop = audioCount(r.toLinkDrop),
                phDrop = audioCount(r.toPhoneDrop),
                lkDepth = audioCount(r.toLinkMaxDepth),
                phDepth = audioCount(r.toPhoneMaxDepth),
                lkGap = r.toLinkFirstGapMs.coerceIn(0L, dur),
                phGap = r.toPhoneFirstGapMs.coerceIn(0L, dur),
                peerLoss = audioCount(r.peerLoss),
                gainCuts = audioCount(r.gainCuts),
                gainPeak = r.gainPeak.coerceIn(0L, 32768L),
                pumpMax = audioMs(r.pumpMaxMs),
            )
        }
        return CallReport(
            seq = boundedSeq,
            dir = direction,
            end = end,
            agoMs = ago,
            durMs = dur,
            sleepMs = sleep,
            dialMs = stage(dialMs),
            ringMs = stage(ringMs),
            rSleepMs = stage(ringAsleepMs, sleep),
            ansMs = stage(answerReqMs),
            actMs = stage(activeMs),
            medMs = stage(mediaMs),
            twoWayMs = stage(twoWayMs),
            audio = audio,
            flow = flow,
            fault = fault,
        )
    }
}

/**
 * In-memory, bounded store of completed call diagnostics on the Pixel: keeps the last [MAX_HISTORY]
 * calls for local inspection and up to [MAX_PENDING] undelivered calls waiting for a Link report
 * that advertises `call` in `Link-Gateway-Accepts` (and `flow` for their flow counters). Never
 * persisted; cleared on unpairing.
 */
class CallDiagnosticsStore {
    private var nextSeq = 1
    private val history = ArrayDeque<CallTiming>()
    private val pending = ArrayDeque<CallTiming>()

    @Synchronized fun nextSequence(): Int {
        val id = nextSeq
        nextSeq = if (nextSeq >= MAX_CALL_SEQ) 1 else nextSeq + 1
        return id
    }

    @Synchronized fun record(timing: CallTiming) {
        history.addLast(timing)
        while (history.size > MAX_HISTORY) history.removeFirst()
        pending.addLast(timing)
        while (pending.size > MAX_PENDING) pending.removeFirst()
    }

    /** Oldest undelivered call still within [MAX_CALL_AGO_MS], dropping expired entries first. */
    @Synchronized fun peekForReport(nowElapsedMs: Long): CallReport? {
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val wire = head.toWire(nowElapsedMs)
            if (wire != null) return wire
            // Expired or invalid monotonic age: discard rather than blocking newer calls.
            pending.removeFirst()
        }
        return null
    }

    /** Removes the acknowledged call from the pending report queue after Link accepts the report. */
    @Synchronized fun acknowledge(seq: Int) {
        if (pending.firstOrNull()?.seq == seq) {
            pending.removeFirst()
        } else {
            pending.removeIf { it.seq == seq }
        }
    }

    @Synchronized fun snapshot(): List<CallTiming> = history.toList()

    @Synchronized fun clear() {
        history.clear()
        pending.clear()
    }

    companion object {
        const val MAX_HISTORY = 20
        const val MAX_PENDING = 8
    }
}

/** Process-wide in-memory call diagnostics for Link Gateway (never persisted). */
object PixelCallDiagnostics {
    const val LOG_TAG = "LinkCall"
    private val store = CallDiagnosticsStore()

    fun nextSequence(): Int = store.nextSequence()
    fun record(timing: CallTiming) = store.record(timing)
    fun peekForReport(nowElapsedMs: Long): CallReport? = store.peekForReport(nowElapsedMs)
    fun acknowledge(seq: Int) = store.acknowledge(seq)
    fun snapshot(): List<CallTiming> = store.snapshot()
    fun clear() = store.clear()
}
