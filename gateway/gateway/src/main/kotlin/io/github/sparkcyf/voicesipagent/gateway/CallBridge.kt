// Modified by DigitalPals for Link Gateway, 2026-12-20. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.gateway

import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.DigitalPort
import io.github.sparkcyf.voicesipagent.voice.GapSnapshot
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.redactNumber
import nl.digitalpals.link.gateway.CallTiming
import nl.digitalpals.link.gateway.DigitalPolicy
import nl.digitalpals.link.gateway.Flow
import nl.digitalpals.link.gateway.Unforwarded
import nl.digitalpals.link.gateway.contract.*
import nl.digitalpals.link.gateway.toCallEnd
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One inbound leg tied to the outbound leg we created for it. */
class BridgeSession internal constructor(
    val id: Int,
    /** Name of the endpoint the call came from (e.g. "cellular" -> SIP). */
    val origin: String,
    val inbound: CallLeg,
    internal val arrivedElapsedMs: Long = 0L,
    internal val arrivedAwakeMs: Long = 0L,
    internal val handledElapsedMs: Long = arrivedElapsedMs,
) {
    // Volatile: a suspected spam label reads it from another thread (CallBridge.sipCallId).
    @Volatile var outbound: CallLeg? = null
        internal set
    val startedAtMs: Long = System.currentTimeMillis()
    var connectedAtMs: Long? = null
        internal set
    var media: MediaBridge? = null
        internal set
    var endedAtMs: Long? = null
        internal set
    internal var answerTimer: ScheduledFuture<*>? = null
    internal var inboundAnswerRequested = false
    internal var flow: Flow? = null
    internal var mediaTimer: ScheduledFuture<*>? = null

    // Monotonic stage markers (Bridge worker thread only) for privacy-safe call diagnostics.
    internal var dialedElapsedMs: Long? = null
    internal var proceedingElapsedMs: Long? = null
    internal var ringingElapsedMs: Long? = null
    internal var audioFailed = false
    internal var answerRequestedElapsedMs: Long? = null
    internal var answerRequestedAwakeMs: Long? = null
    internal var connectedElapsedMs: Long? = null
    internal var cellMediaElapsedMs: Long? = null
    internal var sipMediaElapsedMs: Long? = null
    internal var mediaBridgedElapsedMs: Long? = null
    internal var lastCellPort: DigitalPort? = null
    internal var lastSipPort: DigitalPort? = null
    internal var lastBridgeDiagnostics: BridgeDiagnostics? = null

    override fun toString() =
        "session#$id[$origin ${inbound.kind}:${inbound.state} -> ${outbound?.kind}:${outbound?.state}]"
}

fun interface BridgeListener {
    fun onSessionChanged(session: BridgeSession)
}

/**
 * An inbound leg whose endpoint may offer its call again. The bridge tells it how far its offer got,
 * always before it hangs the leg up or dials: refused before dialing, with a fixed word; dialing, after
 * which the call is never offered again; and taken, once the other side rang or answered.
 */
interface OfferedLeg {
    fun refused(reason: Unforwarded)
    /**
     * The bridge is about to dial: true commits the call to the other side. False when the leg ended or
     * was released first (one atomic step with that): then the bridge dials nothing.
     */
    fun dialing(): Boolean
    fun taken()
}

/**
 * Bridges calls between two [CallEndpoint]s (e.g. cellular and SIP). The bridge only ever sees
 * the abstract leg interface, so either side can be swapped for another voice backend.
 *
 * Signalling rules (inbound leg A from endpoint X, outbound leg B on endpoint Y):
 *  - A arrives -> dial B; B proceeding/ringing -> A.ring(); B connected -> A.answer().
 *  - Media is cross-connected once both legs expose a port.
 *  - Either side ending ends the other; failures before answer propagate their cause.
 *  - DTMF from one leg is replayed on the other.
 *  - A's [CallLeg.line] is passed to B (e.g. SIM slot <-> X-VSA-SIMSLOT).
 */
class CallBridge(
    private val sideA: CallEndpoint,
    private val sideB: CallEndpoint,
    private val routeAtoB: RouteTarget,
    private val routeBtoA: RouteTarget,
    private val config: GatewayConfig,
    private val dialPolicyForA: DialPolicy = DialPolicy { null },
    private val log: (String) -> Unit = {},
    private val digital: DigitalPolicy? = null,
) {
    private val executor: ScheduledExecutorService =
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "call-bridge").apply { isDaemon = true } }.apply {
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
            continueExistingPeriodicTasksAfterShutdownPolicy = false
        }
    private val listeners = CopyOnWriteArrayList<BridgeListener>()
    private val stopping = AtomicBoolean(false)
    private var nextId = 1

    @Volatile var session: BridgeSession? = null
        private set

    private fun elapsedNow(): Long = digital?.elapsed?.invoke() ?: (System.nanoTime() / 1_000_000L)
    private fun awakeNow(): Long = digital?.awake?.invoke() ?: elapsedNow()

    fun start() {
        sideA.setIncomingCallHandler { leg -> postIncoming(leg) { arrivedMs, arrivedAwakeMs ->
            onInbound(leg, sideA, sideB, routeAtoB, arrivedMs, arrivedAwakeMs)
        } }
        sideB.setIncomingCallHandler { leg -> postIncoming(leg) { arrivedMs, arrivedAwakeMs ->
            onInbound(leg, sideB, sideA, routeBtoA, arrivedMs, arrivedAwakeMs)
        } }
    }

    fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        sideA.setIncomingCallHandler(null)
        sideB.setIncomingCallHandler(null)
        post {
            // A running task may still schedule timers. Shut down only after it and cleanup finish.
            try { session?.let { endSession(it, HangupCause.NORMAL) } }
            finally { executor.shutdown() }
        }
    }

    /**
     * The Call-ID of the INVITE this bridge sent for each inbound leg, noted when it is created
     * ([noteInvite]). Kept after the session ends, while the leg lives: Link keeps a refused call too.
     */
    private val invites: MutableMap<CallLeg, String> = Collections.synchronizedMap(WeakHashMap())

    /**
     * The Call-ID of the leg this bridge dialed for [inbound], once that INVITE exists: for a suspected
     * spam label (gateway contract README, "Suspected spam"). Also after the session ended (Link may
     * have refused it). Null for another call or before the dial. Any thread.
     */
    fun sipCallId(inbound: CallLeg): String? =
        invites[inbound] ?: session?.takeIf { it.inbound === inbound }?.outbound?.sipCallId

    /** [out]'s Call-ID exists once its INVITE does: remember it for [inbound]. Any thread. */
    private fun noteInvite(inbound: CallLeg, out: CallLeg) {
        val id = try { out.sipCallId } catch (_: RuntimeException) { null } ?: return
        invites[inbound] = id
    }

    fun addListener(l: BridgeListener) = listeners.addIfAbsent(l)
    fun removeListener(l: BridgeListener) = listeners.remove(l)

    /** Blocks until every task posted so far has run (tests). */
    internal fun drain() {
        // A submit racing executor termination is cancelled instead of rejected.
        try { executor.submit {}.get() } catch (_: RejectedExecutionException) {} catch (_: CancellationException) {}
    }

    private fun post(block: () -> Unit): Boolean = try {
        executor.execute {
            try {
                block()
            } catch (t: Throwable) {
                log("bridge task failed")
                session?.let { endSession(it, HangupCause.INTERNAL_ERROR) }
            }
        }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun postIncoming(leg: CallLeg, block: (Long, Long) -> Unit) {
        // Capture monotonic elapsed first, then awake, synchronously on the endpoint callback
        // thread so dispatch queueing delay is included in ring stage timing.
        val arrivedMs = elapsedNow()
        val arrivedAwakeMs = awakeNow()
        // An endpoint may have captured this handler before stop removed it.
        if (stopping.get() || !post {
            if (stopping.get()) refuse(leg, Unforwarded.bridge_stopping) else block(arrivedMs, arrivedAwakeMs)
        }) refuse(leg, Unforwarded.bridge_stopping)
    }

    /** Hangs up a leg it never dialed for, after telling it why: its endpoint may offer the call again. */
    private fun refuse(leg: CallLeg, reason: Unforwarded, cause: HangupCause = HangupCause.UNAVAILABLE) {
        (leg as? OfferedLeg)?.refused(reason)
        leg.hangup(cause)
    }

    private fun onInbound(
        leg: CallLeg,
        from: CallEndpoint,
        to: CallEndpoint,
        route: RouteTarget,
        arrivedMs: Long,
        arrivedAwakeMs: Long,
    ) {
        val busy = session
        if (leg.state == LegState.ENDED || busy?.inbound === leg || busy?.outbound === leg) return
        if (busy != null) {
            // The last call has ended and only its teardown is still under way: a call from side A keeps
            // ringing, refused with a reason that passes, so its endpoint offers it again in a moment.
            if (busy.endedAtMs != null && from === sideA && leg is OfferedLeg) {
                log("refusing ${from.name} call before dialing: ${Unforwarded.bridge_busy.name}")
                refuse(leg, Unforwarded.bridge_busy)
                return
            }
            log("busy with $busy; ${config.busyPolicy} new ${from.name} call")
            if (config.busyPolicy == BusyPolicy.REJECT || from === sideB) leg.hangup(HangupCause.BUSY)
            return
        }
        if (digital != null && (!digital.ready() || leg.line != null || stopping.get())) {
            val reason = if (stopping.get()) Unforwarded.bridge_stopping else Unforwarded.bridge_not_ready
            log("refusing ${from.name} call before dialing: ${reason.name}")
            refuse(leg, reason)
            return
        }
        if (leg.state == LegState.ENDED) return
        val target = route.targetFor(leg)
        if (target.isNullOrEmpty()) {
            log("no route for ${from.name} call to ${redactNumber(leg.target)}")
            refuse(leg, Unforwarded.no_route, HangupCause.NOT_FOUND)
            return
        }
        if (to === sideA) {
            val veto = dialPolicyForA.check(target)
                ?: if (config.allowedDialPrefixes.isNotEmpty() && config.allowedDialPrefixes.none(target::startsWith)) HangupCause.FORBIDDEN else null
            if (veto != null) {
                log("refusing to dial ${redactNumber(target)} on ${to.name}: $veto")
                leg.hangup(veto)
                return
            }
        }
        val handledMs = elapsedNow()
        val s = BridgeSession(nextId++, from.name, leg, arrivedMs, arrivedAwakeMs, handledMs)
        log("$s: ${from.name} ${redactNumber(leg.remote.number)} -> ${to.name} ${redactNumber(target)}" +
            (leg.line?.let { " line $it" } ?: ""))
        // From here on the call is Link's to ring: never offered again, whatever happens next. Unless its
        // endpoint released it, or it ended, since the checks above: then nothing is dialed at all, and the
        // bridge never held it (a call side asking whether it is in a call is told no).
        if ((leg as? OfferedLeg)?.dialing() == false) {
            log("$s: ${from.name} call ended before dialing")
            return
        }
        session = s
        // The system phone app can cover the compatibility check as soon as dial() runs.
        digital?.observe(s.origin == sideB.name, null, null, handledMs, ended = false)
        leg.addListener(LegWatcher(s, inbound = true))
        val out = to.dial(target, leg.remote, leg.line)
        s.dialedElapsedMs = elapsedNow()
        s.outbound = out
        out.addListener(LegWatcher(s, inbound = false))
        // The INVITE may already exist; otherwise its first state change says so.
        noteInvite(leg, out)
        s.answerTimer = executor.schedule({
            if (session === s && s.connectedAtMs == null) {
                log("$s: answer timeout")
                endSession(s, HangupCause.NO_ANSWER)
            }
        }, config.answerTimeoutMs, TimeUnit.MILLISECONDS)
        // The outbound leg may have finished synchronously (e.g. placement refused).
        reevaluate(s)
        notifyChanged(s)
    }

    private inner class LegWatcher(val s: BridgeSession, val inbound: Boolean) : CallLeg.Listener {
        override fun onStateChanged(leg: CallLeg, state: LegState) {
            val at = elapsedNow()
            // At once, not on the bridge's thread: the session may end before that runs.
            if (!inbound) noteInvite(s.inbound, leg)
            post {
                noteLegState(s, inbound, state, at)
                reevaluate(s)
                notifyChanged(s)
            }
        }
        override fun onMediaChanged(leg: CallLeg, media: MediaPort?) {
            val at = elapsedNow()
            post {
                noteLegMedia(s, inbound, media, at)
                reevaluate(s)
            }
        }
        override fun onDtmf(leg: CallLeg, digit: Char, durationMs: Int) {
            if (!keypadTone(leg.state == LegState.CONNECTED, digit)) return
            post {
                if (session !== s || s.endedAtMs != null || leg.state != LegState.CONNECTED || s.connectedAtMs == null) return@post
                val other = if (inbound) s.outbound else s.inbound
                if (other?.state == LegState.CONNECTED) other.sendDtmf(digit, durationMs)
            }
        }
    }

    private fun noteLegState(s: BridgeSession, inbound: Boolean, state: LegState, at: Long) {
        if (session !== s || s.endedAtMs != null || inbound) return
        if (state == LegState.PROCEEDING && s.proceedingElapsedMs == null) s.proceedingElapsedMs = at
        if (state == LegState.RINGING && s.ringingElapsedMs == null) s.ringingElapsedMs = at
        noteTaken(s, state)
    }

    /** A call from side A is taken once side B rang (180 or 183) or answered: it is that side's call now. */
    private fun noteTaken(s: BridgeSession, outbound: LegState?) {
        if (s.origin == sideA.name && (outbound == LegState.RINGING || outbound == LegState.CONNECTED)) {
            (s.inbound as? OfferedLeg)?.taken()
        }
    }

    private fun noteLegMedia(s: BridgeSession, inbound: Boolean, media: MediaPort?, at: Long) {
        if (session !== s || s.endedAtMs != null || media == null) return
        val isCell = (s.origin == sideA.name) == inbound
        if (isCell) {
            if (s.cellMediaElapsedMs == null) s.cellMediaElapsedMs = at
            (media as? DigitalPort)?.let { s.lastCellPort = it }
        } else {
            if (s.sipMediaElapsedMs == null) s.sipMediaElapsedMs = at
            (media as? DigitalPort)?.let { s.lastSipPort = it }
        }
    }

    /** Drives the session from the current leg states; idempotent. */
    private fun reevaluate(s: BridgeSession) {
        if (session !== s) return
        if (s.endedAtMs != null) {
            releaseWhenEnded(s)
            return
        }
        val a = s.inbound
        val b = s.outbound ?: return
        noteTaken(s, b.state)
        val now = elapsedNow()
        if (b.state >= LegState.PROCEEDING && b.state != LegState.ENDED && s.proceedingElapsedMs == null) {
            s.proceedingElapsedMs = now
        }
        if (b.state == LegState.RINGING && s.ringingElapsedMs == null) {
            s.ringingElapsedMs = now
        }

        if (a.state == LegState.ENDED || b.state == LegState.ENDED) {
            val cause = if (a.state == LegState.ENDED) {
                if (s.connectedAtMs == null) HangupCause.CANCELLED else HangupCause.NORMAL
            } else {
                if (s.connectedAtMs == null) b.endCause ?: HangupCause.UNAVAILABLE else HangupCause.NORMAL
            }
            endSession(s, cause)
            return
        }
        if ((b.state == LegState.PROCEEDING || b.state == LegState.RINGING) && a.state == LegState.PROCEEDING) {
            if (s.origin == sideB.name && s.ringingElapsedMs == null) s.ringingElapsedMs = now
            a.ring()
        }
        if (b.state == LegState.CONNECTED && a.state < LegState.CONNECTED && !s.inboundAnswerRequested) {
            // Answer is asynchronous: media callbacks can arrive before acceptance is confirmed.
            if (digital != null && (!digital.ready() || stopping.get() ||
                    a.state == LegState.ENDED || b.state != LegState.CONNECTED)) {
                endSession(s, HangupCause.UNAVAILABLE)
                return
            }
            s.inboundAnswerRequested = true
            s.answerRequestedAwakeMs = awakeNow()
            s.answerRequestedElapsedMs = elapsedNow()
            a.answer()
        }
        if (a.state == LegState.CONNECTED && b.state == LegState.CONNECTED) {
            if (s.connectedAtMs == null) {
                val connElapsed = elapsedNow()
                s.connectedAtMs = System.currentTimeMillis()
                s.connectedElapsedMs = connElapsed
                if (s.answerRequestedElapsedMs == null) {
                    s.answerRequestedAwakeMs = awakeNow()
                    s.answerRequestedElapsedMs = connElapsed
                }
                s.answerTimer?.cancel(false)
                log("$s: both legs connected")
                if (digital != null) {
                    s.flow = Flow(connElapsed)
                    s.mediaTimer = executor.scheduleAtFixedRate({ verify(s) }, 100, 100, TimeUnit.MILLISECONDS)
                } else s.mediaTimer = executor.schedule({
                    if (session === s && s.media == null) {
                        log("$s: media did not come up")
                        endSession(s, HangupCause.INTERNAL_ERROR)
                    }
                }, config.mediaSetupTimeoutMs, TimeUnit.MILLISECONDS)
            }
            val ma = a.media
            val mb = b.media
            val cellMedia = if (s.origin == sideA.name) ma else mb
            val sipMedia = if (s.origin == sideB.name) ma else mb
            if (cellMedia != null) {
                if (s.cellMediaElapsedMs == null) s.cellMediaElapsedMs = elapsedNow()
                (cellMedia as? DigitalPort)?.let { s.lastCellPort = it }
            }
            if (sipMedia != null) {
                if (s.sipMediaElapsedMs == null) s.sipMediaElapsedMs = elapsedNow()
                (sipMedia as? DigitalPort)?.let { s.lastSipPort = it }
            }
            if (s.media == null && ma != null && mb != null) {
                if (ma.format != mb.format || (digital != null && (ma !is DigitalPort || mb !is DigitalPort ||
                        ma.format != DigitalAudio.format || ma.isClockSource != (s.origin == sideA.name) ||
                        ma.isClockSource == mb.isClockSource))) {
                    s.audioFailed = true
                    log("$s: incompatible media formats ${ma.format} / ${mb.format}")
                    endSession(s, HangupCause.INTERNAL_ERROR)
                    return
                }
                val nanos = digital?.elapsedNanos ?: System::nanoTime
                s.media = MediaBridge(ma, mb, nanos).also { it.start() }
                if (s.mediaBridgedElapsedMs == null) s.mediaBridgedElapsedMs = elapsedNow()
                if (digital == null) s.mediaTimer?.cancel(false)
                log("$s: media bridged")
            } else if (s.media != null && (ma == null || mb == null)) {
                if (digital != null) return endSession(s, HangupCause.UNAVAILABLE)
                s.lastBridgeDiagnostics = s.media?.diagnostics()
                s.media?.stop()
                s.media = null
            }
        }
    }

    internal fun verify(s: BridgeSession) {
        if (session !== s || s.endedAtMs != null || digital == null) return
        val cell = if (s.origin == sideA.name) s.inbound else s.outbound
        val sip = if (s.origin == sideB.name) s.inbound else s.outbound
        val now = digital.elapsed()
        val wasVerified = s.flow?.verifiedAtMs != null
        if (s.media?.failed == true || s.flow?.check(now,
                cell?.media as? DigitalPort, sip?.media as? DigitalPort) == MediaState.failed) {
            s.audioFailed = true
            endSession(s, HangupCause.UNAVAILABLE)
        } else {
            if (!wasVerified && s.flow?.verifiedAtMs != null) {
                s.lastSipPort?.audioVerified()
                s.lastCellPort?.audioVerified()
                val notify = digital.onMediaReady
                runCatching { sip?.sipCallId?.let(notify) }
            }
            digital.observe(s.origin == sideB.name, s.flow, s.connectedElapsedMs, now, ended = false)
        }
    }

    private fun endSession(s: BridgeSession, cause: HangupCause) {
        if (session !== s || s.endedAtMs != null) return
        val endAwake = awakeNow()
        val endElapsed = elapsedNow()
        s.endedAtMs = System.currentTimeMillis()
        s.answerTimer?.cancel(false)
        s.mediaTimer?.cancel(false)
        s.media?.let {
            it.stop()
            s.lastBridgeDiagnostics = it.diagnostics()
        }
        s.media = null
        val policy = digital
        val flow = s.flow
        val cellPort = (if (s.origin == sideA.name) s.inbound.media else s.outbound?.media) as? DigitalPort ?: s.lastCellPort
        val sipPort = (if (s.origin == sideB.name) s.inbound.media else s.outbound?.media) as? DigitalPort ?: s.lastSipPort
        policy?.observe(s.origin == sideB.name, flow, s.connectedElapsedMs, endElapsed, ended = true)
        if (s.inbound.state != LegState.ENDED) s.inbound.hangup(cause)
        s.outbound?.let { if (it.state != LegState.ENDED) it.hangup(if (cause == HangupCause.CANCELLED) HangupCause.CANCELLED else cause) }
        s.flow = null
        releaseWhenEnded(s)
        log("$s ended: $cause")
        notifyChanged(s)
        // Collect binder/port diagnostics only after both legs have been hung up so teardown never waits on the helper.
        if (policy != null) runCatching {
            policy.onCallFinished(buildTiming(s, flow, cellPort, sipPort, cause, endElapsed, endAwake, policy))
        }
    }

    private fun buildTiming(
        s: BridgeSession,
        flow: Flow?,
        cellPort: DigitalPort?,
        sipPort: DigitalPort?,
        cause: HangupCause,
        endElapsed: Long,
        endAwake: Long,
        policy: DigitalPolicy,
    ): CallTiming {
        val durationMs = (endElapsed - s.arrivedElapsedMs).coerceAtLeast(0L)
        val awakeTotal = (endAwake - s.arrivedAwakeMs).coerceIn(0L, durationMs)
        val asleepMs = (durationMs - awakeTotal).coerceAtLeast(0L)

        val ringEndElapsed = s.answerRequestedElapsedMs ?: endElapsed
        val ringEndAwake = s.answerRequestedAwakeMs ?: endAwake
        val ringElapsed = (ringEndElapsed - s.arrivedElapsedMs).coerceIn(0L, durationMs)
        val ringAwake = (ringEndAwake - s.arrivedAwakeMs).coerceIn(0L, ringElapsed)
        val ringAsleepMs = (ringElapsed - ringAwake).coerceIn(0L, asleepMs)

        fun delta(from: Long?, to: Long?): Long? {
            if (from == null || to == null) return null
            return (to - from).coerceAtLeast(0L)
        }

        val cellDiag = runCatching { cellPort?.diagnostics() }.getOrNull()
        val sipDiag = runCatching { sipPort?.diagnostics() }.getOrNull()
        val bridgeDiag = s.lastBridgeDiagnostics
        val hadMedia = s.mediaBridgedElapsedMs != null || bridgeDiag != null || cellDiag != null || sipDiag != null

        val verifiedAt = flow?.verifiedAtMs
        return CallTiming(
            seq = policy.nextSeq(),
            direction = if (s.origin == sideB.name) CallDirection.outbound else CallDirection.inbound,
            end = cause.toCallEnd(),
            fault = when {
                s.audioFailed || s.inbound.audioFailed || s.outbound?.audioFailed == true -> "audio"
                cause == HangupCause.NETWORK_ERROR || s.inbound.endCause == HangupCause.NETWORK_ERROR ||
                    s.outbound?.endCause == HangupCause.NETWORK_ERROR -> "network"
                else -> null
            },
            endedElapsedMs = endElapsed,
            durationMs = durationMs,
            asleepMs = asleepMs,
            dispatchMs = delta(s.arrivedElapsedMs, s.handledElapsedMs),
            dialMs = delta(s.arrivedElapsedMs, s.dialedElapsedMs),
            proceedingMs = delta(s.arrivedElapsedMs, s.proceedingElapsedMs),
            ringMs = delta(s.arrivedElapsedMs, s.ringingElapsedMs),
            ringAsleepMs = ringAsleepMs,
            answerReqMs = delta(s.arrivedElapsedMs, s.answerRequestedElapsedMs),
            activeMs = delta(s.answerRequestedElapsedMs, s.connectedElapsedMs),
            cellMediaMs = delta(s.connectedElapsedMs, s.cellMediaElapsedMs),
            sipMediaMs = delta(s.connectedElapsedMs, s.sipMediaElapsedMs),
            mediaMs = delta(s.connectedElapsedMs, s.mediaBridgedElapsedMs),
            firstToLinkMs = flow?.firstToLinkMs,
            firstToPhoneMs = flow?.firstToPhoneMs,
            connectToTwoWayMs = delta(s.connectedElapsedMs, verifiedAt),
            twoWayMs = delta(s.answerRequestedElapsedMs, verifiedAt),
            hadMedia = hadMedia,
            tapDown = cellDiag?.tapDown ?: GapSnapshot(),
            tapUp = cellDiag?.tapUp ?: GapSnapshot(),
            tapWrite = cellDiag?.tapWrite ?: GapSnapshot(),
            bridge = bridgeDiag ?: BridgeDiagnostics(),
            rtp = sipDiag?.copy(
                gainCuts = cellDiag?.gainCuts ?: 0,
                gainPeak = cellDiag?.gainPeak ?: 0,
                toPhoneDrop = sipDiag.toPhoneDrop + (cellDiag?.toPhoneDrop ?: 0),
            ),
        )
    }

    private fun releaseWhenEnded(s: BridgeSession) {
        // Telecom and PJSUA acknowledge hangup asynchronously. Late callbacks
        // cannot release the successor's reservation.
        if (digital != null && !stopping.get() &&
            (s.inbound.state != LegState.ENDED || s.outbound?.let { it.state != LegState.ENDED } == true)) return
        if (session === s) session = null
    }

    private fun notifyChanged(s: BridgeSession) = listeners.forEach { it.onSessionChanged(s) }
}
