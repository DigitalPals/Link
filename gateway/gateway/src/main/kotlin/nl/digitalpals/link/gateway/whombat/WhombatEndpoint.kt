package nl.digitalpals.link.gateway.whombat

import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Pixel's side of Whombat over USB: answers the box's challenges and exchanges with the rules
 * of the contract (single-use challenges, slow_down, the failover guard, idle-only fixed actions,
 * unpair). The Android side binds the listener to the USB tethering address only, accepts only
 * that subnet and passes each accepted socket to [serve] on a thread of its own; this class does
 * the rest. [elapsed] is the monotonic clock in milliseconds (`SystemClock.elapsedRealtime`).
 * Safe on any thread.
 */
class WhombatEndpoint internal constructor(
    private val service: WhombatUsbService,
    private val elapsed: () -> Long,
    private val random: SecureRandom,
    private val limits: HttpLimits,
    val guard: PhoneGuard = FailoverGuard(elapsed),
) {
    constructor(
        service: WhombatUsbService,
        elapsed: () -> Long,
        random: SecureRandom = SecureRandom(),
        guard: PhoneGuard = FailoverGuard(elapsed),
    ) : this(service, elapsed, random, HttpLimits(), guard)

    private val ledger = ActionLedger(elapsed, random)
    private val lock = Any()
    private class Challenge(val value: ByteArray, val made: Long)
    private val challenges = ArrayDeque<Challenge>()
    private val issued = ArrayDeque<Long>()
    private var badBoxes = 0
    private var pausedUntil = 0L
    private var paused = false
    /** The pairing the state above belongs to; a new one starts afresh. */
    private var pairedKeyId: String? = null
    /** The pairing an unpair ended: refused from then on, even before the Android side forgets it. */
    private var retiredKeyId: String? = null
    private val connections = AtomicInteger()

    /** The running or last Whombat action, as the next report shows it. */
    fun lastAction(): LastAction? = ledger.last()

    /**
     * Drops the open challenges, the slow-down state and the guard. Call it when the owner turns
     * *Whombat over USB* off or makes a new code; the endpoint also notices on the next request.
     */
    fun reset() = synchronized(lock) { clear() }

    private fun clear() {
        challenges.clear()
        issued.clear()
        badBoxes = 0
        paused = false
        pausedUntil = 0L
        pairedKeyId = null
        guard.release()
    }

    /**
     * Serves one accepted connection until it closes: HTTP/1.1, `POST` only, each request read
     * within 5 s of its first byte, closed after 10 s without one. A connection beyond the fourth
     * at once is closed at once. Blocks; always closes [socket].
     */
    fun serve(socket: Socket) {
        if (connections.incrementAndGet() > WhombatUsb.MAX_CONNECTIONS) {
            connections.decrementAndGet()
            emit(WhombatEvent.TOO_MANY_CONNECTIONS)
            try { socket.close() } catch (_: IOException) {}
            return
        }
        var connection: HttpConnection? = null
        try {
            val c = HttpConnection(socket, limits).also { connection = it }
            while (true) {
                val incoming = try { c.next() } catch (_: IOException) { break }
                if (incoming == null) break
                if (incoming !is HttpConnection.Incoming.Request) {
                    emit(WhombatEvent.BAD_REQUEST)
                    try {
                        c.write(PhoneError.BAD_REQUEST.status, Envelopes.writeErrorReply(PhoneError.BAD_REQUEST), close = true)
                    } catch (_: IOException) {}
                    break
                }
                val answer = try {
                    handle(incoming.method, incoming.path, incoming.body)
                } catch (_: Exception) {
                    Answer.NONE
                }
                val wrote = answer.body != null && try {
                    c.write(answer.status, answer.body, incoming.close)
                    true
                } catch (_: IOException) {
                    false
                }
                // Work after the reply runs even when the reply was lost: the box never repeats
                // an exchange, it reads the outcome in the next report.
                answer.after?.let { after -> try { after() } catch (_: Exception) {} }
                if (!wrote || incoming.close) break
            }
        } catch (_: IOException) {
        } finally {
            connection?.close() ?: try { socket.close() } catch (_: IOException) {}
            connections.decrementAndGet()
        }
    }

    /** One request already read whole. Events go out here, outside every lock. */
    internal fun handle(method: String, path: String, body: ByteArray): Answer {
        val answer = when {
            method != "POST" -> refuse(PhoneError.BAD_REQUEST)
            // The box can check for approval repeatedly. Keep these requests out of diagnostics.
            path == WhombatUsb.PATH_PAIR -> return pair(body)
            path == WhombatUsb.PATH_CHALLENGE -> challenge(body)
            path == WhombatUsb.PATH_EXCHANGE -> exchange(body)
            else -> refuse(PhoneError.BAD_REQUEST)
        }
        answer.event?.let(::emit)
        return answer
    }

    private fun pair(body: ByteArray): Answer {
        val modulus = try { UsbHandoff.read(body) } catch (_: Exception) { return refuse(PhoneError.BAD_REQUEST) }
        val wrapped = try {
            service.handoff { UsbHandoff.wrap(modulus, it) }
        } catch (_: Exception) {
            return refuse(PhoneError.BAD_REQUEST)
        } ?: return refuse(PhoneError.NOT_ENABLED)
        return Answer(200, json {
            field("v", 1)
            field("wrapped", java.util.Base64.getEncoder().encodeToString(wrapped))
        })
    }

    private fun challenge(body: ByteArray): Answer {
        if (body.size > WhombatUsb.MAX_CHALLENGE_REQUEST) return refuse(PhoneError.BAD_REQUEST)
        val request = try {
            Envelopes.readChallengeRequest(body)
        } catch (_: UnsupportedVersion) {
            return refuse(PhoneError.UNSUPPORTED_VERSION)
        } catch (_: Invalid) {
            return refuse(PhoneError.BAD_REQUEST)
        }
        admit(request.keyId).let { if (it is Admission.No) return it.answer }
        val value = ByteArray(16)
        synchronized(lock) {
            val now = elapsed()
            pause(now)?.let { return it }
            while (issued.isNotEmpty() && now - issued.first() >= WhombatUsb.CHALLENGE_WINDOW_MS) issued.removeFirst()
            if (issued.size >= WhombatUsb.CHALLENGE_BURST) {
                return slowDown(issued.first() + WhombatUsb.CHALLENGE_WINDOW_MS - now)
            }
            challenges.removeAll { now - it.made > WhombatUsb.CHALLENGE_LIFE_MS }
            random.nextBytes(value)
            challenges.addLast(Challenge(value, now))
            while (challenges.size > WhombatUsb.MAX_CHALLENGES) challenges.removeFirst()
            issued.addLast(now)
        }
        return Answer(200, Envelopes.writeChallengeReply(value), event = WhombatEvent.CHALLENGE)
    }

    private fun exchange(body: ByteArray): Answer {
        if (body.size > WhombatUsb.MAX_EXCHANGE_REQUEST) return refuse(PhoneError.BAD_REQUEST)
        val request = try {
            Envelopes.readExchangeRequest(body)
        } catch (_: UnsupportedVersion) {
            return refuse(PhoneError.UNSUPPORTED_VERSION)
        } catch (_: Invalid) {
            return refuse(PhoneError.BAD_REQUEST)
        }
        val pairing = when (val admission = admit(request.keyId)) {
            is Admission.No -> return admission.answer
            is Admission.Yes -> admission.pairing
        }
        val plain = synchronized(lock) {
            val now = elapsed()
            pause(now)?.let { return it }
            // The challenge goes now, whether the box opens or not.
            if (!take(request.exchange.challenge, now)) return refuse(PhoneError.STALE_CHALLENGE)
            val opened = pairing.open(Direction.TO_PHONE, request.exchange, request.box)
            if (opened == null) {
                badBoxes++
                if (badBoxes >= WhombatUsb.BAD_BOXES_TO_PAUSE) {
                    badBoxes = 0
                    paused = true
                    pausedUntil = now + WhombatUsb.PAUSE_MS
                    return Answer(PhoneError.BAD_BOX.status, Envelopes.writeErrorReply(PhoneError.BAD_BOX), event = WhombatEvent.PAUSED)
                }
                return refuse(PhoneError.BAD_BOX)
            }
            badBoxes = 0
            opened
        }
        val answered = try {
            answer(pairing, plain)
        } finally {
            plain.fill(0)
        }
        val (reply, after) = answered ?: return Answer.NONE
        val out = reply.encode()
        if (out.size > WhombatUsb.MAX_REPLY_PLAIN) return Answer.NONE
        val sealed = pairing.seal(Direction.TO_DAEMON, request.exchange, out)
        out.fill(0)
        return Answer(200, Envelopes.writeExchangeReply(sealed), {
            try { after?.invoke() } finally { service.exchanged(pairing) }
        }, WhombatEvent.EXCHANGE)
    }

    private sealed interface Admission {
        class Yes(val pairing: PairingSecret) : Admission
        class No(val answer: Answer) : Admission
    }

    /** Whombat over USB is on and [keyId] names its pairing, or the refusal. */
    private fun admit(keyId: String): Admission {
        val pairing = try { service.pairing() } catch (_: Exception) { null }
        val on = synchronized(lock) {
            if (pairing == null || pairing.keyId == retiredKeyId) {
                if (pairedKeyId != null) clear()
                null
            } else {
                if (pairing.keyId != pairedKeyId) {
                    // On the first request after a process restart Android may
                    // already be honoring the box's previous maintenance hold.
                    if (pairedKeyId != null) clear()
                    pairedKeyId = pairing.keyId
                }
                pairing
            }
        } ?: return Admission.No(refuse(PhoneError.NOT_ENABLED))
        if (!on.names(keyId.encodeToByteArray())) return Admission.No(refuse(PhoneError.UNKNOWN_KEY))
        return Admission.Yes(on)
    }

    /** Takes an open challenge: it works once, and only while young. Every entry is compared, in constant time. */
    private fun take(value: ByteArray, now: Long): Boolean {
        var found: Challenge? = null
        for (c in challenges) if (MessageDigest.isEqual(c.value, value) && found == null) found = c
        if (found == null) return false
        challenges.remove(found)
        return now - found.made <= WhombatUsb.CHALLENGE_LIFE_MS
    }

    private fun pause(now: Long): Answer? {
        if (!paused) return null
        if (now >= pausedUntil) {
            paused = false
            return null
        }
        return slowDown(pausedUntil - now)
    }

    private fun slowDown(waitMs: Long): Answer {
        val seconds = ((waitMs + 999) / 1000).coerceIn(1, WhombatUsb.MAX_RETRY_AFTER_S.toLong()).toInt()
        return Answer(PhoneError.SLOW_DOWN.status, Envelopes.writeErrorReply(PhoneError.SLOW_DOWN, seconds), event = WhombatEvent.SLOW_DOWN)
    }

    private fun refuse(error: PhoneError): Answer {
        val event = when (error) {
            PhoneError.BAD_REQUEST -> WhombatEvent.BAD_REQUEST
            PhoneError.UNSUPPORTED_VERSION -> WhombatEvent.UNSUPPORTED_VERSION
            PhoneError.NOT_ENABLED -> WhombatEvent.NOT_ENABLED
            PhoneError.UNKNOWN_KEY -> WhombatEvent.UNKNOWN_KEY
            PhoneError.STALE_CHALLENGE -> WhombatEvent.STALE_CHALLENGE
            PhoneError.BAD_BOX -> WhombatEvent.BAD_BOX
            PhoneError.SLOW_DOWN -> WhombatEvent.SLOW_DOWN
        }
        return Answer(error.status, Envelopes.writeErrorReply(error), event = event)
    }

    /** The reply to an opened request, with the work to run after it; null when there is nothing to answer. */
    private fun answer(pairing: PairingSecret, plain: ByteArray): Pair<Reply, (() -> Unit)?>? {
        val request = try {
            Request.decode(plain)
        } catch (_: UnsupportedOp) {
            return Reply.Refused(SealedError.UNSUPPORTED_OP) to null
        } catch (_: Invalid) {
            return Reply.Refused(SealedError.BAD_REQUEST) to null
        }
        return when (request) {
            Request.Status -> {
                val readings = try { service.readings() } catch (_: Exception) { return null }
                Reply.OfStatus(Report(readings, guard.state(), ledger.last())) to null
            }
            is Request.Guard -> {
                val state = synchronized(lock) {
                    if (pairedKeyId != pairing.keyId) return null
                    guard.hold(request.holdS)
                }
                Reply.OfGuard(state) to { service.guardChanged(state) }
            }
            is Request.RunAction -> act(request.action, pairing)
            Request.Unpair -> {
                synchronized(lock) {
                    if (pairedKeyId != pairing.keyId) return null
                    clear()
                    retiredKeyId = pairing.keyId
                }
                Reply.OfUnpair to {
                    emit(WhombatEvent.UNPAIRED)
                    service.unpaired(pairing)
                }
            }
        }
    }

    private fun act(action: Action, pairing: PairingSecret): Pair<Reply, (() -> Unit)?> {
        fun refused(outcome: ActionOutcome) = Reply.OfAction(ActionResult(outcome)) to null
        val idle = try { service.lineIdle() } catch (_: Exception) { false }
        if (!idle) return refused(ActionOutcome.BUSY_CALL)
        if (action.cutsMobileData && guard.held()) return refused(ActionOutcome.BUSY_GUARD)
        if (!ledger.reserve()) return refused(ActionOutcome.BUSY_ACTION)
        val start = try {
            service.action(action)
        } catch (_: Exception) {
            ActionStart.Refuse(ActionOutcome.FAILED)
        }
        if (start is ActionStart.Refuse) {
            ledger.cancel()
            return refused(start.outcome)
        }
        // A guard taken while the Android side decided still wins.
        if (action.cutsMobileData && guard.held()) {
            ledger.cancel()
            return refused(ActionOutcome.BUSY_GUARD)
        }
        val id = ledger.start(action.kind)
        val run = (start as ActionStart.Accept).run
        return Reply.OfAction(ActionResult(ActionOutcome.ACCEPTED, id)) to {
            val completion = ActionCompletion { end -> ledger.finish(id, end) }
            try {
                // The owner may have replaced the code while the reply was in flight.
                if (service.pairing() == pairing && synchronized(lock) { pairedKeyId == pairing.keyId }) {
                    run(completion)
                } else {
                    completion.finish(ActionEnd.FAILED)
                }
            } catch (_: Exception) {
                completion.finish(ActionEnd.FAILED)
            }
        }
    }

    private fun emit(event: WhombatEvent) {
        try { service.event(event) } catch (_: Exception) {}
    }
}

/** An answer to one request: [body] null leaves it unanswered and closes the connection. */
internal class Answer(
    val status: Int,
    val body: ByteArray?,
    val after: (() -> Unit)? = null,
    val event: WhombatEvent? = null,
) {
    companion object {
        val NONE = Answer(0, null)
    }
}
