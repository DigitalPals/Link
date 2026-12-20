// Modified by DigitalPals for Link Gateway, 2026-12-16. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.pjsua2

import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.Party
import io.github.sparkcyf.voicesipagent.voice.PortDiagnostics
import org.pjsip.pjsua2.AudioMedia
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.CallSendDtmfParam
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnDtmfDigitParam
import org.pjsip.pjsua2.SipHeader
import org.pjsip.pjsua2.StreamStat
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjsip_inv_state
import org.pjsip.pjsua2.pjsua_call_media_status
import org.pjsip.pjsua2.pjsua_dtmf_method
import java.util.concurrent.ScheduledFuture
import nl.digitalpals.link.gateway.contract.CALLER_HEADER
import nl.digitalpals.link.gateway.contract.keypadTone

/**
 * One SIP call as a [CallLeg]. All pjsua objects are created, used and deleted on the pjsua thread;
 * the public leg methods just post there.
 */
internal class PjsipCall(
    private val owner: PjsipEndpoint,
    direction: LegDirection,
    remote: Party,
    target: String?,
    line: Int?,
    id: String,
) : AbstractCallLeg(id, "sip", direction, remote, target, line) {
    private val log get() = owner.log

    // pjsua thread only
    private var call: GwCall? = null
    private var conf: ConfPort? = null
    private var peer: AudioMedia? = null
    private val port = PjsipMediaPort()
    private var ringTimer: ScheduledFuture<*>? = null
    private var localCause: HangupCause? = null
    private var lastRxPackets = -1L
    private var lastRxChangeMs = 0L

    val pjId: Int get() = call?.id ?: -1

    /**
     * The INVITE's Call-ID, read once when attaching or dialing. Android creates outgoing IDs with
     * `UUID.randomUUID().toString()` (pjlib guid_android.c). Kept after the call ends; never logged.
     */
    @Volatile override var sipCallId: String? = null
        private set

    // ------------------------------------------------------------ setup

    fun startOutbound(target: String, caller: Party) {
        val acc = owner.account ?: return endNow(HangupCause.UNAVAILABLE, "no account")
        val c = GwCall(acc)
        val prm = CallOpParam(true)
        // CellularEndpoint already applied Android presentation restrictions.
        prm.txOption.headers.add(SipHeader().apply {
            hName = CALLER_HEADER
            hValue = caller.number ?: "unavailable"
        })
        try {
            c.makeCall(owner.uriFor(target), prm)
        } catch (e: Exception) {
            log.warn("SIP call setup failed")
            c.delete()
            return endNow(HangupCause.NETWORK_ERROR, "makeCall failed")
        } finally {
            prm.delete()
        }
        call = c
        owner.calls[c.id] = this
        // makeCall created the dialog, so its Call-ID exists now: a suspected spam label names the call by it.
        sipCallId = dialogId(c)
        log.info("dialing SIP call")
        transition(LegState.PROCEEDING)
        ringTimer = PjsuaLib.schedule(owner.config.ringTimeoutMs) {
            if (state < LegState.CONNECTED) {
                log.info("SIP call ring timeout")
                doHangup(HangupCause.NO_ANSWER)
            }
        }
    }

    private fun dialogId(c: GwCall): String? = try {
        val info = c.info
        try { info.callIdString } finally { info.delete() }
    } catch (_: Exception) { null }

    /** Takes over an INVITE that pjsua has already parsed. */
    fun attachInbound(c: GwCall) {
        call = c
        sipCallId = dialogId(c)
        owner.calls[c.id] = this
        transition(LegState.PROCEEDING)
    }

    // ------------------------------------------------------------ CallLeg

    override fun ring() = PjsuaLib.post {
        val c = call ?: return@post
        if (direction != LegDirection.INBOUND || state >= LegState.CONNECTED) return@post
        answerWith(c, 180)
        transition(LegState.RINGING)
    }

    override fun answer() = PjsuaLib.post {
        val c = call ?: return@post
        if (direction != LegDirection.INBOUND || state >= LegState.CONNECTED) return@post
        if (owner.registered()) answerWith(c, 200) else doHangup(HangupCause.UNAVAILABLE)
    }

    override fun hangup(cause: HangupCause) = PjsuaLib.post { doHangup(cause) }

    override fun sendDtmf(digit: Char, durationMs: Int) = PjsuaLib.post {
        val c = call ?: return@post
        if (state != LegState.CONNECTED) return@post
        val p = CallSendDtmfParam()
        p.method = pjsua_dtmf_method.PJSUA_DTMF_METHOD_RFC2833
        p.digits = digit.toString()
        p.duration = durationMs.toLong()
        try {
            c.sendDtmf(p)
        } catch (e: Exception) {
            log.warn("SIP tone failed")
        } finally {
            p.delete()
        }
    }

    // ------------------------------------------------------------ internals (pjsua thread)

    private fun answerWith(c: GwCall, code: Int) {
        val prm = CallOpParam()
        prm.statusCode = code
        try {
            c.answer(prm)
        } catch (e: Exception) {
            log.warn("SIP answer failed")
            doHangup(HangupCause.NETWORK_ERROR)
        } finally {
            prm.delete()
        }
    }

    fun doHangup(cause: HangupCause) {
        val c = call
        if (c == null) {
            endNow(cause, null)
            return
        }
        if (localCause == null) localCause = cause
        val prm = CallOpParam()
        // Only used for an unanswered inbound INVITE; otherwise pjsua sends CANCEL or BYE.
        if (direction == LegDirection.INBOUND && state < LegState.CONNECTED) prm.statusCode = SipCauses.forCause(cause)
        try {
            c.hangup(prm)
        } catch (e: Exception) {
            // Already disconnected or never sent: finish locally.
            finish(cause)
        } finally {
            prm.delete()
        }
    }

    private fun endNow(cause: HangupCause, why: String?) {
        if (why != null) log.info("SIP call: $why")
        transition(LegState.ENDED, cause)
    }

    internal fun onState(c: GwCall) {
        val info = try { c.info } catch (e: Exception) { return }
        val st = info.state
        val code = info.lastStatusCode
        when (st) {
            pjsip_inv_state.PJSIP_INV_STATE_EARLY ->
                if (direction == LegDirection.OUTBOUND && (code == 180 || code == 183)) transition(LegState.RINGING)
            pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED -> {
                ringTimer?.cancel(false)
                lastRxChangeMs = android.os.SystemClock.elapsedRealtime()
                if (transition(LegState.CONNECTED)) log.info("SIP call connected")
                if (peer != null) publishMedia(port)
            }
            pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED -> {
                // The stream may already be gone; the periodic check logged the last counters.
                runCatching { c.getStreamStat(0) }.getOrNull()?.let { ss ->
                    try {
                        recordRtp(ss)
                        log.info("SIP call final rtp ${describe(ss)}")
                    } catch (_: Exception) {} finally { ss.delete() }
                }
                val cause = localCause ?: if (state == LegState.CONNECTED) HangupCause.NORMAL else SipCauses.toCause(code)
                log.info("SIP call ended: $cause")
                finish(cause)
            }
        }
        info.delete()
    }

    internal fun onMediaState(c: GwCall) {
        val info = try { c.info } catch (e: Exception) { return }
        var active = false
        val mi = info.media
        for (i in 0 until mi.size) {
            val m = mi[i]
            if (m.type != pjmedia_type.PJMEDIA_TYPE_AUDIO) continue
            if (m.status != pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE) continue
            try {
                val am = c.getAudioMedia(m.index.toInt())
                val cp = conf ?: ConfPort(port).also { it.register("gw-$id"); conf = it }
                am.startTransmit(cp)
                cp.startTransmit(am)
                peer?.takeIf { it !== am }?.delete()
                peer = am
                active = true
                log.info("SIP audio bridged")
            } catch (e: Exception) {
                log.warn("SIP media connection failed")
            }
            break
        }
        info.delete()
        if (active && state == LegState.CONNECTED) publishMedia(port)
        else if (!active && state == LegState.CONNECTED) doHangup(HangupCause.UNAVAILABLE)
    }

    internal fun onDtmf(digit: String) {
        digit.singleOrNull()?.takeIf { keypadTone(state == LegState.CONNECTED, it) }?.let { publishDtmf(it, CallLeg.DEFAULT_DTMF_MS) }
    }

    /** Dead-peer check for connected calls; called every few seconds on the pjsua thread. */
    internal fun checkRtp(now: Long) {
        val c = call ?: return
        if (state != LegState.CONNECTED || peer == null) return
        val rx = try {
            val ss = c.getStreamStat(0)
            try {
                recordRtp(ss)
                // Counters only: RTP/RTCP and jitter-buffer state plus the bridge FIFOs.
                log.info("SIP call rtp ${describe(ss)} ${port.stats()}")
                ss.rtcp.rxStat.pkt
            } finally {
                ss.delete()
            }
        } catch (_: Exception) {
            return
        }
        if (rx != lastRxPackets) {
            lastRxPackets = rx
            lastRxChangeMs = now
        } else if (now - lastRxChangeMs > owner.config.rtpTimeoutMs) {
            log.info("SIP call: no RTP for ${owner.config.rtpTimeoutMs / 1000}s, hanging up")
            doHangup(HangupCause.NETWORK_ERROR)
        }
    }

    internal fun failForWorkerLoss() = finish(HangupCause.NETWORK_ERROR)

    private fun finish(cause: HangupCause) {
        ringTimer?.cancel(false)
        val c = call
        call = null
        // Also used after a worker failure; avoid a JNI lookup merely to remove the leg.
        owner.calls.values.remove(this)
        // Defer deletes: we may be inside a callback of exactly these objects.
        val cp = conf
        val am = peer
        conf = null
        peer = null
        try {
            transition(LegState.ENDED, cause)
            log.info("SIP call media ${port.stats()}")
        } finally {
            PjsuaLib.post {
                try { am?.delete() } finally {
                    try { cp?.delete() } finally { c?.delete() }
                }
            }
        }
    }

    private fun recordRtp(ss: StreamStat) {
        val rtcp = ss.rtcp
        val rx = rtcp.rxStat
        val jb = ss.jbuf
        port.rtpStats = PortDiagnostics(
            rtpJitterMeanMs = (rx.jitterUsec.mean.toLong() / 1000L).coerceAtLeast(0L),
            rtpJitterMaxMs = (rx.jitterUsec.max.toLong() / 1000L).coerceAtLeast(0L),
            peerLoss = rtcp.txStat.loss.toLong().coerceAtLeast(0L),
            rtpLoss = rx.loss.toLong().coerceAtLeast(0L),
            jbufMaxMs = jb.maxDelayMsec.toLong().coerceAtLeast(0L),
            jbufEmpty = jb.empty.toLong().coerceAtLeast(0L),
            rttMs = (rtcp.rttUsec.mean.toLong() / 1000L).coerceAtLeast(0L),
        )
    }

    private fun describe(ss: StreamStat): String {
        val rtcp = ss.rtcp
        val rx = rtcp.rxStat
        val tx = rtcp.txStat
        val jb = ss.jbuf
        return "rx[pkt=${rx.pkt} loss=${rx.loss} discard=${rx.discard} dup=${rx.dup} reorder=${rx.reorder}" +
            " jitter=${rx.jitterUsec.mean / 1000}/${rx.jitterUsec.max / 1000}ms" +
            " ipdv=${rtcp.rxIpdvUsec.mean / 1000}/${rtcp.rxIpdvUsec.max / 1000}ms]" +
            " tx[pkt=${tx.pkt} peerLoss=${tx.loss}] rtt=${rtcp.rttUsec.mean / 1000}ms" +
            " jbuf[delay=${jb.avgDelayMsec}/${jb.maxDelayMsec}ms prefetch=${jb.prefetch} size=${jb.size}" +
            " lost=${jb.lost} discard=${jb.discard} empty=${jb.empty}]"
    }

    /** pjsua2 call object; forwards callbacks to the leg. */
    internal inner class GwCall(acc: PjsipEndpoint.GwAccount, callId: Int = -1) : Call(acc, callId) {
        override fun onCallState(prm: OnCallStateParam) = onState(this)
        override fun onCallMediaState(prm: OnCallMediaStateParam) = onMediaState(this)
        override fun onDtmfDigit(prm: OnDtmfDigitParam) {
            if (prm.method == pjsua_dtmf_method.PJSUA_DTMF_METHOD_RFC2833) onDtmf(prm.digit)
        }
    }
}
