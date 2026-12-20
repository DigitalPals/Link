// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import android.telecom.PhoneAccountHandle
import nl.digitalpals.link.gateway.contract.Presentation
import nl.digitalpals.link.gateway.contract.incomingCaller
import nl.digitalpals.link.gateway.contract.dialTarget
import android.telephony.TelephonyManager
import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.Party
import io.github.sparkcyf.voicesipagent.voice.redactNumber
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executor
import nl.digitalpals.link.gateway.IncomingCalls
import nl.digitalpals.link.gateway.Unforwarded
import nl.digitalpals.link.gateway.contract.MAX_MISSED_RING_MS
import nl.digitalpals.link.gateway.contract.MissedEnd

/**
 * The phone's cellular line as a [CallEndpoint], driven through the companion InCallService.
 *
 * Only calls this endpoint owns are touched: inbound calls offered to the gateway, and outbound
 * calls it placed itself. Calls the user dials by hand, or that arrive while such a call is in
 * progress, are left to the stock phone app.
 *
 * Legs carry the logical SIM slot as [CallLeg.line]. Outbound calls are always placed on an
 * explicit SIM account: the requested slot, else [defaultSlot] (see [DefaultSim]). A missing
 * slot is refused rather than letting Telecom ask the user, pick a SIM or fall back to another.
 * Incoming calls on slots in [inboundExcluded] are left to the phone app.
 *
 * An incoming call left for a reason that can pass ([Unforwarded.passing]: calling not ready or not
 * admitted yet, no handler yet, not ringing yet, the bridge refusing before it dialed Link) is offered
 * again while it still rings, untouched, within [REOFFER_WINDOW_MS] of its arrival and at most
 * [MAX_OFFERS] times (the bridge turning it away while it finishes its last call doesn't count); every
 * admission check applies again each time. What became of each incoming call
 * Link never took goes to [calls], with fixed words only.
 */
class CellularEndpoint(
    context: Context,
    internal val audioOpener: CallAudioOpener,
    private val logger: (String) -> Unit,
    private val main: Handler = Handler(Looper.getMainLooper()),
    internal val audioExecutor: Executor = CellularLeg.audioExecutor,
    val sims: SimSlots = SystemSimSlots(context.applicationContext),
    /** Read at each placement without a requested slot. */
    private val defaultSlot: () -> Int = { DefaultSim.SYSTEM },
    /** Slots whose incoming calls stay with the phone app; read at each incoming call. */
    private val inboundExcluded: () -> Set<Int> = { emptySet() },
    internal val subscription: Int? = null,
    private val admitted: () -> Boolean = { true },
    internal val audioMode: AudioModeMonitor = SystemAudioModeMonitor(context, main),
    /**
     * [admitted] without anything that may block: cached state only, never a call to the helper. Used
     * when a waiting call is looked at again; the bridge's own check still asks the helper before it
     * dials, and [admitted] still decides an arriving call and each answer.
     */
    private val admissible: () -> Boolean = admitted,
    /** Fixed-word notes and the incoming calls Link never took. */
    private val calls: IncomingCalls = IncomingCalls.NONE,
) : CallEndpoint {
    override val name = "cellular"

    private val app = context.applicationContext
    private val telecom = app.getSystemService(TelecomManager::class.java)
    private val telephony = app.getSystemService(TelephonyManager::class.java)
    private val statusListeners = CopyOnWriteArrayList<EndpointStatusListener>()
    private val ids = AtomicInteger(1)
    @Volatile private var handler: IncomingCallHandler? = null

    /** Legs we own, keyed by Telecom call. Main thread only. */
    private val legs = HashMap<Call, CellularLeg>()
    private val observed = LinkedHashMap<Call, Call.Callback>()
    private val rejectedWaiting = mutableSetOf<Call>()
    /**
     * Calls that were live while Telecom had another (ringing, waiting, active or held): a suspected
     * spam label never names them ([ringingInbound]), whatever happens next. Main thread. An incoming
     * call's [Track.crowded] keeps the mark for the next endpoint too.
     */
    private val crowded = mutableSetOf<Call>()
    // An audio failure ends the SIP leg immediately. Telecom can keep the call alive.
    private val mute = MuteLease<Call, GatewayInCallService>(
        { it.microphoneMuted }, { svc, value -> svc.setMuted(value) })
    @Volatile private var closed = false
    @Volatile var hasCalls = false; private set
    /** The re-offer timer: runs every [REOFFER_TICK_MS] only while this endpoint keeps a waiting call. Main thread. */
    private var ticking = false
    private val tick = Runnable {
        ticking = false
        if (!closed) {
            reconsiderAll()
            scheduleTick()
        }
    }
    var onCallsChanged: ((CallSnapshot) -> Unit)? = null

    /** Only the placing endpoint can finish or cancel this dial. Main thread only. */
    private val pending: Pending? get() = placement?.takeIf { it.owner === this }

    private class Pending(val owner: CellularEndpoint, val leg: CellularLeg, val digits: String,
                          val atMs: Long, val slot: Int?, val account: PhoneAccountHandle)

    private fun selectedAccount() = sims.active().singleOrNull { it.subId == subscription }?.account
    private fun isAdmitted() = runCatching { admitted() }.getOrDefault(false)
    private fun isAdmissible() = runCatching { admissible() }.getOrDefault(false)
    private fun note(line: String) {
        runCatching { calls.note(line) }
    }
    /**
     * Main thread: [isEmergencyNumber] for an incoming call. A check that fails counts as an emergency number
     * and is noted with fixed words, never the number, so a call left to the phone app for it can be found.
     */
    private fun incomingEmergency(number: String): Boolean = try {
        telephony.isEmergencyNumber(number)
    } catch (_: Exception) {
        note("call emergency check=failed")
        true
    }
    internal fun mayAnswer(c: Call) = isAdmitted() && (subscription == null ||
        (c.details.accountHandle != null && c.details.accountHandle == selectedAccount()))

    @Volatile override var status = EndpointStatus(false, "companion not configured")
        private set

    init {
        active.set(this)
        if (service != null) main.post { service?.let(::observeExisting) }
    }

    fun close() {
        closed = true
        active.compareAndSet(this, null)
        main.post { clearCalls("endpoint closed") }
    }

    internal fun log(msg: String) = logger(msg)

    /** Readiness is decided by the privileged health check (companion override etc.). */
    fun setReadiness(ready: Boolean, detail: String) {
        val s = EndpointStatus(ready, detail)
        if (s == status) return
        status = s
        statusListeners.forEach { it.onStatusChanged(this, s) }
        if (!ready) main.post {
            if (!status.ready) (legs.values + listOfNotNull(pending?.leg)).forEach {
                it.abortAudio("gateway unavailable: $detail")
            }
        } else main.post { reconsiderAll() }
    }

    override fun setIncomingCallHandler(handler: IncomingCallHandler?) {
        this.handler = handler
        if (handler != null) main.post { reconsiderAll() }
    }

    override fun addStatusListener(listener: EndpointStatusListener) {
        statusListeners.addIfAbsent(listener)
    }

    override fun removeStatusListener(listener: EndpointStatusListener) {
        statusListeners.remove(listener)
    }

    fun isEmergencyNumber(number: String): Boolean = try {
        telephony.isEmergencyNumber(number)
    } catch (e: Exception) {
        // Fail closed: if we cannot tell, treat it as emergency and refuse to dial.
        true
    }

    override fun dial(target: String, caller: Party, line: Int?): CallLeg {
        val leg = CellularLeg("c${ids.getAndIncrement()}", LegDirection.OUTBOUND, Party(target), target, line, this, main)
        val digits = target.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        when {
            subscription != null && (line != null || !dialTarget(target)) -> leg.failPlacement(HangupCause.FORBIDDEN)
            digits.isEmpty() -> leg.failPlacement(HangupCause.NOT_FOUND)
            isEmergencyNumber(digits) -> {
                log("refusing emergency number from gateway")
                leg.failPlacement(HangupCause.FORBIDDEN)
            }
            app.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED -> {
                log("CALL_PHONE not granted")
                leg.failPlacement(HangupCause.INTERNAL_ERROR)
            }
            else -> main.post { place(leg, digits) }
        }
        return leg
    }

    private fun place(leg: CellularLeg, digits: String) {
        if (leg.stopping) return
        if (closed) { leg.failPlacement(HangupCause.UNAVAILABLE); return }
        if (!status.ready) { leg.failPlacement(HangupCause.UNAVAILABLE); return }
        // Permission can be revoked between dial() and this main-thread placement.
        if (app.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            leg.failPlacement(HangupCause.FORBIDDEN)
            return
        }
        if (hasCalls || placement != null) {
            log("line busy with a non-gateway call")
            leg.failPlacement(HangupCause.BUSY)
            return
        }
        if (subscription != null) {
            val occupied = runCatching { telecom.isInCall }.getOrNull()
            if (occupied != false || !isAdmitted()) {
                leg.failPlacement(if (occupied == true) HangupCause.BUSY else HangupCause.UNAVAILABLE)
                return
            }
        }
        val slot = if (subscription == null) leg.line ?: defaultSlot() else DefaultSim.REFUSE
        val account = (if (subscription != null) selectedAccount() else when (slot) {
            DefaultSim.SYSTEM -> sims.defaultAccount()
            DefaultSim.REFUSE -> null
            else -> sims.accountFor(slot)
        }) ?: run {
            log(when (slot) {
                DefaultSim.SYSTEM -> "no slot requested and Android has no default SIM for calls"
                DefaultSim.REFUSE -> "no slot requested; the outbound default is set to refuse"
                else -> "no active SIM in slot $slot"
            })
            leg.failPlacement(HangupCause.UNAVAILABLE)
            return
        }
        val placedSlot = sims.slotOf(account)
        val p = Pending(this, leg, digits, SystemClock.elapsedRealtime(), placedSlot, account)
        placement = p
        reportCalls()
        try {
            val extras = Bundle()
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
            telecom.placeCall(Uri.fromParts("tel", digits, null), extras)
            log("placeCall ${redactNumber(digits)} on slot ${placedSlot ?: "?"} (leg ${leg.id})")
        } catch (e: SecurityException) {
            placement = null
            reportCalls()
            log("placeCall permission denied")
            leg.failPlacement(HangupCause.FORBIDDEN)
            return
        } catch (e: Exception) {
            placement = null
            reportCalls()
            log("placeCall failed")
            leg.failPlacement(HangupCause.NETWORK_ERROR)
            return
        }
        main.postDelayed({
            if (placement === p) {
                placement = null
                reportCalls()
                log("leg ${leg.id}: Telecom never reported the call")
                leg.failPlacement(HangupCause.NETWORK_ERROR)
            }
        }, PLACEMENT_TIMEOUT_MS)
    }

    // ------------------------------------------------------------ InCallService callbacks (main thread)

    /** Watches a call this endpoint observes: keeps routing safe and looks again at a waiting call. */
    private fun watcher() = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            if (observed[call] !== this) return
            tracks[call]?.takeIf { it.owner === this@CellularEndpoint }?.observe(state, clock())
            if (state == Call.STATE_DISCONNECTED) releaseMute(call)
            reconcileCalls(); reportCalls()
            reconsider(call)
        }
        override fun onDetailsChanged(call: Call, details: Call.Details) {
            if (observed[call] !== this) return
            lateNumber(call)
            reconcileCalls(); reportCalls()
            reconsider(call)
        }
    }

    /**
     * Main thread: Telecom filled in or changed [call]'s number. An emergency number, or one it can't check,
     * is latched at once, whatever the call waits for: an offer the bridge hasn't dialed Link for is taken
     * back, the call left ringing untouched, and the call is never offered again or told. One Link was
     * already dialed for stays Link's, still never told.
     */
    private fun lateNumber(call: Call) {
        val track = tracks[call]?.takeIf { it.owner === this && !it.emergency } ?: return
        val number = call.details?.handle?.schemeSpecificPart.orEmpty()
        if (number.isEmpty() || !incomingEmergency(number)) return
        track.emergency = true
        val leg = track.leg?.takeIf { legs[call] === it }
        // Withdrawn: its end leaves the call for good (onLegEnded). Dialed already: nothing more to do here.
        if (leg != null) leg.withdraw("emergency number") else leave(call, track, Unforwarded.emergency)
    }

    /**
     * Observe calls already live in Telecom after a crash or restart without claiming them. Only a call
     * this process saw arrive while no endpoint could take it ([Track]), still ringing untouched within
     * its window and never dialed to Link, is adopted and offered; every other one stays foreign.
     */
    private fun observeExisting(source: GatewayInCallService, except: Call? = null) {
        if (closed || source !== service) return
        val adopted = mutableListOf<Call>()
        source.calls.orEmpty().toList().forEach { call ->
            if (call === except || observed.containsKey(call) || call.telecomState == Call.STATE_DISCONNECTED) return@forEach
            val track = tracks[call]
            // A closing endpoint's call is free too once it has no offer in flight: its cleanup may not have run yet.
            val free = track != null && (track.owner == null || track.owner?.closed == true && track.leg == null)
            if (track != null && free && track.service === source && adoptable(call, track)) {
                unwatchTrack(call, track)
                track.owner = this
                track.deferred = true
                track.observe(call.telecomState, clock())
                adopted += call
            }
            val watcher = watcher()
            observed[call] = watcher
            call.registerCallback(watcher, main)
        }
        if (except == null) { reconcileCalls(); reportCalls() }
        for (call in adopted) {
            note("call adopted reason=${(tracks[call]?.reason ?: Unforwarded.no_endpoint).name}")
            // Looked at once the arriving call (if any) is in place, so neither can pass the other.
            if (except == null) reconsider(call)
        }
        scheduleTick()
    }

    internal fun onCallAdded(source: GatewayInCallService, call: Call) {
        if (source !== service || observed.containsKey(call)) return
        if (closed) {
            cancelAfterClose(call)
            // The next endpoint may still offer it while it rings.
            arrived(source, call, { main }, Unforwarded.endpoint_closed)
            // Calls come here only while this closed endpoint still owns a placement: the running one
            // observes this call too, and may adopt it.
            active.get()?.takeIf { it !== this }?.let { next -> next.main.post { next.observeExisting(source) } }
            return
        }
        observeExisting(source, except = call)
        val watcher = watcher()
        observed[call] = watcher
        call.registerCallback(watcher, main)
        hasCalls = true
        val details = call.details
        val number = details.handle?.schemeSpecificPart.orEmpty()
        when (details.callDirection) {
            Call.Details.DIRECTION_OUTGOING -> {
                val match = pending?.takeIf {
                    isCellular(call) && if (subscription == null) sameNumber(it.digits, number)
                    else number == it.digits
                }
                if (match == null) {
                    log("ignoring user-placed outgoing call")
                    reconcileCalls(); reportCalls()
                    return
                }
                placement = null
                if (subscription != null && (match.account != details.accountHandle || match.account != selectedAccount())) {
                    match.leg.failPlacement(HangupCause.UNAVAILABLE)
                    call.disconnect()
                    reportCalls()
                    return
                }
                if (!match.leg.stopping) legs[call] = match.leg
                match.leg.bind(call)
                val slot = sims.slotOf(details.accountHandle)
                if (slot != match.slot) {
                    // Never bridge a call on a SIM the PBX did not ask for.
                    log("leg ${match.leg.id} placed on slot ${slot ?: "?"} instead of ${match.slot}")
                    match.leg.hangup(HangupCause.UNAVAILABLE)
                }
            }
            Call.Details.DIRECTION_INCOMING -> {
                val track = tracks[call] ?: Track(source, clock()).also {
                    it.beside = if (legs.isNotEmpty() || pending != null) Unforwarded.line_busy else besideAnother(source, call)
                    tracks[call] = it
                }
                unwatchTrack(call, track)
                track.owner = this
                track.observe(call.telecomState, clock())
                if (consider(call, track, arriving = true) == Considered.waiting) {
                    reportCalls()
                    return
                }
            }
            else -> log("ignoring call with unknown direction")
        }
        reconcileCalls(); reportCalls()
    }

    // SIP can stop after placeCall returns but before Telecom supplies the
    // Call. A closed endpoint can only cancel its exact original placement.
    private fun cancelAfterClose(call: Call) {
        val p = pending ?: return
        val details = call.details
        if (details.callDirection != Call.Details.DIRECTION_OUTGOING ||
            details.accountHandle != p.account || details.handle?.schemeSpecificPart != p.digits ||
            SystemClock.elapsedRealtime() - p.atMs !in 0 until PLACEMENT_TIMEOUT_MS || !isCellular(call)) return

        placement = null
        if (call.telecomState != Call.STATE_DISCONNECTED && call.telecomState != Call.STATE_DISCONNECTING) {
            runCatching { call.disconnect() }.onFailure { log("late cellular disconnect failed") }
        }
        // The callback can beat the queued clearCalls task. Never bind or
        // open media for this leg, even when Telecom reports it as active.
        p.leg.onServiceLost("endpoint closed")
        reportCalls()
    }

    /** An unknown slot is taken over only while no SIM is excluded. */
    private fun takesInbound(slot: Int?): Boolean {
        val excluded = inboundExcluded()
        return if (slot == null) excluded.isEmpty() else slot !in excluded
    }

    // ------------------------------------------------------------ Incoming admission (main thread)

    private enum class Considered { claimed, left, waiting }

    /**
     * Hands an incoming [call] to the bridge when every admission check passes, else records the first
     * reason it doesn't and keeps the call for another offer while that reason can pass. The same checks
     * apply on every look. [arriving]: its first look, the only one that rejects a waiting call and the
     * only one whose admission check may ask the helper; later looks read cached state only.
     */
    private fun consider(call: Call, track: Track, arriving: Boolean): Considered {
        val details = call.details
        val number = details.handle?.schemeSpecificPart.orEmpty()
        val account = details.accountHandle
        // Fails closed: a number it can't check counts as an emergency number. Asked on every look that
        // knows the number (a late one, an adopted call, the look before an offer), before anything acts
        // on the call, waits for its SIM or counts it as one to report: an emergency call is never
        // declined, offered, kept waiting or told.
        if (track.emergency || number.isNotEmpty() && incomingEmergency(number)) {
            track.emergency = true
            return leave(call, track, Unforwarded.emergency)
        }
        if (subscription != null) {
            val selected = selectedAccount()
            if (selected != null && account != null && account != selected) return leave(call, track, Unforwarded.wrong_sim)
            // A waiting call stays one: left for good, never offered once the SIM resolves.
            if (selected == null || account == null) return leave(call, track, track.beside ?: Unforwarded.sim_unknown)
        }
        if (arriving && subscription != null && (pending != null || legs.isNotEmpty()) &&
            call.telecomState == Call.STATE_RINGING && isCellular(call)) {
            // A waiting call while Link's call holds the line: declined, never offered or reported.
            rejectedWaiting += call
            track.rejected = true
            track.deferred = false
            runCatching { call.reject(false, null) }.onFailure { log("waiting call rejection failed") }
            note("call rejected reason=${Unforwarded.line_busy.name}")
            return Considered.waiting
        }
        val slot = sims.slotOf(account)
        if (!takesInbound(slot)) return leave(call, track, Unforwarded.slot_excluded)
        if (!isCellular(call)) return leave(call, track, Unforwarded.not_cellular)
        // The paired SIM, a SIM call and no emergency number: a call Link should know about if it misses it.
        if (subscription != null) track.verified = this
        // Another call was live when it arrived: a waiting call, never offered, even once that call ends.
        track.beside?.let { return leave(call, track, it) }
        if (legs.isNotEmpty() || pending != null) return leave(call, track, Unforwarded.line_busy)
        if (hasForeignCall(except = call)) return leave(call, track, Unforwarded.foreign_call)
        // Another call still hanging up may still hold the line's sound: offered once it's gone.
        if (observed.keys.any { it !== call && it !in legs && mayCarryAudio(it) }) return leave(call, track, Unforwarded.not_ready)
        val h = handler ?: return leave(call, track, Unforwarded.no_handler)
        if (!status.ready) return leave(call, track, Unforwarded.not_ready)
        if (call.telecomState != Call.STATE_RINGING) return leave(call, track, Unforwarded.not_ringing)
        if (!(if (arriving) isAdmitted() else isAdmissible())) return leave(call, track, Unforwarded.not_admitted)
        if (track.attempts >= MAX_OFFERS) return leave(call, track, track.reason ?: Unforwarded.not_admitted)

        val presentation = when (details.handlePresentation) {
            TelecomManager.PRESENTATION_ALLOWED -> Presentation.allowed
            TelecomManager.PRESENTATION_RESTRICTED -> Presentation.restricted
            else -> Presentation.unavailable
        }
        val caller = if (subscription == null) Party(number.ifEmpty { null }, details.callerDisplayName)
            else Party(incomingCaller(presentation, number))
        val leg = CellularLeg("c${ids.getAndIncrement()}", LegDirection.INBOUND,
            caller, null, slot.takeIf { subscription == null }, this, main)
        // An offer again after the busy bridge turned the last one away: the same attempt, noted once.
        val repeat = track.busy
        track.busy = false
        track.attempts++
        track.deferred = false
        // Whatever ends this offer is noted afresh.
        if (!repeat) track.noted = null
        track.leg = leg
        track.offer = leg
        offers[call] = WeakReference(leg)
        legs[call] = leg
        leg.bind(call)
        log("incoming cellular call ${redactNumber(number)} on slot ${slot ?: "?"} -> gateway (leg ${leg.id})")
        if (!repeat) note("call offered attempt=${track.attempts}")
        h.onIncomingCall(leg)
        return Considered.claimed
    }

    /** Leaves [call] to the phone app for [reason]: for now while it can pass, else for good. */
    private fun leave(call: Call, track: Track, reason: Unforwarded): Considered {
        val again = mayOfferAgain(call, track, reason)
        track.reason = reason
        // Anything else between two offers makes the next one a new attempt, noted as such.
        if (reason != Unforwarded.bridge_busy) track.busy = false
        if (track.noted != reason || track.notedWaiting != again) noted(track, reason, again)
        track.deferred = again
        if (again) {
            // Calling may be a poll away: ask for one now, once per call.
            if (!track.nudged && (reason == Unforwarded.not_admitted || reason == Unforwarded.not_ready ||
                    reason == Unforwarded.bridge_not_ready)) {
                track.nudged = true
                runCatching { calls.waiting() }
            }
            scheduleTick()
        }
        return Considered.left
    }

    /** Notes that [track]'s call waits for [reason] to pass ([waiting]), or is left for it for good. */
    private fun noted(track: Track, reason: Unforwarded, waiting: Boolean) {
        track.noted = reason
        track.notedWaiting = waiting
        note(if (waiting) "call waiting reason=${reason.name}" else "call left reason=${reason.name}")
    }

    /**
     * Whether [call] may be offered again after [reason]: a reason that can pass, a call still ringing
     * (or about to) that nobody touched, never dialed to Link, within its window and attempts.
     */
    private fun mayOfferAgain(call: Call, track: Track, reason: Unforwarded): Boolean =
        !closed && track.owner === this && adoptable(call, track, reason)

    /** Main thread: looks again at a waiting call after something it waits for may have changed. */
    private fun reconsider(call: Call) {
        val track = tracks[call] ?: return
        if (!track.deferred || track.owner !== this || legs.containsKey(call)) return
        val reason = track.reason ?: Unforwarded.not_ready
        if (!mayOfferAgain(call, track, reason)) {
            track.deferred = false
            noted(track, reason, waiting = false)
            return
        }
        if (clock() - track.holdUntilMs < 0) return
        if (consider(call, track, arriving = false) == Considered.claimed) { reconcileCalls(); reportCalls() }
    }

    private fun reconsiderAll() {
        if (closed) return
        ownTracks().filter { it.second.deferred }.forEach { reconsider(it.first) }
    }

    /** This endpoint's tracks as pairs, copied before anything acts on them (see [snapshot]). */
    private fun ownTracks() = snapshot().filter { it.second.owner === this }

    private fun scheduleTick() {
        if (closed || ticking || tracks.values.none { it.owner === this && it.deferred }) return
        ticking = true
        main.postDelayed(tick, REOFFER_TICK_MS)
    }

    internal fun onCallRemoved(source: GatewayInCallService, call: Call) {
        if (source !== service) return
        observed.remove(call)?.let { runCatching { call.unregisterCallback(it) } }
        rejectedWaiting.remove(call)
        crowded.remove(call)
        legs.remove(call)?.onRemoved()
        releaseMute(call)
        finishTrack(call)
        reportCalls()
    }

    internal fun onLegEnded(leg: CellularLeg) {
        legs.entries.removeAll { it.value === leg }
        val call = leg.call
        val track = call?.let { tracks[it] }
        if (call != null && track != null && track.leg === leg) {
            track.leg = null
            track.absorb(leg)
            when {
                leg.taken -> Unit
                // Link was dialed but its side never rang: never offered again. Only the bridge giving up on
                // it, the caller still ringing, leaves a call nobody heard of. Link declining it, or the
                // caller hanging up first, Link already knows of: not reported.
                leg.dialed -> {
                    track.deferred = false
                    if (leg.released && !leg.rejected) {
                        track.reason = Unforwarded.sip_failed
                        noted(track, Unforwarded.sip_failed, waiting = false)
                    }
                }
                // Released still ringing before Link was dialed: offered again after a short pause, unless
                // its number turned out to be an emergency number (taken back for that: left for good).
                leg.released && !leg.rejected -> {
                    val reason = if (track.emergency) Unforwarded.emergency
                        else leg.refusal ?: if (closed) Unforwarded.endpoint_closed else Unforwarded.not_ready
                    // The bridge still finishing its last call: not an attempt. A caller ringing straight
                    // back is offered again for as long as its window lasts, however long the teardown.
                    if (reason == Unforwarded.bridge_busy) {
                        track.attempts--
                        track.busy = true
                    }
                    track.holdUntilMs = clock() + REOFFER_TICK_MS
                    leave(call, track, reason)
                }
                // Ended before Link was dialed, while the bridge still decided (the caller hung up, or it
                // was answered or declined by hand): Link never heard of it.
                !leg.rejected -> {
                    track.deferred = false
                    track.reason = leg.refusal ?: track.reason ?: Unforwarded.bridge_not_ready
                }
            }
        }
        // Keep a cancelled placement match until Telecom reports it or the timeout expires,
        // so a late owned call is disconnected rather than mistaken for a manual call.
        reportCalls()
    }

    /**
     * True if Telecom has a live call we do not own (e.g. the user's own conversation). One already hanging
     * up doesn't count, as for [besideAnother]: a call arriving then waits for it to go, never left for good.
     */
    private fun hasForeignCall(except: Call? = null): Boolean = observed.keys.any {
        it !== except && it !in legs && it.telecomState != Call.STATE_DISCONNECTED &&
            it.telecomState != Call.STATE_DISCONNECTING
    }

    internal fun owns(leg: CellularLeg) = leg.call?.let { legs[it] === leg } == true

    /**
     * An incoming call ringing now, and when Telecom created it (wall clock, 0 when unknown). [leg] is its
     * offer now; [call] names the Telecom call itself, opaque: the same for every offer of it, by any
     * endpoint ([newestOffer], [callOnPixel]).
     */
    class Ringing(val leg: CallLeg, val sinceMillis: Long, val call: Any = leg)

    /**
     * [leg]'s call still rings or is active on the Pixel, also after this endpoint let it go to the
     * phone app. False once Telecom ended it, and for a leg of another kind. Any thread.
     */
    fun onPixel(leg: CallLeg): Boolean = (leg as? CellularLeg)?.call?.let(::callOnPixel) == true

    /**
     * The incoming call ringing now, when it is the only incoming call ringing and this endpoint took
     * it over; null otherwise, and for a ring during which Telecom ever had another call: a waiting
     * caller's notification may still be on show. A suspected spam label names this call (gateway
     * contract README, "Suspected spam"). Main thread only.
     */
    fun ringingInbound(): Ringing? {
        if (closed) return null
        val ringing = observed.keys.filter {
            it.telecomState == Call.STATE_RINGING && it.details.callDirection == Call.Details.DIRECTION_INCOMING
        }
        val call = ringing.singleOrNull()?.takeIf { it !in crowded && tracks[it]?.crowded != true } ?: return null
        val leg = legs[call]?.takeIf { it.direction == LegDirection.INBOUND && !it.stopping } ?: return null
        return Ringing(leg, runCatching { call.details.creationTimeMillis }.getOrDefault(0L), call)
    }

    /** App-controlled service changes wait for all calls; role loss still invalidates readiness. */
    fun setPreferredDialerService(dialer: Boolean) {
        main.post {
            preferDialerService = dialer
            selectManagedService()
        }
    }

    // A rejected call may still report ringing and disconnecting. Keep observing it
    // so an answer or hold immediately invalidates the global cellular audio tap.
    private fun mayCarryAudio(call: Call) = when (call.telecomState) {
        Call.STATE_DISCONNECTED -> false
        Call.STATE_RINGING, Call.STATE_DISCONNECTING -> call !in rejectedWaiting
        else -> true
    }

    internal fun canTap(leg: CellularLeg): Boolean = !closed && !leg.stopping && status.ready && service != null &&
        leg.call?.let { legs[it] === leg && it.telecomState == Call.STATE_ACTIVE && eligible(it) } == true &&
        observed.keys.count(::mayCarryAudio) == 1

    internal fun acquireMute(leg: CellularLeg): Boolean {
        if (!canTap(leg)) return false
        val svc = service ?: return false
        return mute.acquire(leg.call ?: return false, svc)
    }

    // The leg can already be gone by the time Telecom accepts a retry.
    // Retry once, only while observing the very same active call.
    internal fun retryDisconnect(call: Call) {
        val watcher = observed[call] ?: return
        if (call.telecomState != Call.STATE_ACTIVE) return
        main.postDelayed({
            if (observed[call] === watcher && call.telecomState == Call.STATE_ACTIVE) {
                runCatching { call.disconnect() }.onFailure { log("cellular disconnect retry failed") }
            }
        }, 500L)
    }

    private fun releaseMute(call: Call) {
        runCatching { mute.release(call, disconnected = call.telecomState == Call.STATE_DISCONNECTED) }
            .onFailure { log("microphone mute restore failed") }
    }

    private fun reconcileCalls() {
        if (observed.keys.count(::mayCarryAudio) > 1) {
            legs.values.toList().forEach { it.abortAudio("additional call makes telephony routing unsafe") }
        }
        legs.values.toList().filter { it.call?.let(::eligible) != true }.forEach {
            it.abortAudio("call is outside the cellular gateway scope")
        }
    }

    private fun eligible(call: Call) = isCellular(call) &&
        (subscription == null || selectedAccount() == call.details.accountHandle)

    /** Only SIM calls are eligible for the global modem tap. */
    private fun isCellular(call: Call): Boolean = PairedSim.simCall(telecom, call)

    private fun clearCalls(reason: String) {
        main.removeCallbacks(tick)
        ticking = false
        (legs.values + listOfNotNull(pending?.leg)).forEach {
            runCatching { it.onServiceLost(reason) }.onFailure { log("call cleanup failed: ${it.javaClass.simpleName}") }
        }
        legs.clear()
        observed.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
            releaseMute(call)
        }
        observed.clear()
        rejectedWaiting.clear()
        crowded.clear()
        // What still rings stays known: the next endpoint may adopt it, and its end is still reported.
        ownTracks().forEach { (call, track) ->
            track.owner = null
            track.deferred = false
            if (call.telecomState != Call.STATE_DISCONNECTED) watchTrack(call, track, main)
        }
        // Retain cancelled placement matches until their existing timeout or a late call report.
        reportCalls()
    }

    private fun reportCalls() {
        val live = observed.keys.filter { it.telecomState != Call.STATE_DISCONNECTED }
        // Every change of calls ends here: a second call, even for a moment, marks them all.
        if (live.size > 1) {
            crowded += live
            crowd(live)
        }
        hasCalls = live.isNotEmpty() || pending != null
        onCallsChanged?.invoke(CallSnapshot(live.size, live.any { it.telecomState == Call.STATE_RINGING },
            live.count { it in legs }, if (live.isEmpty()) "No cellular call" else
                live.joinToString { if (it in legs) "Gateway call: ${stateLabel(it.telecomState)}" else "Other call: ${stateLabel(it.telecomState)}" }))
    }

    private fun sameNumber(a: String, b: String): Boolean {
        val da = a.filter(Char::isDigit)
        val db = b.filter(Char::isDigit)
        if (da.isEmpty() || db.isEmpty()) return false
        val n = minOf(da.length, db.length, 8)
        return da.takeLast(n) == db.takeLast(n)
    }

    /**
     * What this process knows of one incoming call from its arrival until Telecom removes it, across
     * endpoints: when it arrived, why it wasn't taken, how often it was offered, how it went. Main
     * thread. Never a number, name or other identifier.
     */
    internal class Track(val service: GatewayInCallService, val firstSeenMs: Long) {
        /** The endpoint looking after it now; null between endpoints. */
        var owner: CellularEndpoint? = null
        /** Waiting to be offered again by [owner]. */
        var deferred = false
        /** The last reason it wasn't taken, and the last one logged, as waiting or left for good. */
        var reason: Unforwarded? = null
        var noted: Unforwarded? = null
        var notedWaiting = false
        /** Offers handed to the bridge, not counting those it turned away as busy ([busy]). */
        var attempts = 0
        /** The bridge turned the last offer away as busy ([Unforwarded.bridge_busy]): the next one repeats it. */
        var busy = false
        /** Not offered again before this monotonic time: the bridge just refused it. */
        var holdUntilMs = Long.MIN_VALUE / 2
        /**
         * Set once an endpoint found it on the paired SIM, a SIM call and no emergency number yet: that
         * endpoint, whose sink tells it and whose check looks at its number again as it ends.
         */
        var verified: CellularEndpoint? = null
        var rang = false
        var answeredAtMs: Long? = null
        var endedAtMs: Long? = null
        var dialed = false
        var taken = false
        /** Rejected on purpose: a waiting call, or the bridge declined it. */
        var rejected = false
        /** Found ringing on a service that took over from another: only told when it ends, never offered. */
        var handedOver = false
        /**
         * Another call was live when it arrived (Link's: [Unforwarded.line_busy], another one:
         * [Unforwarded.foreign_call]): a waiting call, never offered or adopted.
         */
        var beside: Unforwarded? = null
        var emergency = false
        var nudged = false
        /**
         * Live beside another call at some time (see [crowded]): a suspected spam label never names it,
         * also once the next endpoint adopts it.
         */
        var crowded = false
        /** The offer the bridge holds now; null between offers. */
        var leg: CellularLeg? = null
        /** The newest offer, kept after it ends: the one Link was dialed for, if any ([newestOffer]). */
        var offer: CellularLeg? = null
        var watcher: Call.Callback? = null

        fun observe(state: Int, now: Long) {
            when (state) {
                Call.STATE_RINGING -> rang = true
                Call.STATE_ACTIVE, Call.STATE_HOLDING -> if (answeredAtMs == null) answeredAtMs = now
                Call.STATE_DISCONNECTED -> if (endedAtMs == null) endedAtMs = now
            }
        }

        fun absorb(leg: CellularLeg) {
            dialed = dialed || leg.dialed
            taken = taken || leg.taken
            rejected = rejected || leg.rejected
        }
    }

    companion object {
        private const val PLACEMENT_TIMEOUT_MS = 10_000L
        /** A call in these states has left the Pixel. */
        private val ENDED_STATES = setOf(Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED)

        /**
         * Each incoming call's newest offer, for any thread. A call may be offered again (a new leg,
         * perhaps by the next endpoint), but Link is dialed for one offer at most and none follows it:
         * the newest offer is the one whose INVITE a suspected spam label names. Weak both ways; the
         * call's [Track.offer] keeps the leg while Telecom lists the call.
         */
        private val offers: MutableMap<Call, WeakReference<CellularLeg>> = Collections.synchronizedMap(WeakHashMap())

        /** The newest offer of [call] (a [Ringing.call]), whichever endpoint made it; null for none. Any thread. */
        fun newestOffer(call: Any): CallLeg? = (call as? Call)?.let { offers[it]?.get() }

        /**
         * [call] (a [Ringing.call]) still rings or is active on the Pixel, whatever became of its offers.
         * False once Telecom ended it, and for anything else. Any thread.
         */
        fun callOnPixel(call: Any): Boolean =
            (call as? Call)?.let { runCatching { it.telecomState !in ENDED_STATES }.getOrDefault(false) } == true

        /** More than one live call: each one's track is marked [Track.crowded]. Main thread. */
        private fun crowd(live: List<Call>) {
            if (live.size > 1) live.forEach { tracks[it]?.crowded = true }
        }
        /** A waiting call is offered again only this long after it arrived. */
        internal const val REOFFER_WINDOW_MS = 20_000L
        /** How often a waiting call is looked at again, besides the changes that wake it. */
        internal const val REOFFER_TICK_MS = 500L
        /** The most times one call is handed to the bridge, not counting those it turned away as busy. */
        internal const val MAX_OFFERS = 3

        /** Monotonic milliseconds, deep sleep included. Replaced in tests. */
        @Volatile internal var clock: () -> Long = ::safeElapsed

        private fun safeElapsed(): Long =
            try { SystemClock.elapsedRealtime() } catch (_: RuntimeException) { System.nanoTime() / 1_000_000L }

        /** Every incoming call this process saw arrive and Telecom hasn't removed yet. Main thread. */
        private val tracks = IdentityHashMap<Call, Track>()

        /**
         * May be offered (again): incoming, ringing or about to, untouched by hand (never answered or
         * ended), left for a reason that can pass (or none yet), never beside another call, dialed to
         * Link, rejected or an emergency call, within its window and attempts.
         */
        private fun adoptable(call: Call, track: Track, reason: Unforwarded? = track.reason): Boolean {
            val state = call.telecomState
            return call.details?.callDirection == Call.Details.DIRECTION_INCOMING &&
                (state == Call.STATE_NEW || state == Call.STATE_RINGING) &&
                reason?.passing != false && track.beside == null && !track.handedOver &&
                track.answeredAtMs == null && track.endedAtMs == null &&
                !track.dialed && !track.taken && !track.rejected && !track.emergency &&
                track.attempts < MAX_OFFERS && clock() - track.firstSeenMs in 0 until REOFFER_WINDOW_MS
        }

        /** Another call Telecom lists beside [call] that isn't over: [Unforwarded.foreign_call], else null. */
        private fun besideAnother(s: GatewayInCallService, call: Call): Unforwarded? =
            Unforwarded.foreign_call.takeIf {
                runCatching { s.calls.orEmpty() }.getOrDefault(emptyList()).any {
                    it !== call && it.telecomState != Call.STATE_DISCONNECTED && it.telecomState != Call.STATE_DISCONNECTING
                }
            }

        /** Follows a call no endpoint observes now, so its end is still told right. */
        private fun watchTrack(call: Call, track: Track, handler: Handler?) {
            track.observe(call.telecomState, clock())
            if (handler == null || track.watcher != null) return
            val callback = object : Call.Callback() {
                override fun onStateChanged(call: Call, state: Int) {
                    if (tracks[call] === track && track.owner == null) track.observe(state, clock())
                }
                // A number filled in late, an emergency one or one it can't check, is latched at once, as an
                // endpoint does: never forgotten if it goes again before an endpoint looks at the call.
                override fun onDetailsChanged(call: Call, details: Call.Details) {
                    if (tracks[call] === track && track.owner == null && !track.emergency &&
                        emergencyNumber(track.service, details.handle?.schemeSpecificPart.orEmpty())) track.emergency = true
                }
            }
            track.watcher = callback
            runCatching { call.registerCallback(callback, handler) }
        }

        /** [isEmergencyNumber] for a call no endpoint observes, asked through its service. Fails closed. */
        private fun emergencyNumber(s: GatewayInCallService, number: String): Boolean =
            PairedSim.emergencyNumber(runCatching { s.getSystemService(TelephonyManager::class.java) }.getOrNull(), number)

        private fun unwatchTrack(call: Call, track: Track) {
            val callback = track.watcher ?: return
            track.watcher = null
            runCatching { call.unregisterCallback(callback) }
        }

        /**
         * Main thread: an incoming call Telecom added while no endpoint could take it. Remembered, so an
         * endpoint starting while it still rings may offer it. Calls found after a restart have no such
         * record and stay foreign.
         */
        internal fun arrived(s: GatewayInCallService, call: Call, handler: () -> Handler?,
                             reason: Unforwarded = Unforwarded.no_endpoint, handedOver: Boolean = false) {
            if (s !== service || tracks.containsKey(call)) return
            if (call.details?.callDirection != Call.Details.DIRECTION_INCOMING) return
            val state = call.telecomState
            if (state != Call.STATE_NEW && state != Call.STATE_RINGING) return
            val track = Track(s, clock())
            track.reason = reason
            track.beside = besideAnother(s, call)
            track.handedOver = handedOver
            tracks[call] = track
            watchTrack(call, track, runCatching(handler).getOrNull())
        }

        /**
         * The paired SIM while a confirmed pairing exists, set by the app whatever the call side does: a
         * call no endpoint verified is checked against it as it ends, so it is still told.
         */
        @Volatile var paired: PairedSim? = null

        /**
         * Main thread: Telecom removed [call]. Reports it when Link never took a call it should have known
         * of: verified by the endpoint that looked at it, or now against the [paired] SIM. Its number is
         * checked again either way, failing closed: an emergency number filled in late is never told.
         */
        private fun finishTrack(call: Call) {
            val track = tracks.remove(call) ?: return
            unwatchTrack(call, track)
            track.leg?.let(track::absorb)
            if (track.emergency) return
            // Verified earlier, checked again by what the call says now (failing closed): still the paired SIM's
            // account and a SIM call, else it is checked as an unverified call is, against the paired SIM.
            val by = track.verified?.takeIf { runCatching { it.eligible(call) }.getOrDefault(false) }
            val sink = if (by != null) {
                val number = runCatching { call.details?.handle?.schemeSpecificPart.orEmpty() }.getOrNull() ?: return
                if (number.isNotEmpty() && by.isEmergencyNumber(number)) return
                by.calls
            } else paired?.takeIf { it.verifies(call) }?.calls ?: return
            val reason = track.reason ?: return
            if (!track.rang || track.taken || track.rejected) return
            // Dialed to Link: Link knows of it, unless the bridge gave up on it before Link's side rang.
            if (track.dialed && reason != Unforwarded.sip_failed) return
            val now = clock()
            val ended = track.endedAtMs ?: now
            val end = when {
                track.answeredAtMs != null -> MissedEnd.answered
                call.details?.disconnectCause?.code.let { it == DisconnectCause.REJECTED || it == DisconnectCause.LOCAL } ->
                    MissedEnd.declined
                else -> MissedEnd.missed
            }
            val ringMs = ((track.answeredAtMs ?: ended) - track.firstSeenMs).coerceIn(0L, MAX_MISSED_RING_MS)
            runCatching { sink.unforwarded(end, reason, ringMs, ended) }
        }

        /** Drops what this process knew of [s]'s calls: another service, with other Call objects, takes over. */
        private fun dropTracks(s: GatewayInCallService?) {
            if (s == null) return
            snapshot().filter { it.second.service === s }.forEach { (call, track) ->
                unwatchTrack(call, track)
                tracks.remove(call)
            }
        }

        /**
         * Every track as a (call, track) pair, copied before anything acts on them: an [IdentityHashMap]
         * entry reads its table slot when asked, and a removal shifts those slots.
         */
        private fun snapshot(): List<Pair<Call, Track>> = tracks.toList()

        /** The service's onCallAdded: to the endpoint, or remembered while there is none. */
        internal fun callAdded(s: GatewayInCallService, call: Call, handler: () -> Handler?) {
            val endpoint = current
            if (endpoint != null) endpoint.onCallAdded(s, call) else {
                arrived(s, call, handler)
                // No endpoint counts calls now: a second one still marks the incoming call it came beside.
                if (s === service) crowd(runCatching { s.calls.orEmpty() }.getOrDefault(emptyList())
                    .filter { it.telecomState != Call.STATE_DISCONNECTED })
            }
        }

        /**
         * The service's onCallRemoved: to the endpoint, or finished here while there is none. While a closed
         * endpoint still owns a placement, the running one may observe the call too (see [onCallAdded]).
         */
        internal fun callRemoved(s: GatewayInCallService, call: Call) {
            val endpoint = current
            if (endpoint != null) endpoint.onCallRemoved(s, call) else if (s === service) finishTrack(call)
            active.get()?.takeIf { it !== endpoint }?.onCallRemoved(s, call)
        }

        private val active = AtomicReference<CellularEndpoint?>()

        // Telecom callbacks and placements run on the main thread. The single
        // reservation outlives SIP shutdown until the callback or original timeout.
        private var placement: Pending? = null
        internal val current: CellularEndpoint? get() = placement?.owner ?: active.get()

        @Volatile private var service: GatewayInCallService? = null
        private val managedServices = LinkedHashMap<GatewayInCallService, Boolean>()
        private var preferDialerService = false

        val isInCallServiceBound: Boolean get() = service != null
        val boundServiceDescription: String? get() = service?.serviceDescription

        internal fun attachManagedService(s: GatewayInCallService, dialer: Boolean) {
            managedServices[s] = dialer
            selectManagedService()
        }

        internal fun detachManagedService(s: GatewayInCallService) {
            managedServices.remove(s)
            detachService(s)
            selectManagedService()
        }

        private fun selectManagedService() {
            if (current?.hasCalls == true && service != null) return
            val candidate = managedServices.entries.lastOrNull { it.value == preferDialerService }?.key ?: return
            if (service === candidate) return
            attachService(candidate)
            // A standby service may already have reported calls while the old service was retained.
            // Reconcile them without claiming existing calls as new gateway arrivals.
            current?.observeExisting(candidate)
        }

        /**
         * Enables or disables our InCallService component. Disabled, Telecom never binds us and the
         * phone behaves as if the app were not installed.
         */
        fun setCompanionComponentEnabled(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, GatewayInCallService::class.java),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }

        fun attachService(s: GatewayInCallService) {
            if (service === s) return
            if (service != null) current?.clearCalls("InCallService replaced")
            dropTracks(service)
            service = s
            // A standby service taking over already holds its calls: one still ringing is known from now
            // on, so its end is still told, though it is never offered.
            runCatching { s.calls.orEmpty().toList() }.getOrDefault(emptyList()).forEach { call ->
                arrived(s, call, { s.handler() }, handedOver = true)
            }
            current?.log("${s.serviceDescription} bound")
        }

        fun detachService(s: GatewayInCallService) {
            if (service !== s) return
            service = null
            current?.clearCalls("InCallService disconnected")
            dropTracks(s)
            current?.log("${s.serviceDescription} unbound")
        }

        private fun stateLabel(state: Int) = when (state) {
            Call.STATE_RINGING -> "incoming"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_HOLDING -> "held"
            else -> "connecting"
        }
    }
}

data class CallSnapshot(val count: Int = 0, val incoming: Boolean = false, val owned: Int = 0,
    val summary: String = "No cellular call")
