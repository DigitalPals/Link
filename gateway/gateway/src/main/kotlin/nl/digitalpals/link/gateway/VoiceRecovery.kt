package nl.digitalpals.link.gateway

/**
 * Only the voice owner uses this timer. A missing REGISTER callback, or a
 * local grant for which Link no longer sees a contact after an Asterisk
 * restart, must not leave the account stuck until its full expiry.
 */
class VoiceRecovery(private val elapsed: () -> Long) {
    private var retryAt = 0L
    private var delay = 10_000L
    private var waitingSince: Long? = null
    private var bindingSince: Long? = null

    fun mayStart() = elapsed() >= retryAt

    fun stopped() {
        waitingSince = null
        bindingSince = null
    }

    fun failed() {
        stopped()
        retryAt = elapsed() + delay
        delay = (delay * 2).coerceAtMost(60_000L)
    }

    /** Trusted local connectivity returned: restart bounded backoff from the initial delay. */
    fun networkRestored() {
        stopped()
        retryAt = 0L
        delay = 10_000L
    }

    /** Only time helper binding after Shizuku is running and authorized, not idle wait before it starts. */
    fun bindingStalled(waiting: Boolean): Boolean {
        if (!waiting) {
            bindingSince = null
            return false
        }
        val now = elapsed()
        val since = bindingSince ?: now.also { bindingSince = it }
        return now - since !in 0 until 30_000L
    }

    /** Never recycle an established call just because a contact check is late. */
    fun stalled(admitted: Boolean, busy: Boolean): Boolean {
        if (admitted || busy) {
            waitingSince = null
            delay = 10_000L
            retryAt = 0
            return false
        }
        val now = elapsed()
        val since = waitingSince ?: now.also { waitingSince = it }
        return now - since !in 0 until 30_000L
    }
}

/**
 * One running voice stack (helper, cellular endpoint, call bridge and SIP endpoint).
 * Abstracted so GatewayApp and offline simulations share the exact recovery rules.
 */
interface VoiceRuntime {
    val session: VoiceSession
    val gateway: PixelGateway
    fun start()
    fun stop()
    fun inCall(): Boolean
    fun available(): Boolean
    fun sipStarted(): Boolean
    fun sipRegistered(): Boolean
    fun control(): Boolean
    fun audioReady(): Boolean
    fun helperError(): Boolean
    fun waitingForHelper(): Boolean
    fun refreshHelper()
    fun startSip()
    fun setCellReadiness(ready: Boolean)
}

/**
 * Coordinates one [VoiceRuntime] across polls, trusted local network transitions,
 * SIP registration drops and active calls.
 *
 * - Recovers lost or expired SIP registration only while idle, with [recovery]'s
 *   bounded backoff (10, 20, 40 and at most 60 seconds).
 * - Preserves an active call across transient poll/network losses, SIP registration
 *   drops and credential updates, then cleans up or recovers once idle.
 * - Tears down immediately on explicit stop, revocation, changed SIM, disabled
 *   calls or revoked call permission ([forceStop] = true).
 */
class VoiceSupervisor<T : VoiceRuntime>(
    private val recovery: VoiceRecovery,
    private val releasing: () -> Boolean = { false },
    private val admits: (Boolean) -> Boolean = { true },
    private val onWake: () -> Unit = {},
    private val create: (VoiceSession, PixelGateway) -> T,
) {
    /** Readable without taking this monitor so Gateway poll preflight cannot deadlock with stop(). */
    @Volatile var current: T? = null
        private set

    private var sipWasRegistered = false
    private var notifiedSip = false
    private var sipRecoveryPending = false
    private var recycleOnIdle = false
    private var stopPending = false

    fun isCurrent(runtime: VoiceRuntime): Boolean = current === runtime

    fun inCall(): Boolean = current?.inCall() == true

    /**
     * Handles a SIP endpoint status change off the pjsua thread.
     * Never tears down an active call; defers recovery until idle.
     */
    fun onSipStatus(runtime: T, ready: Boolean, detail: String) {
        var wake = false
        synchronized(this) {
            if (current !== runtime) return
            if (ready) {
                sipWasRegistered = true
                sipRecoveryPending = false
                if (!notifiedSip) {
                    notifiedSip = true
                    wake = true
                }
            } else if (detail != "registering") {
                if (runtime.inCall()) {
                    sipRecoveryPending = true
                    runtime.setCellReadiness(runtime.control() && runtime.audioReady())
                } else {
                    wake = sipWasRegistered
                    failCurrent()
                }
            }
        }
        if (wake) onWake()
    }

    /**
     * Called once an active call finishes and the runtime is idle again.
     * Completes any teardown or SIP registration recovery deferred during the call.
     */
    fun onCallEnded(runtime: T) {
        var wake = false
        synchronized(this) {
            if (current !== runtime || runtime.inCall()) return
            when {
                stopPending || recycleOnIdle -> {
                    runCatching { stopCurrent() }
                    wake = true
                }
                sipRecoveryPending || (sipWasRegistered && !runtime.sipRegistered()) -> {
                    failCurrent()
                    wake = true
                }
            }
        }
        if (wake) onWake()
    }

    /**
     * Trusted local Wi-Fi returned or switched to a new local network or IPv4 address.
     * Restarts bounded backoff while preserving any active call until idle.
     */
    fun onLocalNetworkRestored() {
        synchronized(this) {
            recovery.networkRestored()
            val active = current ?: return
            if (active.inCall()) {
                // Keep the live call up; recycle SIP onto the new local network once idle.
                recycleOnIdle = true
                active.setCellReadiness(active.control() && active.audioReady())
            } else {
                runCatching { stopCurrent() }
            }
        }
    }

    /**
     * Reconciles the running voice stack with the latest poll's [session].
     * When [forceStop] is true (manual stop, revocation, changed SIM, disabled calls or
     * revoked call permission), tears down unconditionally.
     */
    fun update(session: VoiceSession?, gateway: PixelGateway, forceStop: Boolean = false) {
        synchronized(this) {
            try {
                if (forceStop) {
                    stopCurrent()
                    return
                }
                val old = current
                if (old != null && session != null && old.session.same(session) && old.gateway === gateway &&
                    (!recycleOnIdle || old.inCall())
                ) {
                    stopPending = false
                    reconcile(old)
                    return
                }
                if (old != null) {
                    if (old.inCall()) {
                        stopPending = true
                        old.setCellReadiness(old.control() && old.audioReady())
                        return
                    }
                    stopCurrent()
                }
                if (session == null || !recovery.mayStart() || releasing() || !admits(session.rootAudio)) return
                val runtime = create(session, gateway)
                current = runtime
                sipWasRegistered = false
                notifiedSip = false
                sipRecoveryPending = false
                recycleOnIdle = false
                stopPending = false
                runtime.start()
            } catch (_: Exception) {
                recovery.failed()
                runCatching { stopCurrent() }
            }
        }
    }

    private fun reconcile(runtime: T) {
        runtime.refreshHelper()
        val busy = runtime.inCall()
        if (runtime.helperError() || recovery.bindingStalled(runtime.waitingForHelper())) {
            if (busy) {
                stopPending = true
                runtime.setCellReadiness(runtime.control() && runtime.audioReady())
            } else {
                failCurrent()
            }
            return
        }
        // Call control is independent of audio capability. Withdraw the
        // account if Android can no longer hand this SIM's calls to Link.
        if (!runtime.control() && runtime.sipStarted()) {
            if (busy) {
                sipRecoveryPending = true
                runtime.setCellReadiness(false)
            } else {
                failCurrent()
            }
            return
        }
        if (runtime.control() && !runtime.sipStarted()) {
            runtime.startSip()
        }
        val registered = runtime.sipRegistered()
        if (registered) {
            sipWasRegistered = true
        } else if (!busy && (sipRecoveryPending || sipWasRegistered)) {
            // SIP registration dropped or expired silently while idle: recover with bounded backoff.
            failCurrent()
            return
        }
        val ready = runtime.gateway.canCall(runtime.session) && runtime.available()
        if (runtime.sipStarted() && runtime.audioReady() && recovery.stalled(ready, busy)) {
            failCurrent()
            return
        }
        runtime.setCellReadiness(ready || (busy && runtime.control() && runtime.audioReady()))
    }

    private fun failCurrent() {
        recovery.failed()
        runCatching { stopCurrent() }
    }

    private fun stopCurrent() {
        val old = current ?: return
        current = null
        sipWasRegistered = false
        notifiedSip = false
        sipRecoveryPending = false
        recycleOnIdle = false
        stopPending = false
        recovery.stopped()
        old.stop()
    }
}
