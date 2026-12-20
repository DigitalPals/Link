package nl.digitalpals.link.gateway

import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import nl.digitalpals.link.gateway.contract.*

/** A single observation, with no identity, setup material or message content. */
data class Readiness(
    val selection: Selection = Selection.unverified,
    val network: Signal = Signal.unknown,
    val incomingSip: Signal = Signal.unknown,
    val audio: Signal = Signal.unknown,
    val sms: Signal = Signal.unknown,
    val protectedTexts: ProtectedTexts = ProtectedTexts.unknown,
    /** Local only, so losing control stays visible even when the account is torn down. */
    val callControl: Boolean? = null,
) {
    fun withVoice(check: VoiceCheck) =
        copy(incomingSip = check.incomingSip, audio = check.audio, callControl = check.control)

    internal fun report(
        nonce: String,
        observation: Observation? = null,
        version: String? = null,
        clock: Clock? = null,
        call: CallReport? = null,
        radio: Radio? = null,
        battery: Battery? = null,
        command: CommandResult? = null,
        spam: Spam? = null,
        missed: MissedCall? = null,
        management: ManagementReport? = null,
    ) = Report(nonce, selection, network, incomingSip, audio, sms, observation, version, clock, call, radio, battery,
        command, spam, missed, management)
}

interface Evidence {
    /**
     * The Pixel has been unlocked once since it started, so credential-protected storage (the text
     * journal) is open. A locked screen doesn't change it, and neither route waits for it: before
     * the first unlock calls work as usual and texts report `needs_unlock`.
     */
    fun unlocked(): Boolean
    fun localNetwork(): Boolean = true
    /** Pin each direct connection to the verified network before connecting. */
    fun bind(socket: Socket) = Unit
    /** Local SIM check, independent of Link connectivity. Never supplies report evidence. */
    fun selection(subscription: Int): Selection = sample(subscription).selection
    /** Query current access for this ID. Never reuse a previous sample. */
    fun sample(subscription: Int): Readiness
    fun sampleSms(subscription: Int): Readiness = sample(subscription)
    fun observation(continued: Boolean): Observation? = null
    /** This Pixel's own name, shown to the owner in the Link app with the claim's code. Null for none. */
    fun deviceName(): String? = null
    /** This app's versionName, sent with every report and shown in the Link app. Null for none. */
    fun appVersion(): String? = null
    /** Time since this process started counting, sent only to a Link that accepts it. Null for none. */
    fun clock(): Clock? = null
    /** Oldest undelivered completed call's timing summary, sent only to a Link that accepts it. Null for none. */
    fun pendingCall(): CallReport? = null
    /** Marks a delivered call timing summary as accepted by Link so it is not re-sent. */
    fun acknowledgeCall(seq: Int) = Unit
    /** Clears in-memory call timing diagnostics when the pairing is forgotten or rejected. */
    fun clearCalls() = Unit
    /**
     * The selected subscription's mobile reception now, sampled afresh after the challenge and sent
     * only to a Link that accepts it. Never a cell, band, operator or location. Null for none.
     */
    fun radio(subscription: Int): Radio? = null
    /**
     * Battery care's instruction from Link's challenge ([Challenge.chargeLimit]): keep it and apply
     * it before the report. Called only when the challenge carries one.
     */
    fun chargeLimit(limit: Int) = Unit
    /** The battery's health and battery care now, read after the challenge, sent only to a Link that accepts it. */
    fun batteryState(): Battery? = null
    /** Snapshot only. Never run privileged work on the poll thread. */
    fun management(wanted: Management): ManagementReport? = null
    /** Only after Link acknowledges this pairing and the SIM matches. */
    fun manage(wanted: Management, pair: Pairing) = Unit
    /**
     * The optional [READS_HEADER] tokens this Gateway decodes now, beside charge-limit: [COMMAND_READ],
     * [RECONNECT_READ] while it could reconnect, and [MANAGEMENT]. Asked for each poll. Empty for none.
     */
    fun reads(): Set<String> = emptySet()
    /**
     * Link's command from a challenge ([Challenge.command]), again in each challenge until its outcome
     * arrives: run each id at most once, off this thread. Called only when the challenge carries one.
     */
    fun command(command: Command) = Unit
    /** The outcome to send in this report, until a report carrying it is answered. Null for none. */
    fun commandResult(): CommandResult? = null
    /** Link answered the report carrying this outcome: send it no more. */
    fun commandReported(id: String) = Unit
    /**
     * The suspected spam label due now, taken for this exchange; null for none. The poll settles it
     * once with how the exchange ended (contract README, "When Gateway sends it").
     */
    fun takeSpam(): SpamTry? = null
    /** Unpairing drops every label still waiting for Link. */
    fun clearSpam() = Unit
    /**
     * The oldest incoming call Link never took that ended within the last hour, sent only to a Link
     * that accepts [MISSED_FIELD], one per report. Null for none.
     */
    fun pendingMissed(): MissedCall? = null
    /** Link answered (or refused) the report carrying this missed call: send it no more. */
    fun acknowledgeMissed(seq: Int) = Unit
    /** A new pairing is claimed: forget the missed calls waiting for a report, and any still recorded for before it. */
    fun clearMissed() = Unit
}

enum class State { empty, invalidInvite, missingSim, needsUnlock, storageError, pending, paired, retry, rejected, changed }

/**
 * Why the last request to Link got no reply, for the setup's failure card: nothing answered (or the
 * Pixel was offline), or the server at the code's address failed the certificate, address or pin
 * check, so it wasn't the Link that made the code. Fixed words only, never an address.
 */
enum class NoReply { noAnswer, notLink }

/** How one run of the text worker ended. Never carries a cause. */
enum class SmsOutcome {
    /** At least one authenticated request to Link completed, without an exception. */
    exchanged,
    /** Returned before any request, or the route closed just before one. */
    skipped,
    /** Any other exception: a request or the journal failed. */
    failed,
}

/** A failed or closed text exchange. The worker pauses until the next fresh report. */
class SmsUnavailable internal constructor(val outcome: SmsOutcome) : IllegalStateException("SMS unavailable")

private class SmsRouteClosed : IllegalStateException("SMS unavailable")

/** What this Pixel holds, read locally without Link. */
enum class Saved { none, pending, paired, changed, unreadable, locked }

/**
 * The subscription is only for a local SIM check. Never displayed or reported. [recovery] is this
 * Pixel's choices, also without a pairing.
 */
class Local(val saved: Saved, val subscription: Int? = null, val recovery: RecoveryOptions = RecoveryOptions())

data class Status(
    val state: State,
    val evidence: Readiness = Readiness(),
    val requested: Routes = Routes.OFF,
    val eligible: Routes = Routes.OFF,
)

private class Acknowledged(
    val generation: Long,
    val start: Long,
    val challenge: Challenge,
    val accepted: Routes,
    val binding: String,
    val observed: Boolean = false,
)

private fun Routes.intersect(other: Routes) = Routes(calls && other.calls, sms && other.sms)

/**
 * The foreground owner serializes setup, polls and use on one worker.
 * disconnect() may run on any thread, including during an HTTPS exchange.
 */
class PixelGateway internal constructor(
    private val store: PairingStore,
    private val evidence: Evidence,
    private val elapsed: () -> Long,
    private val wallSeconds: () -> Long,
    private val transport: Transport,
    private val onRouteRejection: () -> Unit = {},
) : UpdateSource {
    constructor(store: PairingStore, evidence: Evidence, elapsed: () -> Long, onRouteRejection: () -> Unit = {}) :
        this(store, evidence, elapsed, { System.currentTimeMillis() / 1000 },
            LinkConnection(bound = evidence::bind, optional = evidence::reads), onRouteRejection)

    @Volatile private var mediaSignals = false

    /** Run on a separate worker. Never change call eligibility on a notification failure.
     * A 409 can be the outbound bridge still looking up its SIP dialog. */
    fun reportMediaReady(owner: VoiceSession, callId: String) {
        if (!mediaSignals) return
        val message = encode(MediaReady.forCall(owner.profile.binding, callId))
        val start = elapsed()
        for (delay in listOf(0L, 100L, 300L, 600L)) {
            if (delay != 0L) Thread.sleep(delay)
            val pair = confirmed() ?: return
            if (pair.claim.binding != owner.profile.binding || !online() || elapsed() - start !in 0L..3000L) return
            val status = try { transport.post(pair, MEDIA_PATH, pair.claim.credential, message).status }
                catch (_: Exception) { null }
            if (status != null && status != 409 && status < 500) return
        }
    }

    @Volatile private var session: VoiceSession? = null
    private val generation = AtomicLong()
    private val resetEpoch = AtomicLong(-1L)
    private val random = SecureRandom()
    @Volatile private var acknowledged: Acknowledged? = null
    private var routeRejection: Status? = null
    private var retry = 1_000L
    /** Null after a reply, whatever its status. */
    @Volatile var noReply: NoReply? = null
        private set
    /** Whether Link's last poll answer listed `spam` (contract README, "Suspected spam"); null before one. */
    @Volatile var linkTakesSpam: Boolean? = null
        private set
    var nextDelayMillis = 10_000L
        private set
    /** Number of authenticated SMS HTTP requests completed by the last [exchangeSms] run. */
    @Volatile var lastSmsRequests: Int = 0
        private set
    /** True when the last [exchangeSms] run stopped at its batch/priority bound with more pending items. */
    @Volatile var smsMorePending: Boolean = false
        private set

    private fun token() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    // Fixed while the app runs. One Link refuses would cost every report, so only a well-formed version is sent.
    private val version by lazy { try { gatewayVersion(evidence.appVersion()) } catch (_: RuntimeException) { null } }

    fun disconnect() {
        generation.incrementAndGet()
        session = null
    }

    /** Non-blocking: safe on Android's main thread even while a poll is blocked on I/O. */
    fun resetBackoff() {
        resetEpoch.set(generation.get())
    }

    // Wait out any in-progress poll or voice recheck, so texts see only what one finished with.
    // Those keep the previous acknowledgement while they work, close it at once on a loss and swap
    // in the new one in a single write, all under this monitor. Only [stillAdmitted] reads between.
    @Synchronized private fun snapshot() = acknowledged

    /** Called only by the independent SMS worker. Never hold the voice
     * monitor across a network request, journal operation or SmsManager. */
    fun exchangeSms(journal: SmsJournal, native: NativeSms): SmsOutcome {
        val ack = snapshot() ?: return SmsOutcome.skipped
        try {
            return if (exchangeSms(ack, journal, native)) SmsOutcome.exchanged else SmsOutcome.skipped
        } catch (closed: SmsRouteClosed) {
            closeSms(ack)
            throw SmsUnavailable(SmsOutcome.skipped)
        } catch (_: Exception) {
            closeSms(ack)
            throw SmsUnavailable(SmsOutcome.failed)
        }
    }

    @Synchronized private fun closeSms(ack: Acknowledged) {
        val current = acknowledged ?: return
        if (current.challenge === ack.challenge) {
            acknowledged = Acknowledged(current.generation, current.start, current.challenge,
                current.accepted.copy(sms = false), current.binding, current.observed)
        }
    }

    /**
     * Texts found [pair]'s SIM changed: calls are fenced at once, before the changed pairing is written and
     * without waiting for a poll that may hold this monitor, as a rejection fences them. Only while the
     * store still holds [pair]. Any thread.
     */
    fun simChanged(pair: Pairing) {
        synchronized(store) { if (store.owns(pair)) disconnect() }
    }

    /** True once a request to Link completed during this run. */
    private fun exchangeSms(ack: Acknowledged, journal: SmsJournal, native: NativeSms): Boolean {
        lastSmsRequests = 0
        smsMorePending = false
        // The journal opens at the first unlock after a restart. Until then texts aren't eligible.
        if (!online() || !evidence.unlocked() || generation.get() != ack.generation) return false
        val pair = store.read() ?: return false
        if (pair.pending || pair.changed || pair.claim.binding != ack.binding) return false
        journal.configure(pair, ack.challenge.enabled.sms)
        if (!ack.accepted.sms) return false

        fun authorized(): Boolean {
            val current = snapshot() ?: return false
            if (current.generation != generation.get() || current.generation != ack.generation ||
                current.binding != ack.binding || !current.accepted.sms || !online()
            ) return false
            val saved = store.read() ?: return false
            if (saved.pending || saved.changed || saved.claim.binding != ack.binding) return false
            val sample = evidence.sampleSms(pair.subscription)
            when (sample.selection) {
                Selection.matched -> Unit
                // Calls close first, as a poll's check closes them: before the changed pairing is written.
                Selection.changed -> {
                    simChanged(pair)
                    synchronized(this) {
                        if (store.read()?.claim?.binding == ack.binding) store.invalidate(pair)
                    }
                    return false
                }
                // Missing or uncertain: calls close in the acknowledgement this sample was taken under.
                else -> synchronized(this) { if (acknowledged?.challenge === current.challenge) closeCalls() }
            }
            val latest = snapshot() ?: return false
            return latest.binding == ack.binding && latest.generation == ack.generation && latest.accepted.sms &&
                generation.get() == latest.generation && online() && latest.challenge.eligible(
                    true, sample.report(latest.challenge.nonce), elapsed() - latest.start,
                ).sms
        }

        // A route withdrawn before a request is closed, not failing.
        fun request(path: String, data: ByteArray): Reply {
            if (!authorized()) throw SmsRouteClosed()
            val reply = checkNotNull(post(pair, path, pair.claim.credential, data))
            lastSmsRequests++
            if (reply.status == 401) {
                rejectRoute(pair)
                throw SmsRouteClosed()
            }
            return reply
        }
        journal.dispute(pair)?.let {
            check(request(SMS_RESULT_PATH, encode(it)).status == 202)
            journal.acknowledge(pair, it)
            smsMorePending = true
            return true
        }
        val reply = request(SMS_NEXT_PATH, encode(Poll(ack.binding)))
        when (reply.status) {
            200 -> {
                val command = try { checkNotNull(decode<SmsCommand>(reply.body)) } finally { reply.body.fill(0) }
                journal.dispatch(pair, command, native) {
                    (journal.dispute(pair) == null && authorized()).also { if (!it) closeSms(ack) }
                }
            }
            202 -> Unit
            else -> error("SMS unavailable")
        }
        val batch = journal.pending(pair, SMS_PENDING_BATCH_LIMIT)
        var interruptedForDispute = false
        for ((index, message) in batch.withIndex()) {
            if (index > 0 && journal.dispute(pair) != null) {
                interruptedForDispute = true
                break
            }
            val result = when (message) {
                is SmsIncoming -> request(SMS_INCOMING_PATH, encode(message))
                is SmsResult -> request(SMS_RESULT_PATH, encode(message))
                else -> error("unexpected SMS request")
            }
            check(result.status == 202)
            journal.acknowledge(pair, message)
        }
        if (interruptedForDispute || batch.size >= SMS_PENDING_BATCH_LIMIT) {
            smsMorePending = journal.waiting(pair)
        }
        return true
    }

    /** Fetching the profile requires mobile service, never an existing registration. */
    @Synchronized fun voice(): VoiceSession? {
        val ack = acknowledged ?: return null
        val epoch = generation.get()
        return try {
            if (epoch != ack.generation || !ack.challenge.enabled.calls || !online()) return null
            val pair = store.read() ?: return null
            if (pair.pending || pair.changed || pair.claim.binding != ack.binding ||
                elapsed() - ack.start !in 0 until REPORT_MILLIS
            ) return null
            val reply = post(pair, VOICE_PATH, pair.claim.credential, encode(Poll(ack.binding))) ?: return null
            if (reply.status == 401) {
                rejectRoute(pair)
                return null
            }
            if (reply.status != 200 || reply.leaf == null) return null
            val profile = try { decode<VoiceProfile>(reply.body) } finally { reply.body.fill(0) }
            if (profile == null || !profile.matches(pair.claim) || generation.get() != epoch ||
                elapsed() - ack.start !in 0 until REPORT_MILLIS || !online() || checkSelection(pair).changed
            ) return null
            VoiceSession(pair.host, pair.subscription, profile, reply.leaf, store.options().rootAudio)
        } catch (_: Exception) { null }
    }

    /** A transient profile failure narrows calling only. Rejection ends the pairing. */
    @Synchronized fun refreshVoice(): VoiceSession? {
        session = voice()
        if (session == null) closeVoice()
        return session
    }

    /** Discard this profile on SIP failure without dropping the separate SMS acknowledgement. */
    @Synchronized fun dropVoice(owner: VoiceSession) {
        if (session?.same(owner) == true) closeVoice()
    }

    private fun closeVoice() {
        session = null
        closeCalls()
    }

    @Synchronized fun canCall(owner: VoiceSession): Boolean =
        session?.same(owner) == true && routes().calls && session?.same(owner) == true

    /**
     * Final, non-blocking fence for work queued to Android after the bridge checked canCall, and the
     * check an arriving call meets. A poll or recheck in progress keeps the last acknowledgement
     * until its replacement is ready, so a call arriving during one is not refused for that; any
     * definite loss it finds clears it at once, and the acknowledgement still expires on time.
     */
    fun stillAdmitted(owner: VoiceSession): Boolean {
        val ack = acknowledged ?: return false
        return ack.accepted.calls && elapsed() - ack.start in 0 until REPORT_MILLIS &&
            session?.same(owner) == true && online() && generation.get() == ack.generation
    }

    /**
     * The SIM as Android lists it now. Anything but the paired SIM for certain (missing, uncertain or
     * changed) closes calls at once, before the store is written or Link is asked; a changed SIM ends
     * the acknowledgement and is recorded. Under this monitor.
     */
    private fun checkSelection(pair: Pairing): Pairing {
        if (pair.changed) return pair
        return when (evidence.selection(pair.subscription)) {
            Selection.matched -> pair
            Selection.changed -> {
                acknowledged = null
                store.invalidate(pair)
            }
            else -> {
                closeCalls()
                pair
            }
        }
    }

    private fun failure(pair: Pairing? = null): Status {
        disconnect()
        acknowledged = null
        // The SIM can change while a request is waiting for a timeout.
        if (pair != null) checkSelection(pair)
        nextDelayMillis = retry
        retry = (retry * 2).coerceAtMost(60_000L)
        return Status(State.retry)
    }

    private fun success(status: Status): Status {
        retry = 1_000L
        nextDelayMillis = 10_000L
        return status
    }

    private fun pending(pair: Pairing): Status =
        if (checkSelection(pair).changed) failure() else success(Status(State.pending))

    /**
     * The pairing is readable from boot. Only one kept from before 0.10.0 waits for the first unlock.
     * [keep]: a poll keeps the previous acknowledgement while it works and clears it itself on each
     * definite loss; whatever ends without a fresh one ([State.paired]) clears it here. Otherwise it
     * is cleared before [action] runs.
     */
    private inline fun guarded(keep: Boolean = false, action: (Acknowledged?) -> Status): Status {
        val previous = acknowledged
        if (!keep) acknowledged = null
        return try {
            action(previous).also { if (it.state != State.paired) acknowledged = null }
        } catch (_: PairingLocked) {
            acknowledged = null
            disconnect()
            Status(State.needsUnlock)
        } catch (_: Exception) {
            acknowledged = null
            disconnect()
            Status(State.storageError)
        }
    }

    /**
     * The previous acknowledgement as [fresh] evidence leaves it: narrowed, never widened. Null once it
     * has expired or no longer belongs to this generation, pairing or network. Under this monitor.
     */
    private fun narrowed(ack: Acknowledged, pair: Pairing, fresh: Readiness): Acknowledged? {
        if (!holds(ack, pair)) return null
        val allowed = ack.accepted.intersect(ack.challenge.eligible(true, fresh.report(ack.challenge.nonce),
            elapsed() - ack.start))
        return Acknowledged(ack.generation, ack.start, ack.challenge, allowed, ack.binding, ack.observed)
    }

    /** [ack] is unexpired and still this generation's, network's and confirmed pairing's. */
    private fun holds(ack: Acknowledged, pair: Pairing): Boolean =
        elapsed() - ack.start in 0 until REPORT_MILLIS && online() && generation.get() == ack.generation &&
            !pair.pending && !pair.changed && pair.claim.binding == ack.binding

    /** Closes calls in the acknowledgement now, keeping texts and the profile. Under this monitor. */
    private fun closeCalls() {
        acknowledged?.let {
            acknowledged = Acknowledged(it.generation, it.start, it.challenge, it.accepted.copy(calls = false),
                it.binding, it.observed)
        }
    }

    /** The saved pairing's kind, for display while Link can't be reached. */
    fun local(): Local {
        val options = try { store.options() } catch (_: Exception) { RecoveryOptions() }
        return try {
            when (val pair = store.read()) {
                null -> Local(Saved.none, recovery = options)
                else -> Local(when {
                    pair.changed -> Saved.changed
                    pair.pending -> Saved.pending
                    else -> Saved.paired
                }, pair.subscription, options)
            }
        } catch (_: PairingLocked) {
            Local(Saved.locked, recovery = options)
        } catch (_: Exception) { Local(Saved.unreadable, recovery = options) }
    }

    /** Whether received texts or send results still wait for Link. Null when it can't be checked. */
    fun waitingSms(journal: SmsJournal): Boolean? = try {
        if (!evidence.unlocked()) null else store.read()?.let { journal.waiting(it) } ?: false
    } catch (_: Exception) { null }

    /** Display only on the private setup screen, never as part of Status. */
    fun comparison(): String? = try {
        store.read()?.takeIf { it.pending && !it.changed }?.let { it.claim.confirmation(it.pin) }
    } catch (_: Exception) { null }

    @Synchronized fun forget() = guarded {
        disconnect()
        store.erase()
        try { evidence.clearCalls() } catch (_: Exception) {}
        try { evidence.clearSpam() } catch (_: Exception) {}
        routeRejection = null
        success(Status(State.empty))
    }

    /**
     * Forget only while nothing waits for Link: for a person who was told nothing is
     * waiting. The check and the erase share the locks receipts take, in the order
     * the rest of the gateway takes them. Null when something now waits or the
     * check fails, so the person can be asked again.
     */
    @Synchronized fun forgetIfNothingWaits(journal: SmsJournal): Status? = try {
        if (!evidence.unlocked()) null else synchronized(store) {
            val pair = store.read() ?: return@synchronized forget()
            journal.ifNothingWaiting(pair) { forget() }
        }
    } catch (_: Exception) { null }

    @Synchronized fun claim(raw: ByteArray, subscription: Int): Status = guarded {
        val epoch = generation.get()
        check(store.read() == null)
        val invitation = decode<Invitation>(raw)?.takeIf { it.current(wallSeconds()) }
            ?: return@guarded Status(State.invalidInvite)
        if (subscription !in 0 until Int.MAX_VALUE || evidence.selection(subscription) != Selection.matched) {
            return@guarded Status(State.missingSim)
        }
        val pair = Pairing(invitation.host, invitation.port, invitation.pin, Claim(token(), token()), subscription, true, false)
        // A new pairing starts with an empty missed-call queue: no call from before it goes to its Link.
        try { evidence.clearMissed() } catch (_: Exception) {}
        store.write(pair, first = true)
        routeRejection = null
        if (generation.get() != epoch || !online()) return@guarded failure(pair)
        // The name is for the owner's confirmation only. It is sent once and never saved.
        val name = try { pixelName(evidence.deviceName()) } catch (_: RuntimeException) { null }
        val reply = post(pair, CLAIM_PATH, invitation.invite, encode(ClaimRequest(pair.claim, name)))
        when {
            reply?.status == 401 -> reject()
            reply?.status == 202 && generation.get() == epoch -> pending(pair)
            else -> failure(pair) // A lost claim response is recovered only by polling.
        }
    }

    private fun reject(changed: Boolean = false): Status {
        disconnect()
        acknowledged = null
        store.erase()
        try { evidence.clearCalls() } catch (_: Exception) {}
        try { evidence.clearSpam() } catch (_: Exception) {}
        return success(Status(if (changed) State.changed else State.rejected))
    }

    /** The SMS worker may outlive its poll or even the pairing. A fresh poll for
     * the same binding cannot undo rejection. A new binding must stay untouched. */
    private fun rejectRoute(pair: Pairing) {
        // Fence queued calls immediately, even if a voice request holds the
        // gateway monitor. Release the store before waiting for that monitor.
        synchronized(store) {
            if (!store.owns(pair)) return
            disconnect()
        }
        synchronized(this) {
            synchronized(store) {
                if (!store.owns(pair)) return
                routeRejection = try { reject(pair.changed) } catch (_: Exception) { Status(State.storageError) }
                // Wake the owner before it can read an empty store and silently stop.
                onRouteRejection()
            }
        }
    }

    /** A locked screen pauses nothing: only the home network counts. */
    private fun online() = evidence.localNetwork()

    private fun post(pair: Pairing, path: String, bearer: String, body: ByteArray): Reply? = try {
        if (online()) transport.post(pair, path, bearer, body).also { noReply = null }
        else null.also { noReply = NoReply.noAnswer }
    } catch (e: Exception) {
        // The pin check fails inside the TLS handshake: its CertificateException is in the causes.
        noReply = if (generateSequence(e as Throwable) { it.cause }.take(8).any { it is CertificateException }) NoReply.notLink
            else NoReply.noAnswer
        null
    }

    /**
     * One exchange with Link. Calls arriving meanwhile still meet the last acknowledgement through
     * [stillAdmitted]: it stays until this poll has a fresh one, which replaces it in one write. A
     * definite loss found on the way (no pairing, a changed SIM, offline, a new generation, Link's
     * refusal, a challenge with calls off, fresh evidence that narrows a route) closes it at once, and
     * a SIM missing or uncertain at the start closes calls before anything else is done.
     */
    @Synchronized fun poll(automaticOnly: Boolean = false): Status = guarded(keep = true) { previous ->
        // Deliver the terminal state locally, even when Link has gone away.
        routeRejection?.let {
            routeRejection = null
            return@guarded it
        }
        val epoch = generation.get()
        val resetAt = resetEpoch.get()
        if (resetAt >= 0L && epoch >= resetAt) {
            resetEpoch.compareAndSet(resetAt, -1L)
            retry = 1_000L
        }
        val saved = store.read() ?: return@guarded success(Status(State.empty))
        if (automaticOnly && (!store.options().automatic || saved.pending || saved.changed)) {
            return@guarded Status(State.empty)
        }
        val start = elapsed()
        // Record a known change before contacting Link, even if the poll never reaches it. A SIM that
        // isn't the paired one for certain admits no call while the poll goes on.
        val pair = checkSelection(saved)
        // What can't hold whatever Link answers goes now: the poll's round trips take a while.
        if (previous != null && !holds(previous, pair)) acknowledged = null
        // A suspected spam label due now rides on this exchange. Whatever ends it unsettled tries again.
        val spam = try { evidence.takeSpam() } catch (_: Exception) { null }
        try {
            exchange(epoch, start, pair, previous, automaticOnly, spam)
        } finally {
            spam?.settle(SpamOutcome.retry)
        }
    }

    /** One poll and the report for its challenge, under the gateway's lock. [spam] goes only to a Link that lists it. */
    private fun exchange(epoch: Long, start: Long, checked: Pairing, previous: Acknowledged?, automaticOnly: Boolean,
                         spam: SpamTry?): Status {
        var pair = checked
        val credential = pair.claim.credential
        val reply = post(pair, POLL_PATH, credential, encode(Poll(pair.claim.binding)))
        // A 202 poll means no pairing at Link, like 401: the label goes (contract README, "When Gateway sends it").
        if (reply?.status != 200) spam?.settle(if (reply?.status == 202) SpamOutcome.refused else spamOutcome(reply?.status))
        if (reply?.status == 401) return reject(pair.changed)
        if (generation.get() != epoch || !online()) return failure(pair)
        if (reply?.status == 202 && pair.pending) return pending(pair)
        if (reply?.status != 200) return failure(pair)
        val challenge = decode<Challenge>(reply.body) ?: return failure(pair)
        linkTakesSpam = SPAM_FIELD in reply.accepts
        mediaSignals = MEDIA_FEATURE in reply.accepts
        // Link's own switch is off now: no call meets the old acknowledgement any more.
        if (!challenge.enabled.calls) closeCalls()
        // Before the report, so it says what this Pixel applies now. Never a route's evidence.
        challenge.chargeLimit?.let { try { evidence.chargeLimit(it) } catch (_: Exception) {} }
        // Link's command: each id runs once, off this lock. One answered at once goes in this report.
        challenge.command?.let { try { evidence.command(it) } catch (_: Exception) {} }
        val sample = if (pair.changed) Readiness(Selection.changed) else evidence.sample(pair.subscription)
        // Fresh evidence narrows the old acknowledgement at once, like routes(); a loss ends it.
        acknowledged?.let { acknowledged = narrowed(it, pair, sample) }
        if (sample.selection == Selection.changed && !pair.changed) {
            acknowledged = null
            pair = store.invalidate(pair.confirmed())
        } else if (pair.pending && !pair.changed) {
            pair = pair.confirmed()
            store.write(pair)
        }
        val observation = if (automaticOnly && challenge.enabled.calls && challenge.enabled.sms && !pair.changed) {
            val continued = previous != null && previous.observed && previous.generation == epoch &&
                previous.binding == pair.claim.binding && previous.accepted.calls && previous.accepted.sms &&
                elapsed() - previous.start in 0 until REPORT_MILLIS
            try { evidence.observation(continued) } catch (_: RuntimeException) { null }
        } else null
        // The label only for a Link that lists it; an older one would refuse the report. Not for a changed SIM.
        val carried = spam?.takeIf { SPAM_FIELD in reply.accepts && !pair.changed }
        if (spam != null && carried == null) spam.settle(if (pair.changed) SpamOutcome.refused else SpamOutcome.notAccepted)
        // Diagnostic only, and only for a Link that decodes each field: an older one would refuse the report.
        val clock = if (CLOCK_FIELD in reply.accepts) try { evidence.clock() } catch (_: Exception) { null } else null
        // Never beside the label: a queued call waits for the next report.
        val call = if (carried == null && CALL_FIELD in reply.accepts) try {
            evidence.pendingCall()?.let { if (mediaSignals) it else it.withoutFault() }
                ?.let { if (FLOW_FIELD in reply.accepts) it else it.withoutFlow() }
        } catch (_: Exception) { null } else null
        // Only for the verified selected SIM, sampled now, after the challenge.
        val radio = if (RADIO_FIELD in reply.accepts && sample.selection == Selection.matched && !pair.changed) {
            try { evidence.radio(pair.subscription) } catch (_: Exception) { null }
        } else null
        val battery = if (BATTERY_FIELD in reply.accepts) try { evidence.batteryState() } catch (_: Exception) { null } else null
        val command = if (COMMAND_FIELD in reply.accepts) try { evidence.commandResult() } catch (_: Exception) { null } else null
        val missed = if (MISSED_FIELD in reply.accepts) try { evidence.pendingMissed() } catch (_: Exception) { null } else null
        if (generation.get() != epoch || elapsed() - start !in 0 until REPORT_MILLIS) return failure(pair)
        val wanted = challenge.management?.takeIf {
            MANAGEMENT in reply.accepts && sample.selection == Selection.matched && !pair.changed
        }
        val management = wanted?.let { runCatching { evidence.management(it) }.getOrNull() }
        // Leave out management first, then battery, then radio (the next
        // report brings them again), then the call's flow counters, with radio again if it then fits,
        // and last the call itself, which waits for the next report. A command's outcome and the spam
        // label always stay. A missed call stays beside them, last; only if even the shortest report
        // can't hold it does it wait for the next report, and the rest is fitted again without it.
        fun fitted(missed: MissedCall?): Pair<Report, ByteArray> {
            var report = sample.report(challenge.nonce, observation, version, clock, call, radio, battery, command,
                carried?.spam, missed, management)
            var body = encode(report)
            if (body.size > MAX_BYTES && management != null) {
                report = sample.report(challenge.nonce, observation, version, clock, call, radio, battery, command,
                    carried?.spam, missed)
                body = encode(report)
            }
            for ((shorter, sampled) in listOf(call to radio, call to null, call?.withoutFlow() to radio,
                call?.withoutFlow() to null, null to radio, null to null)) {
                if (body.size <= MAX_BYTES) break
                report = sample.report(challenge.nonce, observation, version, clock, shorter, sampled, command = command,
                    spam = carried?.spam, missed = missed)
                body = encode(report)
            }
            return report to body
        }
        var (report, body) = fitted(missed)
        if (body.size > MAX_BYTES && missed != null) fitted(null).let { report = it.first; body = it.second }
        // Only the call and the missed call this report carries count as delivered.
        val sent = report.call
        val sentMissed = report.missed
        val result = post(pair, REPORT_PATH, credential, body)
        carried?.settle(spamOutcome(result?.status))
        if (result?.status == 401) return reject(pair.changed)
        // What Link's answer means for calls is applied first, and only then is what the report carried
        // marked delivered: those marks write preferences, and an arriving call must never meet the old
        // acknowledgement while they do.
        fun delivered() {
            sent?.let { try { evidence.acknowledgeCall(it.seq) } catch (_: Exception) {} }
            // Beside a label, the label is what a 400 refused: the outcome and the missed call go again
            // in the next report.
            if (result?.status != 200 && carried != null) return
            command?.let { try { evidence.commandReported(it.id) } catch (_: Exception) {} }
            sentMissed?.let { try { evidence.acknowledgeMissed(it.seq) } catch (_: Exception) {} }
        }
        if (result?.status != 200 || generation.get() != epoch || pair.changed) {
            // Drop a refused call payload or outcome so it cannot poison subsequent polls and keep routes off.
            try { return failure(pair) } finally { if (result?.status == 400) delivered() }
        }
        try {
            val routes = decode<Routes>(result.body) ?: return failure(pair)
            val age = elapsed() - start
            if (age !in 0 until REPORT_MILLIS) return failure(pair)
            val accepted = routes.intersect(challenge.eligible(true, report, age))
            acknowledged = Acknowledged(epoch, start, challenge, accepted, pair.claim.binding, observed = observation != null)
            val current = routes()
            if (acknowledged == null) return failure()
            wanted?.let { runCatching { evidence.manage(it, pair) } }
            return success(Status(State.paired, sample, challenge.enabled, current))
        } finally { delivered() }
    }

    // ---- Updates (contract README, "Updates") ---------------------------------------------
    // Off the poll's lock: a download takes minutes. Neither request changes routes, the pairing or
    // the setup's failure card: the poll alone decides those.

    /** The confirmed pairing, or null. Never a claim waiting for the owner or one for a changed SIM. */
    private fun confirmed(): Pairing? = try { store.read()?.takeIf { !it.pending && !it.changed } } catch (_: Exception) { null }

    /** Link's published Gateway release, asked with the pairing's credential and binding. */
    override fun release(): Offer {
        val pair = confirmed() ?: return Offer.Unpaired
        if (!online()) return Offer.Failed
        val reply = try {
            transport.post(pair, RELEASE_PATH, pair.claim.credential, encode(Poll(pair.claim.binding)))
        } catch (_: Exception) { return Offer.Failed }
        return when (reply.status) {
            200 -> decode<Release>(reply.body)?.let(Offer::Available) ?: Offer.Failed
            404 -> Offer.None
            401 -> Offer.Unpaired
            else -> Offer.Failed
        }
    }

    /** Streams [release]'s APK into [sink]. [Fetch.done] only after exactly its size in bytes. */
    override fun download(release: Release, sink: OutputStream, progress: (Long) -> Unit): Fetch {
        val pair = confirmed() ?: return Fetch.unpaired
        if (!online()) return Fetch.failed
        val status = try {
            transport.download(pair, pair.claim.credential, encode(Download(pair.claim.binding, release.sha256)),
                release.sizeBytes, sink, progress)
        } catch (_: Exception) { return Fetch.failed }
        return when (status) {
            200 -> Fetch.done
            409 -> Fetch.changed
            404 -> Fetch.none
            401 -> Fetch.unpaired
            else -> Fetch.failed
        }
    }

    // ---- Remote control (contract README, "The logs upload") -----------------------------
    // Off the poll's lock, like the updates: the poll that carried send_logs may still be reporting.

    /**
     * Uploads the newest of [lines] that fit after Link's send_logs command. True only when Link took
     * them (202). Changes no route, the pairing or the setup's failure card.
     */
    fun uploadLogs(lines: List<LogLine>): Boolean {
        val pair = confirmed() ?: return false
        if (!online()) return false
        val logs = Logs.fitting(pair.claim.binding, version, lines) ?: return false
        return try {
            transport.post(pair, LOGS_PATH, pair.claim.credential, encode(logs)).status == 202
        } catch (_: Exception) { false }
    }

    /**
     * Recheck before each use. A loss can close a route but never open one. The acknowledgement stays
     * while the evidence is sampled, so a call arriving meanwhile still meets it; whatever the sample
     * or the checks around it take away goes in one write, and a definite loss clears it at once.
     */
    @Synchronized fun routes(): Routes {
        val ack = acknowledged ?: return Routes.OFF
        fun lost(): Routes {
            acknowledged = null
            return Routes.OFF
        }
        return try {
            if (generation.get() != ack.generation || !online()) return lost()
            val pair = store.read() ?: return lost()
            if (pair.pending || pair.changed || pair.claim.binding != ack.binding) return lost()
            val fresh = evidence.sample(pair.subscription)
            if (fresh.selection == Selection.changed) {
                acknowledged = null
                store.invalidate(pair)
                return Routes.OFF
            }
            val next = narrowed(ack, pair, fresh) ?: return lost()
            acknowledged = next
            next.accepted
        } catch (_: Exception) { lost() }
    }

    internal companion object {
        /** Max pending outgoing results + incoming receipts uploaded per exchangeSms() run. */
        const val SMS_PENDING_BATCH_LIMIT = 8
    }
}
