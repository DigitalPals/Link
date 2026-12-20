// Modified by DigitalPals for Link Gateway, 2026-12-16. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.pjsua2

import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.Party
import org.pjsip.pjsua2.Account
import org.pjsip.pjsua2.pj_qos_type
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.AuthCredInfo
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.OnRegStateParam
import org.pjsip.pjsua2.pjmedia_srtp_use
import android.os.SystemClock
import nl.digitalpals.link.gateway.linkTarget
import nl.digitalpals.link.gateway.contract.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A single-account SIP endpoint backed by pjsua2, exposed as a [CallEndpoint]. Trunk semantics:
 * Only a verified Link connection may offer a canonical mobile destination.
 */
class PjsipEndpoint(
    val config: PjsipConfig,
    internal val log: PjsipLog = PjsipLog.Silent,
) : CallEndpoint {
    override val name: String = "sip"

    private val statusListeners = CopyOnWriteArrayList<EndpointStatusListener>()
    @Volatile private var incomingHandler: IncomingCallHandler? = null
    @Volatile override var status: EndpointStatus = STOPPED
        private set
    private val ids = AtomicInteger(1)

    // pjsua thread only
    internal var account: GwAccount? = null
        private set
    internal val calls = HashMap<Int, PjsipCall>()
    private class Grant(val transport: Long, val start: Long, val seconds: Int)
    @Volatile private var grant: Grant? = null
    private val disconnected: (Long) -> Unit = { handle ->
        if (handle == grant?.transport) {
            grant = null
            setStatus(EndpointStatus(false, "disconnected"))
        }
    }

    fun registered(): Boolean {
        val active = grant ?: return false
        return status.ready && !stopped && !workerFailed.get() &&
            Registration(config.username, true, active.seconds, SystemClock.elapsedRealtime() - active.start)
                .current(config.username)
    }
    private var rtpCheck: ScheduledFuture<*>? = null
    /** Our REGISTER retry after a failure pjsua gives up on ([needsAppRetry]); null when not retrying. */
    private var regRetry: ScheduledFuture<*>? = null
    @Volatile private var stopped = false
    private val workerFailed = AtomicBoolean()
    private val failureListener: (Throwable) -> Unit = ::onWorkerFailure
    private var unregistered = false

    private val hostPort = "${config.server}:${config.port}"
    private val transportParam = if (config.transport == SipTransport.UDP) "" else ";transport=${config.transport.id}"
    /** Over TCP/TLS, or when the domain is not the server, every request goes through the server as proxy. */
    private val useProxy = config.transport != SipTransport.UDP || config.domain != config.server
    /** URIs use the domain; when that is the server itself (and no proxy is used), keep its port too. */
    private val uriHost = if (config.domain == config.server && !useProxy) hostPort else config.domain
    internal val aor = "sip:${config.username}@$uriHost"
    internal fun uriFor(user: String) = "sip:$user@$uriHost"

    // ------------------------------------------------------------ lifecycle

    /** Starts asynchronously so native initialization and DNS cannot block gateway controls. */
    fun start() {
        if (stopped || workerFailed.get()) return
        setStatus(EndpointStatus(false, "registering"))
        startup.execute {
            if (stopped) return@execute
            try {
                PjsuaLib.ensureStarted(log)
                if (!PjsuaLib.addFailureListener(failureListener)) {
                    onWorkerFailure(IllegalStateException("worker stopped during startup"))
                    return@execute
                }
                if (stopped || workerFailed.get()) {
                    PjsuaLib.removeFailureListener(failureListener)
                    return@execute
                }
                val accepted = PjsuaLib.tryPost {
                    if (stopped || workerFailed.get()) return@tryPost
                    try {
                        PjsuaLib.disconnected.add(disconnected)
                        createAccount()
                        rtpCheck = PjsuaLib.every(5000) { calls.values.toList().forEach { it.checkRtp(android.os.SystemClock.elapsedRealtime()) } }
                        log.info("SIP endpoint started")
                    } catch (e: Exception) {
                        log.warn("account setup failed")
                        setStatus(EndpointStatus(false, "setup failed"))
                    }
                }
                if (!accepted) onWorkerFailure(IllegalStateException("worker stopped during startup"))
            } catch (e: Throwable) {
                log.warn("SIP start failed")
                setStatus(EndpointStatus(false, "start failed"))
            }
        }
    }

    /**
     * Hangs up calls and unregisters. Blocks up to [timeoutMs]. With [releaseTransport] the local SIP
     * transport is closed gracefully too; socket release requires [stopLibrary]. Otherwise it is
     * kept for the next endpoint. A wait timeout does not cancel the queued cleanup.
     */
    fun stop(timeoutMs: Long = 2000, releaseTransport: Boolean = true) {
        stopped = true
        PjsuaLib.disconnected.remove(disconnected)
        grant = null
        runCatching { setStatus(STOPPED) }.onFailure { log.warn("SIP stopped status notification failed") }
        if (!PjsuaLib.running) return
        val done = CountDownLatch(1)
        val accepted = PjsuaLib.tryPost {
            try {
                runCatching { rtpCheck?.cancel(false) }.onFailure { log.warn("RTP polling cleanup failed") }
                runCatching { regRetry?.cancel(false) }.onFailure { log.warn("re-register cleanup failed") }
                calls.values.toList().forEach { leg ->
                    runCatching { leg.doHangup(HangupCause.NORMAL) }.onFailure { log.warn("call hangup failed") }
                }
                account?.let { acc ->
                    // Registration may still be pending. Wait for an accepted unregister before a
                    // successor reuses the same Contact, or a late unregister could remove its binding.
                    runCatching {
                        acc.setRegistration(false)
                        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
                        while (!unregistered && System.nanoTime() < deadline) PjsuaLib.ep.libHandleEvents(20)
                        if (!unregistered) log.warn("SIP unregister wait timed out; continuing cleanup")
                    }.onFailure { log.warn("SIP unregister failed") }
                    // shutdown() detaches from pjsua; the Java wrapper must be freed explicitly.
                    runCatching { acc.shutdown() }.onFailure { log.warn("account shutdown failed") }
                    try {
                        runCatching { acc.delete() }.onFailure { log.warn("account deletion failed") }
                    } finally { account = null }
                }
                if (releaseTransport) runCatching { PjsuaLib.closeTransport(config.transport, config.localPort) }
                    .onFailure { log.warn("transport cleanup failed") }
            } finally {
                PjsuaLib.removeFailureListener(failureListener)
                done.countDown()
            }
        }
        if (!accepted) {
            // Keep the failure listener: the exiting owner may still need to clean up the account.
            log.warn("SIP endpoint cleanup rejected: worker is stopping")
        } else if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            log.warn("SIP endpoint cleanup wait timed out; queued cleanup will continue")
        }
    }

    /** Owner thread, or startup before an account exists if the worker already exited. */
    internal fun onWorkerFailure(failure: Throwable) {
        if (!workerFailed.compareAndSet(false, true)) return
        try {
            setStatus(EndpointStatus(false, "SIP worker failed"))
        } finally {
            rtpCheck?.cancel(false)
            regRetry?.cancel(false)
            calls.values.toList().forEach { leg ->
                runCatching { leg.failForWorkerLoss() }.onFailure { log.warn("call failure cleanup failed") }
            }
            calls.clear()
            val acc = account
            account = null
            // Call wrappers must be deleted before their account, outside any native callback.
            if (acc != null) PjsuaLib.post {
                try { acc.shutdown() } finally { acc.delete() }
            }
        }
    }

    /** Network changed: pjsua rebinds, re-registers and re-INVITEs active calls with the new address. */
    fun refreshRegistration() {
        if (stopped || !PjsuaLib.running) return
        PjsuaLib.handleIpChange()
        // pjsua's IP change handling skips an account whose last REGISTER failed permanently
        // (e.g. 401/403 from an ACL on the previous network): retry it now instead of waiting.
        PjsuaLib.tryPost { if (regRetry != null) reregister() }
    }

    private fun createAccount() {
        if (config.transport != SipTransport.TLS && config.srtp != SrtpPolicy.OFF) {
            log.info("SRTP ${config.srtp.id} ignored: needs TLS signalling, using plain RTP")
        }
        if (config.transport == SipTransport.TLS && !config.tls.verifyServer && config.srtp != SrtpPolicy.OFF) {
            log.warn("SRTP keys travel over a TLS connection whose certificate is not verified")
        }
        check(config.transport == SipTransport.TLS && config.port == SIP_PORT && config.tls.verifyServer &&
            !config.tls.caPem.isNullOrEmpty() && config.srtp == SrtpPolicy.MANDATORY && nl.digitalpals.link.gateway.linkHost(config.server) &&
            config.server == config.domain && config.authUsername == config.username)
        val tid = PjsuaLib.transport(config.transport, config.localPort, config.tls)
        val ac = AccountConfig()
        ac.idUri = aor
        ac.regConfig.apply {
            registrarUri = "sip:$hostPort$transportParam"
            timeoutSec = config.registerExpiresSec.toLong()
            // pjsip subtracts this from the granted lifetime (see onRegState for very short grants).
            delayBeforeRefreshSec = config.registerRefreshMarginSec.toLong()
            retryIntervalSec = 0
            firstRetryIntervalSec = 5
        }
        ac.sipConfig.apply {
            authCreds.add(AuthCredInfo("digest", "*", config.authUsername, 0, config.password))
            transportId = tid
            if (useProxy) proxies.add("sip:$hostPort$transportParam;lr")
        }
        ac.natConfig.apply {
            sipOutboundUse = 0
        }
        ac.mediaConfig.apply {
            srtpUse = when {
                config.transport != SipTransport.TLS -> pjmedia_srtp_use.PJMEDIA_SRTP_DISABLED
                config.srtp == SrtpPolicy.OPTIONAL -> pjmedia_srtp_use.PJMEDIA_SRTP_OPTIONAL
                config.srtp == SrtpPolicy.MANDATORY -> pjmedia_srtp_use.PJMEDIA_SRTP_MANDATORY
                else -> pjmedia_srtp_use.PJMEDIA_SRTP_DISABLED
            }
            transportConfig.qosType = pj_qos_type.PJ_QOS_TYPE_VOICE
            transportConfig.port = config.rtpPortStart.toLong()
            transportConfig.portRange = config.rtpPortCount.toLong()
        }
        val acc = GwAccount()
        acc.create(ac, true)
        ac.delete()
        account = acc
    }

    // ------------------------------------------------------------ CallEndpoint

    override fun setIncomingCallHandler(handler: IncomingCallHandler?) {
        incomingHandler = handler
    }

    override fun addStatusListener(listener: EndpointStatusListener) {
        statusListeners.addIfAbsent(listener)
    }

    override fun removeStatusListener(listener: EndpointStatusListener) {
        statusListeners.remove(listener)
    }

    override fun dial(target: String, caller: Party, line: Int?): CallLeg {
        val leg = PjsipCall(this, LegDirection.OUTBOUND, Party(target), target, line, "p${ids.getAndIncrement()}")
        if (!registered() || target != INCOMING_TARGET || !PjsuaLib.running) {
            leg.doHangup(HangupCause.INTERNAL_ERROR)
            return leg
        }
        val accepted = PjsuaLib.tryPost {
            when {
                workerFailed.get() -> leg.failForWorkerLoss()
                !registered() -> leg.doHangup(HangupCause.UNAVAILABLE)
                else -> leg.startOutbound(target, caller)
            }
        }
        // Rejected work never created native resources; finish on the caller without touching calls.
        if (!accepted) leg.doHangup(HangupCause.NETWORK_ERROR)
        return leg
    }

    @Synchronized
    private fun setStatus(s: EndpointStatus) {
        if ((stopped && s != STOPPED) || (workerFailed.get() && s.ready) || s == status) return
        status = s
        statusListeners.forEach { it.onStatusChanged(this, s) }
    }

    // ------------------------------------------------------------ pjsua callbacks

    private fun onRegState(prm: OnRegStateParam) {
        if (workerFailed.get()) return
        if (stopped) {
            if (prm.code / 100 == 2 && prm.expiration == 0L) unregistered = true
            return
        }
        val code = prm.code
        val transport = if (code / 100 == 2 && prm.status == 0 &&
            prm.expiration in 1L..REGISTER_SECONDS.toLong() && prm.rdata.srcAddress == "${config.server}:${config.port}"
        ) prm.rdata.linkTlsHandle() else 0L
        val ok = transport != 0L && (grant == null || grant?.transport == transport)
        grant = if (ok) Grant(transport, SystemClock.elapsedRealtime(), prm.expiration.toInt()) else null
        val s = if (ok) EndpointStatus(true, "registered") else EndpointStatus(false, "registration failed")
        if (s.ready != status.ready || !s.ready) log.info(s.detail)
        // pjsip renews no sooner than 5 s after a response, which is what a grant this short gets.
        if (ok && s.ready != status.ready && prm.expiration < config.registerRefreshMarginSec + 5) {
            log.warn("SIP registration lifetime too short for the refresh margin")
        }
        setStatus(s)
        if (!ok && code !in 400..499 && needsAppRetry(code)) {
            // pjsip does not retry on its own after e.g. an authentication/ACL rejection, so the
            // gateway would stay offline after e.g. VPN -> home Wi-Fi. Keep trying.
            scheduleReregister()
        } else {
            // Registered, or a failure pjsua retries itself (retryIntervalSec).
            regRetry?.cancel(false)
            regRetry = null
        }
    }

    /** Retries REGISTER every [REREGISTER_DELAY_MS] while it keeps being rejected. Pjsua thread only. */
    private fun scheduleReregister() {
        if (stopped || workerFailed.get() || regRetry?.isDone == false) return
        log.info("retrying registration in ${REREGISTER_DELAY_MS / 1000} s")
        regRetry = runCatching { PjsuaLib.schedule(REREGISTER_DELAY_MS) { reregister() } }
            .onFailure { log.warn("re-register not scheduled") }.getOrNull()
    }

    /** Pjsua thread only. A failure to send keeps the retry chain going. */
    private fun reregister() {
        if (stopped || workerFailed.get() || status.ready) return
        regRetry?.cancel(false)
        runCatching { account?.setRegistration(true) }.onFailure {
            log.warn("re-register failed")
            scheduleReregister()
        }
    }

    private fun onIncoming(acc: GwAccount, prm: OnIncomingCallParam) {
        val rdata = prm.rdata
        val src = rdata.srcAddress
        val msg = rdata.wholeMsg
        val target = linkTarget(msg)
        val leg = PjsipCall(this, LegDirection.INBOUND, Party(null), target, null, "p${ids.getAndIncrement()}")
        val call = leg.GwCall(acc, prm.callId)
        log.info("incoming SIP call")
        val handler = incomingHandler
        val refuse = when {
            src != "${config.server}:${config.port}" || rdata.linkTlsHandle() != grant?.transport -> 403
            target == null -> 400
            handler == null || stopped || workerFailed.get() -> 480
            else -> 0
        }
        if (refuse != 0) {
            if (refuse == 403) log.warn("rejecting INVITE from unexpected source")
            if (refuse == 400) log.warn("rejecting INVITE with invalid SIM selection")
            val op = CallOpParam()
            op.statusCode = refuse
            runCatching { call.hangup(op) }
            op.delete()
            PjsuaLib.post { call.delete() }
            return
        }
        leg.attachInbound(call)
        handler!!.onIncomingCall(leg)
    }

    companion object {
        private val STOPPED = EndpointStatus(false, "stopped")
        /** Delay between our REGISTER retries; the same 30 s as pjsua's own and the built-in stack's. */
        private const val REREGISTER_DELAY_MS = 30_000L
        /** Final REGISTER failures pjsua retries by itself (`regc_cb` in pjsua_acc.c, pjsip 2.17), besides 6xx. */
        private val PJSUA_RETRIED = setOf(408, 480, 500, 502, 503, 504)

        /** Whether a failed REGISTER needs our retry: pjsua gives up on e.g. 401/403/404 for good. */
        internal fun needsAppRetry(code: Int): Boolean = code in 300..599 && code !in PJSUA_RETRIED

        // Keep blocking initialization, DNS and teardown ordered without holding up gateway-runtime.
        private val startup = ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "sip-startup").apply { isDaemon = true }
        }

        /** Completes after native destruction releases sockets. Stop all endpoints before calling. */
        fun stopLibrary(): CompletableFuture<Unit> {
            val released = CompletableFuture<Unit>()
            startup.execute {
                val completion = PjsuaLib.releaseCompletion()
                runCatching { PjsuaLib.stop() }.onFailure { PjsuaLib.log.warn("SIP library shutdown failed") }
                // A bounded wait can expire while destruction is still running. Keep waiting
                // asynchronously for actual socket release rather than retrying accepted cleanup.
                completion.whenComplete { _, failure ->
                    if (failure == null) released.complete(Unit) else released.completeExceptionally(failure)
                }
            }
            return released
        }
    }

    internal inner class GwAccount : Account() {
        override fun onRegState(prm: OnRegStateParam) = this@PjsipEndpoint.onRegState(prm)
        override fun onIncomingCall(prm: OnIncomingCallParam) = onIncoming(this, prm)
    }
}
