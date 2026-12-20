// Modified by DigitalPals for Link Gateway, 2026-12-16. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.media.AudioManager
import android.os.Handler
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telecom.VideoProfile
import io.github.sparkcyf.voicesipagent.gateway.OfferedLeg
import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.Party
import java.util.ArrayDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import nl.digitalpals.link.gateway.Unforwarded

/**
 * A Telecom call as a [io.github.sparkcyf.voicesipagent.voice.CallLeg]. Telecom methods run on the main thread.
 * Audio is opened through [CallAudioOpener] after the call goes ACTIVE (the interception API only
 * works in MODE_IN_CALL), and the microphone is muted so only injected audio reaches the far end.
 */
class CellularLeg internal constructor(
    id: String,
    direction: LegDirection,
    remote: Party,
    target: String?,
    line: Int?,
    private val endpoint: CellularEndpoint,
    private val main: Handler,
) : AbstractCallLeg(id, "cellular", direction, remote, target, line), OfferedLeg {
    @Volatile internal var call: Call? = null
        private set
    /** Inbound: why the bridge refused it before dialing Link, if it did. */
    @Volatile internal var refusal: Unforwarded? = null
        private set
    /**
     * Inbound: how far its offer got, decided once: open, then either dialing (the bridge committed to
     * dialing Link) or closed (the leg ended first). See [dialing].
     */
    private val offer = AtomicInteger(OFFER_OPEN)
    /** Inbound: the bridge dialed Link for it, so its call is never offered again. */
    internal val dialed: Boolean get() = offer.get() == OFFER_DIALING
    /** Inbound: Link's side rang or answered. */
    @Volatile internal var taken = false
        private set
    /** Inbound: released while still ringing, untouched, for the phone app (or another offer). */
    @Volatile internal var released = false
        private set
    /** Inbound: this leg rejected its ringing call (a decline from Link, or the line was busy). */
    @Volatile internal var rejected = false
        private set
    private val hangupRequested = AtomicReference<HangupCause?>()
    /** Inbound: the bridge asked us to answer, so an ACTIVE state is ours rather than the user's. */
    @Volatile private var answerRequested = false
    private val audio = AudioLease { endpoint.log("cell $id audio close failed: ${it.javaClass.simpleName}") }
    internal val stopping: Boolean get() = hangupRequested.get() != null || state == LegState.ENDED
    private var audioAttempt = 0
    private var callbackWakeCount = 0
    private var audioOpenInFlight = false
    private var modeWakeWhileInFlight = false
    private var inCallModeObserved = false
    private var pendingRetryTask: Runnable? = null
    private var audioModeWatch: AutoCloseable? = null
    private var audioModeWatchToken: Any? = null
    private val dtmfQueue = ArrayDeque<Pair<Char, Int>>()
    private var dtmfPlaying = false

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = onTelecomState(state)
    }

    internal fun bind(c: Call) {
        // A queued hangup must finish the unbound leg without disconnecting
        // this late call a second time or leaving a callback on it.
        if (stopping) { disconnectSafely(c); return }
        call = c
        c.registerCallback(callback, main)
        onTelecomState(c.telecomState)
    }

    internal fun onRemoved() {
        call?.let { runCatching { it.unregisterCallback(callback) } }
        if (state != LegState.ENDED) finish(causeFromTelecom())
    }

    /** Placement failed before Telecom ever reported the call. */
    internal fun failPlacement(cause: HangupCause) = main.post { finish(cause) }

    private fun onTelecomState(s: Int) {
        if (s == Call.STATE_DISCONNECTED) { finish(causeFromTelecom()); return }
        if (s == Call.STATE_ACTIVE && direction == LegDirection.INBOUND && !answerRequested && state < LegState.CONNECTED) {
            // Answered on the phone itself: leave the call to the user with a live microphone
            // and no tap; ending the leg cancels the SIP side without disconnecting Telecom.
            endpoint.log("cell $id answered on the phone; releasing it to the user")
            finish(HangupCause.CANCELLED)
            return
        }
        if (stopping) return
        when (s) {
            Call.STATE_NEW, Call.STATE_CONNECTING, Call.STATE_DIALING, Call.STATE_RINGING,
            Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_PULLING_CALL -> transition(LegState.PROCEEDING)
            Call.STATE_ACTIVE -> {
                if (transition(LegState.CONNECTED)) {
                    endpoint.log("cell $id active")
                    if (!endpoint.canTap(this)) return abortAudio("call no longer eligible")
                    try {
                        check(endpoint.acquireMute(this)) { "microphone mute state unavailable" }
                    } catch (e: Exception) {
                        return abortAudio("microphone mute failed: ${e.javaClass.simpleName}")
                    }
                    startAudioModeWatch()
                    openAudio(audio.begin(), wokenByCallback = false)
                }
            }
            Call.STATE_HOLDING -> if (state == LegState.CONNECTED) abortAudio("gateway call put on hold")
            Call.STATE_DISCONNECTING -> {
                hangupRequested.compareAndSet(null, HangupCause.NORMAL)
                stopMedia()
            }
        }
    }

    private fun openAudio(ticket: AudioLease.Ticket, wokenByCallback: Boolean) {
        if (!audio.isCurrent(ticket) || !endpoint.canTap(this)) {
            if (audio.isCurrent(ticket)) stopAudioModeWatch()
            return
        }
        cancelPendingRetry()
        audioOpenInFlight = true
        val opener = endpoint.audioOpener
        try {
            endpoint.audioExecutor.execute {
                if (!audio.isCurrent(ticket)) return@execute
                try {
                    val h = opener.open { reason -> main.post { onAudioLost(ticket, reason) } }
                    main.post {
                        if (audio.isCurrent(ticket)) audioOpenInFlight = false
                        if (state == LegState.CONNECTED && endpoint.canTap(this)) {
                            if (audio.install(ticket, h)) {
                                stopAudioModeWatch()
                                modeWakeWhileInFlight = false
                                endpoint.log("cell $id audio up")
                                publishMedia(h.port)
                            }
                        } else {
                            if (audio.isCurrent(ticket)) stopAudioModeWatch()
                            runCatching { h.close() }.onFailure { endpoint.log("cell $id stale audio close failed") }
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (!audio.isCurrent(ticket)) return@post
                        audioOpenInFlight = false
                        if (!endpoint.canTap(this) || state != LegState.CONNECTED) {
                            stopAudioModeWatch()
                            return@post
                        }
                        // MODE_IN_CALL can lag the ACTIVE callback slightly; wake on callback or retry briefly.
                        val retryable = endpoint.subscription == null || e is AudioModePending
                        if (retryable) {
                            if (!wokenByCallback) audioAttempt++
                            if (modeWakeWhileInFlight && callbackWakeCount < MAX_CALLBACK_WAKES) {
                                modeWakeWhileInFlight = false
                                callbackWakeCount++
                                endpoint.log("cell $id audio open failed (${e.message}); mode ready, waking retry")
                                openAudio(audio.begin(), wokenByCallback = true)
                                return@post
                            }
                            if (audioAttempt < MAX_TIMED_ATTEMPTS) {
                                endpoint.log("cell $id audio open failed (${e.message}); retry $audioAttempt")
                                scheduleAudioRetry(ticket, RETRY_BASE_DELAY_MS * audioAttempt)
                                return@post
                            }
                        }
                        endpoint.log("cell $id audio unavailable: ${e.message}")
                        abortAudio("audio setup failed")
                    }
                }
            }
        } catch (e: Exception) {
            if (audio.isCurrent(ticket)) audioOpenInFlight = false
            stopAudioModeWatch()
            throw e
        }
    }

    private fun scheduleAudioRetry(ticket: AudioLease.Ticket, delayMs: Long) {
        cancelPendingRetry()
        val retry = object : Runnable {
            override fun run() {
                if (pendingRetryTask !== this) return
                pendingRetryTask = null
                if (audio.isCurrent(ticket) && endpoint.canTap(this@CellularLeg)) {
                    openAudio(audio.begin(), wokenByCallback = false)
                }
            }
        }
        pendingRetryTask = retry
        main.postDelayed(retry, this, delayMs)
    }

    private fun cancelPendingRetry() {
        val task = pendingRetryTask ?: return
        pendingRetryTask = null
        main.removeCallbacks(task)
    }

    private fun startAudioModeWatch() {
        stopAudioModeWatch()
        val token = Any()
        audioModeWatchToken = token
        audioModeWatch = runCatching {
            endpoint.audioMode.watch { mode ->
                if (audioModeWatchToken === token) onAudioModeChanged(mode)
            }
        }.onFailure {
            endpoint.log("cell $id audio mode watch failed: ${it.javaClass.simpleName}")
        }.getOrNull()
        if (audioModeWatch == null) audioModeWatchToken = null
    }

    private fun stopAudioModeWatch() {
        audioModeWatchToken = null
        val watch = audioModeWatch ?: return
        audioModeWatch = null
        runCatching { watch.close() }.onFailure {
            endpoint.log("cell $id audio mode unwatch failed: ${it.javaClass.simpleName}")
        }
    }

    private fun onAudioModeChanged(mode: Int) {
        if (stopping || mediaStopped || state != LegState.CONNECTED || audio.handle != null || !endpoint.canTap(this)) {
            return
        }
        if (!audioOpenInFlight && pendingRetryTask == null) return
        if (mode != AudioManager.MODE_IN_CALL) {
            inCallModeObserved = false
            modeWakeWhileInFlight = false
            return
        }
        if (inCallModeObserved) return
        inCallModeObserved = true
        if (callbackWakeCount >= MAX_CALLBACK_WAKES) return
        if (audioOpenInFlight) {
            modeWakeWhileInFlight = true
            return
        }
        if (pendingRetryTask == null) return
        cancelPendingRetry()
        callbackWakeCount++
        endpoint.log("cell $id audio mode ready; waking retry")
        openAudio(audio.begin(), wokenByCallback = true)
    }

    private fun onAudioLost(ticket: AudioLease.Ticket, reason: String) {
        if (state != LegState.CONNECTED || !audio.isCurrent(ticket)) return
        endpoint.log("cell $id audio lost: $reason")
        abortAudio("audio lost")
    }

    /**
     * An inbound call the gateway has not asked Telecom to answer yet can be released back to
     * the phone app without rejecting it, except on explicit remote refusal (manual decline / busy).
     */
    private fun canReleaseWithoutRejecting(c: Call, cause: HangupCause): Boolean =
        direction == LegDirection.INBOUND &&
            !answerRequested &&
            state < LegState.CONNECTED &&
            (c.telecomState != Call.STATE_RINGING || (cause != HangupCause.BUSY && cause != HangupCause.REJECTED))

    private fun releaseWithoutRejecting(reason: String, cause: HangupCause) {
        if (state == LegState.ENDED) return
        endpoint.log("cell $id releasing without rejecting: $reason")
        // Left to the phone app only while it still rings: a call already hanging up (the caller or Link
        // ended it) was never left ringing, so it is never taken for one the bridge gave up on.
        if (call?.telecomState == Call.STATE_RINGING) released = true
        hangupRequested.compareAndSet(null, cause)
        finish(cause)
    }

    @Volatile override var audioFailed = false
        private set

    internal fun abortAudio(reason: String) {
        if (stopping) return
        audioFailed = true
        val c = call
        if (c != null && canReleaseWithoutRejecting(c, HangupCause.UNAVAILABLE)) {
            releaseWithoutRejecting(reason, HangupCause.UNAVAILABLE)
            return
        }
        endpoint.log("cell $id stopping: $reason")
        hangupRequested.compareAndSet(null, HangupCause.NETWORK_ERROR)
        stopMedia()
        c?.let(::disconnectSafely)
        finish(HangupCause.NETWORK_ERROR)
    }

    internal fun onServiceLost(reason: String) {
        if (state == LegState.ENDED) return
        val cause = hangupRequested.get() ?: HangupCause.NETWORK_ERROR
        val c = call
        if (c != null && canReleaseWithoutRejecting(c, cause)) {
            releaseWithoutRejecting(reason, cause)
            return
        }
        endpoint.log("cell $id stopping: $reason")
        hangupRequested.compareAndSet(null, cause)
        stopMedia()
        c?.let(::disconnectSafely)
        finish(cause)
    }

    private var mediaStopped = false
    private fun stopMedia() {
        if (mediaStopped) return
        mediaStopped = true
        cancelPendingRetry()
        main.removeCallbacksAndMessages(this)
        stopAudioModeWatch()
        audioOpenInFlight = false
        modeWakeWhileInFlight = false
        audio.invalidate()
        runCatching { publishMedia(null) }.onFailure { endpoint.log("cell $id media listener failed") }
        dtmfQueue.clear()
        dtmfPlaying = false
        call?.let { runCatching { it.stopDtmfTone() } }
    }

    private fun finish(cause: HangupCause) {
        // Ended before the bridge committed to dialing: it never dials now.
        offer.compareAndSet(OFFER_OPEN, OFFER_CLOSED)
        if (state == LegState.ENDED) return
        stopMedia()
        call?.let { runCatching { it.unregisterCallback(callback) } }
        try {
            if (transition(LegState.ENDED, cause)) endpoint.log("cell $id ended: $cause")
        } finally { endpoint.onLegEnded(this) }
    }

    private fun causeFromTelecom(): HangupCause {
        hangupRequested.get()?.let { return it }
        val dc = call?.details?.disconnectCause ?: return hangupRequested.get() ?: HangupCause.NORMAL
        val answered = state == LegState.CONNECTED
        val reason = dc.reason.orEmpty().uppercase()
        return when (dc.code) {
            DisconnectCause.BUSY -> HangupCause.BUSY
            DisconnectCause.REJECTED -> HangupCause.REJECTED
            DisconnectCause.LOCAL -> hangupRequested.get() ?: HangupCause.NORMAL
            DisconnectCause.REMOTE -> if (answered) HangupCause.NORMAL else HangupCause.UNAVAILABLE
            DisconnectCause.MISSED -> HangupCause.NO_ANSWER
            DisconnectCause.CANCELED -> HangupCause.CANCELLED
            DisconnectCause.RESTRICTED -> HangupCause.FORBIDDEN
            DisconnectCause.ERROR -> if ("INVALID_NUMBER" in reason || "UNOBTAINABLE" in reason) HangupCause.NOT_FOUND else HangupCause.NETWORK_ERROR
            DisconnectCause.ANSWERED_ELSEWHERE, DisconnectCause.CALL_PULLED -> HangupCause.NORMAL
            else -> if (answered) HangupCause.NORMAL else HangupCause.UNAVAILABLE
        }
    }

    // ------------------------------------------------------------ CallLeg API

    override fun ring() {
        // The phone is already ringing for inbound cellular calls; nothing to signal.
    }

    override fun answer() {
        main.post {
            if (stopping || !endpoint.owns(this)) return@post
            val c = call ?: return@post
            if (c.telecomState != Call.STATE_RINGING) return@post
            if (!endpoint.mayAnswer(c)) {
                releaseWithoutRejecting("calling unavailable", HangupCause.UNAVAILABLE)
                return@post
            }
            answerRequested = true
            c.answer(VideoProfile.STATE_AUDIO_ONLY)
        }
    }

    override fun hangup(cause: HangupCause) {
        hangupRequested.compareAndSet(null, cause)
        main.post {
            if (state == LegState.ENDED) return@post
            val effective = hangupRequested.get() ?: cause
            hangupRequested.compareAndSet(null, effective)
            val c = call
            when {
                c == null -> {
                    // Outbound placement still pending: end now, disconnect if Telecom reports it later.
                    finish(effective)
                }
                canReleaseWithoutRejecting(c, effective) -> {
                    releaseWithoutRejecting("handoff ended: $effective", effective)
                }
                else -> {
                    stopMedia()
                    disconnectSafely(c)
                }
            }
        }
    }

    private fun disconnect(c: Call) {
        if (c.telecomState == Call.STATE_RINGING && direction == LegDirection.INBOUND) {
            rejected = true
            c.reject(false, null)
        } else c.disconnect()
    }

    override fun refused(reason: Unforwarded) { refusal = reason }

    /**
     * One atomic step against the leg ending ([finish]): either the bridge dials Link and
     * [CellularEndpoint.onLegEnded] sees [dialed], or the leg was released, answered by hand or
     * disconnected first and the bridge dials nothing. Any thread.
     */
    override fun dialing(): Boolean = hangupRequested.get() == null && offer.compareAndSet(OFFER_OPEN, OFFER_DIALING)

    /**
     * Main thread: takes an inbound offer back before the bridge dials Link for it, leaving its call
     * ringing untouched: never rejected or answered. One atomic step against [dialing]: false once the
     * bridge committed to dialing, or the leg already ended.
     */
    internal fun withdraw(reason: String): Boolean {
        if (direction != LegDirection.INBOUND || !offer.compareAndSet(OFFER_OPEN, OFFER_CLOSED)) return false
        releaseWithoutRejecting(reason, HangupCause.UNAVAILABLE)
        return true
    }

    override fun taken() { taken = true }

    private fun disconnectSafely(c: Call) {
        runCatching { disconnect(c) }.onFailure {
            endpoint.log("cell $id disconnect failed: ${it.javaClass.simpleName}")
            endpoint.retryDisconnect(c)
        }
    }

    override fun sendDtmf(digit: Char, durationMs: Int) {
        main.post {
            if (stopping || !endpoint.canTap(this)) return@post
            dtmfQueue.add(digit to durationMs.coerceIn(MIN_DTMF_MS, 1000))
            if (!dtmfPlaying) playNextDtmf()
        }
    }

    private fun playNextDtmf() {
        val c = call
        val next = dtmfQueue.poll()
        if (c == null || next == null || state != LegState.CONNECTED || stopping) {
            dtmfPlaying = false
            return
        }
        dtmfPlaying = true
        c.playDtmfTone(next.first)
        later(next.second.toLong()) {
            if (!stopping && call === c) {
                c.stopDtmfTone()
                later(DTMF_GAP_MS, ::playNextDtmf)
            }
        }
    }

    // Keeps token-based scheduling in one place for a future backport below API 28.
    private fun later(delay: Long, task: () -> Unit) {
        main.postDelayed(task, this, delay)
    }

    companion object {
        private const val OFFER_OPEN = 0
        private const val OFFER_DIALING = 1
        private const val OFFER_CLOSED = 2
        private const val MIN_DTMF_MS = 100
        private const val DTMF_GAP_MS = 60L
        internal const val RETRY_BASE_DELAY_MS = 300L
        internal const val MAX_TIMED_ATTEMPTS = 5
        internal const val MAX_CALLBACK_WAKES = 3
        // Audio opens remain serialized, but no thread survives an idle/disabled gateway.
        internal val audioExecutor = ThreadPoolExecutor(0, 1, 100, TimeUnit.MILLISECONDS,
            LinkedBlockingQueue()) { task -> Thread(task, "cell-audio-open").apply { isDaemon = true } }
    }
}
