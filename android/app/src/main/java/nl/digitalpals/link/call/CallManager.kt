package nl.digitalpals.link.call

import android.util.Log
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import nl.digitalpals.link.api.AnswerResponse
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.CallState
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.DeletedEvent
import nl.digitalpals.link.api.DeviceCallState
import nl.digitalpals.link.api.DeviceView
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.LinkEvent
import nl.digitalpals.link.api.LiveTranscriptEvent
import nl.digitalpals.link.api.PlaceCallResponse
import nl.digitalpals.link.api.Presentation
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.TranscriptEvent
import nl.digitalpals.link.api.WhatsAppEvent
import nl.digitalpals.link.api.isPinMismatch
import nl.digitalpals.link.domain.AssistantCallUi
import nl.digitalpals.link.domain.AssistantLiveRules
import nl.digitalpals.link.domain.AudioButton
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.AutoSpeakerPolicy
import nl.digitalpals.link.domain.CallEnd
import nl.digitalpals.link.domain.CallKey
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.CallerText
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.LiveCallUi
import nl.digitalpals.link.domain.LiveStage
import nl.digitalpals.link.domain.NumberCheck
import nl.digitalpals.link.domain.NumberRefusal
import nl.digitalpals.link.domain.NumberRules
import nl.digitalpals.link.domain.Posture
import nl.digitalpals.link.domain.PostureRules
import nl.digitalpals.link.domain.PushAction
import nl.digitalpals.link.domain.PushCaller
import nl.digitalpals.link.domain.PushDedupe
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.PushPolicy
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.Redact
import nl.digitalpals.link.domain.RouteRules
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.domain.VoiceBoost
import nl.digitalpals.link.sip.LegReport
import nl.digitalpals.link.sip.SipEngine
import nl.digitalpals.link.sip.SipLeg
import nl.digitalpals.link.sip.SipLegState

/**
 * Follows the one call Link can have (design README section 5): rings for a
 * push or an event, answers, declines, places and hangs up through the call
 * service, joins over SIP, and keeps Core-Telecom and the call notification in
 * step. All state lives on [scope]'s thread; the public methods only post to it.
 */
class CallManager(
    private val scope: CoroutineScope,
    private val backend: () -> CallBackend?,
    private val sip: SipEngine,
    private val telecom: TelecomPort,
    private val host: CallHost,
    private val dedupe: PushDedupe,
    private val saveDedupe: (Map<String, Long>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val listener: Listener = Listener.NONE,
    /** Names from the phone's address book (the in-memory index; never blocks). */
    private val contacts: ContactLookup = ContactLookup.NONE,
    /**
     * Folded or unfolded by the display's size, watched only while a call runs: the posture when
     * no call screen reports one ([reportPosture]).
     */
    private val fold: FoldPort = FoldPort.NONE,
    /** Settings › Speaker when unfolded. */
    private val speakerWhenUnfolded: () -> Boolean = { true },
    /** This phone › Speaker when half-folded. */
    private val speakerWhenHalfFolded: () -> Boolean = { true },
    /** Link can run the assistant (`receptionist.available`, contract 4.12): a ringing call may be sent to it. */
    private val assistantAvailable: () -> Boolean = { false },
    /**
     * Link has transcripts (the settings' `transcripts` group, or settings not read yet): the
     * per-call switch shows when the call view also carries `transcribe` (contract 4.14).
     */
    private val transcriptsOffered: () -> Boolean = { true },
    /** The contact's given name for a number, from the phone's address book (may block briefly; never logged). */
    private val givenName: suspend (String) -> String? = { null },
    /** What this phone last knew of Link's hand-off routes ([handoff]), kept across restarts. */
    handoffAtStart: Boolean? = null,
    /**
     * The address in use didn't answer: Link chooses the server's address again (contract 3.1,
     * [nl.digitalpals.link.store.AddressSelector]); true when it switched to another one.
     */
    private val reroute: suspend () -> Boolean = { false },
) : PostureReports {
    interface Listener {
        fun onCallFinished() {}
        fun onUnauthorized() {}
        fun onDevice(device: DeviceView) {}
        fun onReachable(reachable: Boolean) {}
        fun onPinMismatch() {}

        /** An `sms` event from the stream. */
        fun onSms(message: SmsMessage) {}

        /** The stream (re)connected: anything missed while it was down needs a reload. */
        fun onStreamHello() {}

        /** A `favourites` event from the stream (contract 4.8). */
        fun onFavourites(version: Long) {}

        /** A `deleted` event from the stream: another phone (or this one) deleted recents or messages. */
        fun onDeleted(event: DeletedEvent) {}

        /** A `settings` event from the stream: the shared settings changed. */
        fun onSettings(version: Long) {}

        /** A `transcript` event from the stream: a call's transcript changed state (contract 4.14). */
        fun onTranscript(event: TranscriptEvent) {}

        /** A `whatsapp` event from the stream (contract 4.20): opaque ids, a status or typing; never a text. */
        fun onWhatsApp(event: WhatsAppEvent) {}

        /** The live view of [callId] shows: its `assistant.answered` notification goes. */
        fun onLiveShown(callId: String) {}

        /** A call the assistant answered ended or a phone took it: its `assistant.answered` notification goes. */
        fun onAssistantCallOver(callId: String) {}

        companion object {
            val NONE = object : Listener {}
        }
    }

    private val _call = MutableStateFlow<CallUi?>(null)
    val call: StateFlow<CallUi?> = _call

    /** A call the assistant has (contract 4.16), from the event stream: shown, never joined. */
    private val _assistantCall = MutableStateFlow<AssistantCallUi?>(null)
    val assistantCall: StateFlow<AssistantCallUi?> = _assistantCall
    private var assistantVersion = 0L
    private var assistantExpiry: Job? = null

    /** The assistant's call last taken off, and its version then: an older view doesn't bring it back. */
    private var assistantGone: Pair<String, Long>? = null

    /**
     * The live view of a call the assistant has (contract 4.16): who, where the call is, what is
     * said and Pick up. Only while the view shows ([watchLive]); its text is never kept after.
     */
    private val _live = MutableStateFlow<LiveCallUi?>(null)
    val live: StateFlow<LiveCallUi?> = _live
    private var liveView: CallView? = null
    private var liveViewJob: Job? = null
    private var liveTranscriptJob: Job? = null
    private var livePollJob: Job? = null

    /** A reload was asked for while [liveTranscriptJob]'s read was out: it reads once more. */
    private var liveTranscriptAgain = false

    /** Counts `live_transcript` events: a read they came during may be older than what they brought. */
    private var liveEvents = 0L

    /**
     * Link has the hand-off routes (contract 4.14 “Transcribing one call”, 4.16): PUT /transcribe,
     * the live transcript and Pick up. Learned from every call view (a Link with them always sends
     * `transcribe`), from its settings ([handoffKnown]), and from a 404 of those routes for a call no
     * view vouches for. Null: not known yet. The keypad's Transcribe chip shows only while it is
     * true, Pick up only while it isn't false.
     */
    private val _handoff = MutableStateFlow(handoffAtStart)
    val handoff: StateFlow<Boolean?> = _handoff

    /** The call this phone sent to the assistant: its ring ends as “Sent to the assistant”. */
    private var sentToAssistant: String? = null

    /**
     * The turn of the call shown here: it moves on with each ring (the first ring turning into
     * the screened one too), each call placed and each call picked up. Every request remembers
     * the turn it was sent in, and its reply (taken, refused, out of reach, or the view it brings)
     * counts only while that turn is still current ([replyView], [replyFailed], [stillOn]). So a
     * late reply for an earlier ring or call never ends, silences or changes a later one.
     */
    private var turn = 0L

    /**
     * The turn this phone signed out in ([onSignedOut]): a request sent before it was the account
     * signed out, and its reply does nothing at all (no view, no 401, no changed key, no routes).
     */
    private var signedOutTurn = 0L

    /**
     * The call whose POST /answer is out (Answer on the ring, not Pick up). What ends the ring ends
     * it meanwhile: Link taking it to the assistant (contract 4.19 does so about a second into the
     * ring) or another phone answering first ends it quietly, a `call.ended` push as it says. The
     * Answer's late reply (none, or a 409) then changes nothing.
     */
    private var answerOut: Pair<String, Long>? = null

    /** Counts the ends shown here: an end screen's cleanup is for that end only, whatever a view adds to it. */
    private var endSeq = 0L

    /**
     * The newest view of each call this phone saw lately (stream, hello, poll), its own or not: a
     * push that comes after these show its ring over (FCM may be slow) doesn't ring. At most [SEEN_VIEWS].
     */
    private val seenViews = LinkedHashMap<String, Seen>()

    /** A call's newest view seen here, and whether any view showed its put-through ([putThrough]). */
    private data class Seen(val view: CallView, val screening: Boolean)

    /**
     * The newest ring of each call this phone saw lately (contract 4.2, Rings), from its pushes, its
     * views and the rings shown here: a `call.incoming` for an older ring is late and never rings.
     * At most [SEEN_VIEWS].
     */
    private val newestRings = LinkedHashMap<String, Int>()

    private fun noteRing(callId: String, ring: Int?) = noteNewest(newestRings, callId, ring)

    /**
     * The newest ring of each call this phone knows is over (contract 4.2, Rings): a `call.ended`
     * push for it, or a view that shows it ended for this phone. Neither a push nor a view rings
     * such a ring, or an older one, again. At most [SEEN_VIEWS].
     */
    private val overRings = LinkedHashMap<String, Int>()

    private fun noteNewest(rings: LinkedHashMap<String, Int>, callId: String, ring: Int?) {
        if (ring == null || (rings[callId] ?: 0) >= ring) return
        rings.remove(callId)
        rings[callId] = ring
        while (rings.size > SEEN_VIEWS) rings.remove(rings.keys.first())
    }

    /** [ring] of [callId] is over for this phone, or an older ring than one this phone saw. */
    private fun ringKnownOver(callId: String, ring: Int?, newest: Int?): Boolean =
        ring != null && (ring < (newest ?: 0) || ring <= (overRings[callId] ?: 0))

    /** A view of [v]'s ring that shows it over for this phone: no longer ringing it, or the call ended. */
    private fun noteOver(v: CallView) {
        if (v.directionValue != Direction.INBOUND) return
        val over = v.stateValue == CallState.ENDED || when (v.deviceValue) {
            DeviceCallState.DECLINED, DeviceCallState.ANSWERED, DeviceCallState.ANSWERED_ELSEWHERE,
            DeviceCallState.CLEARED, DeviceCallState.ASSISTANT -> true
            else -> false
        }
        if (over) noteNewest(overRings, v.callId, v.ring)
    }

    /**
     * A view from the put-through on: `screening`, or any later state, which keeps the
     * `assistant.screening` Link set at the put-through (contract 4.16). One without it is older.
     */
    private fun putThrough(v: CallView): Boolean = v.stateValue == CallState.SCREENING || v.assistant?.screening != null

    /** This call's PUT /transcribe answered 404 (an older Link): its switch hides. */
    private var transcribeUnsupported = false

    /** The per-call switch's value while its PUT is out: views from before it don't flip it back. */
    private var transcribeWanted: Boolean? = null

    /** The switch's last PUT (each waits for the one before): Answer and the dialer's join wait for it. */
    private var transcribePut: Job? = null
    private var transcribeSeq = 0L

    /** Link didn't take the switch's last change and has this value: the switch says so while it shows it. */
    private var transcribeRefused: Boolean? = null

    private val confined = scope.coroutineContext[ContinuationInterceptor]!!
    private var view: CallView? = null
    private var ringJob: Job? = null
    private var streamJob: Job? = null
    private var pollJob: Job? = null
    private var guardJob: Job? = null
    private var streamConnected = false
    private var foreground = false
    private var pinMismatch = false
    private var telecomInactive = false
    private var mutedBeforeInactive = false
    private var ringExpiresAtMs = 0L

    private var lastOkAtMs = Long.MIN_VALUE / 2

    /** A stream hello came while a call was being set up: its reloads wait for [flushHello]. */
    private var helloDeferred = false

    // ---- the call's audio output (reset per call) ----
    /** The person picked an output in this call: Speaker when unfolded leaves it alone from then on. */
    private var userChoseRoute = false

    /** The display's size says unfolded ([fold]); read while a call runs. */
    private var displayUnfolded = false

    /** The posture a call screen last reported, and which screen; kept between calls while it shows. */
    private var reportedPosture: Posture? = null
    private var postureScreen: String? = null

    /** The last report was the tabletop and its screen stopped: it holds until the display changes ([PostureRules.holdsTabletop]). */
    private var heldTabletop = false

    /** The posture the call's audio last went by ([PostureRules.effective]). */
    private var posture = Posture.FOLDED
    /** What Link last asked Telecom for, until Telecom reports it (its echo isn't a system change). */
    private var requestedRoute: RouteType? = null
    private var routesKnown = false
    private var headsetPresent = false

    /**
     * The Core-Telecom callbacks of the Telecom call added for the ring or call with [key]: each
     * ring (the put-through too), call placed and pickup has its own Telecom call. What Telecom
     * asks (Answer or Reject from a headset or watch, a hang-up, mute, hold, a new endpoint) counts
     * only while that ring or call shows. Telecom may run a callback late, after the next ring
     * started: then it only closes its own Telecom call, and never answers or declines the ring
     * that shows now.
     */
    private inner class TelecomCall(private val key: CallKey, private val timing: RingTiming? = null) : TelecomPort.Callbacks {
        override fun onAdded(accepted: Boolean) {
            timing?.let { sendRing(key.callId, key.ring, it, it.record(key.ring, "telecom", accepted)) }
        }

        private fun shows(): Boolean = shownFor(key) != null

        /** False, and this Telecom call closed, when its ring no longer shows. */
        private fun stillShows(what: String): Boolean {
            if (shows()) return true
            Log.i(TAG, "telecom $what for an earlier ring call=${key.callId} ring=${key.ring}: closing its telecom call")
            telecom.close(this, TelecomPort.ANSWERED_ELSEWHERE)
            return false
        }

        override suspend fun onAnswer() = withContext(confined) { if (stillShows("answer")) doAnswer() }

        override suspend fun onDisconnect() = withContext(confined) {
            if (!stillShows("disconnect")) return@withContext
            when (_call.value?.phase) {
                CallPhase.RINGING -> doDecline()
                CallPhase.ANSWERING, CallPhase.CALLING, CallPhase.CONNECTED -> doHangup()
                else -> Unit
            }
        }

        override fun onMuteChanged(muted: Boolean) {
            scope.launch {
                if (shows() && !telecomInactive && _call.value?.phase == CallPhase.CONNECTED && _call.value?.muted != muted) {
                    doMute(muted)
                }
            }
        }

        override suspend fun onSetActive() = withContext(confined) { if (shows()) doSetActive() }

        override suspend fun onSetInactive() = withContext(confined) { if (shows()) doSetInactive() }

        override fun onEndpointChanged(type: RouteType, name: String) {
            scope.launch { if (shows()) onTelecomEndpoint(type, name) }
        }
    }

    /**
     * The call shown now when it is the ring or call [key] names: the same call, in the same turn
     * (so the same ring), and the same ring number when both know one. Null: [key] is an earlier
     * ring's or call's, and an action for it does nothing.
     */
    private fun shownFor(key: CallKey): CallUi? = _call.value?.takeIf {
        it.callId == key.callId && it.turn == key.turn && turn == key.turn &&
            (key.ring == null || it.ring == null || key.ring == it.ring)
    }

    /** [key]'s ring while it shows; logs an action for an earlier one, which then does nothing. */
    private fun actionFor(key: CallKey, what: String): CallUi? = shownFor(key) ?: run {
        val ui = _call.value
        Log.i(TAG, "$what for an earlier ring call=${key.callId} ring=${key.ring}: call=${ui?.callId} ring=${ui?.ring} shows")
        null
    }

    init {
        scope.launch { sip.leg.collect { onLeg(it) } }
        scope.launch { sip.reports.collect { sendQuality(it) } }
    }

    // ---- entry points -------------------------------------------------------------------

    /**
     * A push. For call.incoming, [caller] is what the push itself said (its
     * decrypted `caller`, and the contact found for it): the call is shown with
     * it from the first moment. Null: “Link” until the number loads.
     */
    fun onPush(
        msg: PushMessage, caller: PushCaller? = null, receivedNs: Long = System.nanoTime(),
        priority: Int = 0, originalPriority: Int = 0, receivedAtMs: Long = clock(),
    ) {
        val timing = RingTiming(receivedNs, priority, originalPriority, receivedAtMs)
        scope.launch {
            handlePush(msg, caller, timing)
            if (msg.kind == PushMessage.Kind.INCOMING) {
                sendRing(msg.callId, msg.ring, timing, "received")
                if (!timing.presented) {
                    val event = if (msg.expiresAtS * 1000 <= receivedAtMs) "expired" else "skipped"
                    sendRing(msg.callId, msg.ring, timing, event)
                }
            }
        }
    }

    /** The address book changed (or was read for the first time): name the current call again. */
    fun contactsChanged() {
        scope.launch {
            val ui = _call.value ?: return@launch
            if (ui.phase == CallPhase.ENDED) return@launch
            val number = ui.number ?: return@launch
            // No contact any more (deleted, or the permission withdrawn): the name goes too.
            val contact = contacts.find(number)
            if (contact?.name == ui.name && contact?.label == ui.contactLabel) return@launch
            val next = ui.copy(name = contact?.name, contactLabel = contact?.label)
            set(next)
            host.showCall(next)
        }
    }

    /**
     * Answer on the ring [key] names (the call screen, the notification, after the microphone
     * question): nothing when that ring no longer shows. A later ring is never answered by it.
     */
    fun answer(key: CallKey) {
        scope.launch { if (actionFor(key, "answer") != null) doAnswer() }
    }

    /** Decline (or Silence) on the ring [key] names: nothing when that ring no longer shows. */
    fun decline(key: CallKey) {
        scope.launch { if (actionFor(key, "decline") != null) doDecline() }
    }

    /**
     * The incoming screen's Assistant button or the ringing notification's action (contract
     * 4.16) on the ring [key] names: the first ring goes to the assistant, with the caller's first
     * name from the address book. When Link has no assistant or can't be reached, the call is
     * declined instead. Nothing when that ring no longer shows.
     */
    fun sendToAssistant(key: CallKey) {
        scope.launch { if (actionFor(key, "assistant") != null) doSendToAssistant() }
    }

    /** The per-call Transcribe switch (contract 4.14): on at any time, off only until the call connects. */
    fun setTranscribe(on: Boolean) {
        scope.launch { startTranscribe(on) }
    }

    /**
     * Link's settings tell whether it has the hand-off routes ([handoff]): `receptionist.available`
     * true means it has them; an older Link never says so.
     */
    fun handoffKnown(supported: Boolean) {
        scope.launch { learnHandoff(supported) }
    }

    /** The live view of [callId] shows (contract 4.16): it follows the call and reads what is said. */
    fun watchLive(callId: String) {
        scope.launch { startLive(callId) }
    }

    /** The live view of [callId] went away: what was said is dropped. */
    fun stopWatchingLive(callId: String) {
        scope.launch { if (_live.value?.callId == callId) endLive() }
    }

    /** The live view's Pick up: takes the call over from the assistant and joins as after Answer. */
    fun pickUp() {
        scope.launch { doPickUp() }
    }

    /** Whether the live view shows [callId] now (any thread): its `assistant.answered` notification isn't posted. */
    fun liveShows(callId: String): Boolean = _live.value?.callId == callId

    /**
     * Link's settings changed (or were read): the ringing call's Assistant button and Transcribe
     * switch follow `receptionist.available` and the `transcripts` group.
     */
    fun offersChanged() {
        scope.launch {
            val ui = _call.value ?: return@launch
            if (ui.phase == CallPhase.ENDED) return@launch
            val next = withTranscribe(ui.copy(assistantOffered = ui.phase == CallPhase.RINGING && !ui.screened && assistantAvailable()), view)
            if (next != ui) {
                set(next)
                host.showCall(next)
            }
        }
    }

    fun hangup() {
        scope.launch { doHangup() }
    }

    fun setMuted(muted: Boolean) {
        scope.launch { doMute(muted) }
    }

    /** The in-call screen handles volume keys only while Link owns the audio. */
    val activeAudio: CallUi?
        get() = call.value?.takeIf { it.phase == CallPhase.CONNECTED && !telecomInactive }

    fun setBoost(boost: VoiceBoost) {
        scope.launch { doBoost(boost) }
    }

    fun sendDtmf(digit: Char) {
        if (digit !in '0'..'9' && digit != '*' && digit != '#') return
        scope.launch {
            val ui = _call.value ?: return@launch
            if (ui.phase != CallPhase.CONNECTED) return@launch
            sip.sendDtmf(digit)
            _call.value = ui.copy(dtmf = (ui.dtmf + digit).takeLast(24))
        }
    }

    /** The output picker: the person's own choice for the rest of the call. */
    fun selectRoute(routeId: String) {
        scope.launch { doSelectRoute(routeId) }
    }

    /** The one-tap Speaker button (earpiece and speaker only): the person's own choice for the rest of the call. */
    fun toggleSpeaker() {
        scope.launch { doToggleSpeaker() }
    }

    /**
     * A call screen sees the Fold held as [posture] (null: it sees none any more). It outranks the
     * display's size; a null report from [screen] only counts while it was the last to report, so a
     * screen that closes doesn't take away the one that opened after it.
     */
    override fun reportPosture(screen: String, posture: Posture?) {
        scope.launch { onPostureReport(screen, posture) }
    }

    /** The event stream also runs while the app is on screen (design README section 5.4). */
    fun setForeground(onScreen: Boolean) {
        scope.launch {
            foreground = onScreen
            if (onScreen) {
                pinMismatch = false
                ensureStream()
            } else {
                maybeStopStream()
            }
        }
    }

    /** Retries the event stream after an explicit check confirms the server key matches again. */
    fun retryStream() {
        scope.launch {
            pinMismatch = false
            if (wantStream()) ensureStream()
        }
    }

    /**
     * The server address changed (Settings › Server address, or chosen by Link): the event
     * stream, which holds a connection to the old address, reconnects to the new one, and a
     * call that only rings readies its SIP account there. Never while a call is answered,
     * placed or connected (the address isn't changed then); should one be, its stream stays.
     */
    fun serverChanged() {
        scope.launch {
            val ui = _call.value
            if (ui != null && ui.phase != CallPhase.ENDED && ui.phase != CallPhase.RINGING) return@launch
            pinMismatch = false
            streamJob?.cancel()
            streamJob = null
            streamConnected = false
            if (wantStream()) ensureStream()
            if (ui?.phase == CallPhase.RINGING) backend()?.let { sip.prepare(it.sip) }
        }
    }

    /** Stops the event stream and any live call immediately when the phone signs out. */
    fun onSignedOut() {
        scope.launch {
            // Every request still out is the old account's from here on ([oldAccount]).
            signedOutTurn = ++turn
            pinMismatch = false
            // The old account's reloads: not after its call ends.
            helloDeferred = false
            streamJob?.cancel()
            streamJob = null
            streamConnected = false
            clearAssistantCall()
            endLive()
            seenViews.clear()
            newestRings.clear()
            overRings.clear()
            // The next account's Link may be another one.
            _handoff.value = null
            val ui = _call.value
            if (ui != null && ui.phase != CallPhase.ENDED) {
                finish(CallEnd("This phone was signed out"), TelecomPort.ERROR)
            } else {
                ringJob?.cancel()
                pollJob?.cancel()
                guardJob?.cancel()
                sip.unprepare()
            }
        }
    }

    /**
     * Checks [raw] locally and, if allowed, starts placing the call. Returns
     * the refusal to show under the number, or null when the call is on its way.
     */
    fun place(raw: String, transcribe: Boolean? = null): String? {
        if (backend() == null) return "Sign in to Link first."
        val check = NumberRules.normalizeOutbound(raw)
        if (check is NumberCheck.Refused) return check.reason.message
        val live = _call.value
        if (live != null && live.phase != CallPhase.ENDED) return "Another call is using the line."
        scope.launch { doPlace(raw, (check as NumberCheck.Allowed).e164, transcribe) }
        return null
    }

    // ---- incoming -----------------------------------------------------------------------

    /** Never hold up ringing or alter the call when a diagnostic upload fails. */
    private fun sendRing(callId: String, ring: Int?, timing: RingTiming, event: String) {
        if (ring == null) return
        val report = timing.report(ring, event)
        scope.launch {
            yield()
            try {
                withTimeoutOrNull(5_000) {
                    val sound = if (event.startsWith("notification_")) host.ringSoundState() else null
                    backend()?.reportRing(callId, report.copy(soundState = sound))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.i(TAG, "ring report unavailable")
            }
        }
    }

    private fun showRing(ui: CallUi, timing: RingTiming) {
        val event = timing.record(ui.ring, "notification", host.showCall(ui))
        if (!timing.fromPush) sendRing(ui.callId, ui.ring, timing, "received")
        sendRing(ui.callId, ui.ring, timing, event)
    }

    private fun handlePush(msg: PushMessage, caller: PushCaller?, timing: RingTiming) {
        if (backend() == null) return
        val now = clock()
        val ui = _call.value
        // A call the assistant put through rings a second time (contract 4.16), and each ring has its
        // number (4.2, Rings). FCM may deliver a push late: one for an older ring than the one shown
        // here never ends it, and a call.incoming for an older ring than one seen never rings.
        val shownRing = ui?.takeIf { it.callId == msg.callId }?.ring
        if (msg.kind == PushMessage.Kind.ENDED && ui?.callId == msg.callId) {
            if (msg.ring != null && shownRing != null) {
                if (msg.ring < shownRing) {
                    Log.i(TAG, "late end of ring ${msg.ring} call=${msg.callId}: ring $shownRing shows")
                    return
                }
            } else if (!msg.screened && ui.screened) {
                // Without rings: a call.ended without screened is the first ring's, and never stops the screened ring.
                return
            }
        }
        if (msg.kind == PushMessage.Kind.INCOMING && ringKnownOver(msg.callId, msg.ring, maxOf(shownRing ?: 0, newestRings[msg.callId] ?: 0))) {
            Log.i(TAG, "late ring ${msg.ring} call=${msg.callId}: a later ring was seen, or this one is over")
            return
        }
        noteRing(msg.callId, msg.ring)
        if (msg.kind == PushMessage.Kind.ENDED) noteNewest(overRings, msg.callId, msg.ring)
        // The ring shown here came without a number (from a view) and this push of the same ring has one.
        if (msg.kind == PushMessage.Kind.INCOMING) {
            current(msg.callId)?.takeIf { it.screened == msg.screened }?.let { cur -> numbered(cur, msg.ring).takeIf { it != cur }?.let(::set) }
        }
        val first = dedupe.firstTime(msg.dedupeKey, now)
        if (first) saveDedupe(dedupe.snapshot())
        // A screened push for the first ring still showing here (FCM may deliver it before the
        // first ring's call.ended): that ring rings on as the screened one, as on the iPhone.
        if (first && msg.kind == PushMessage.Kind.INCOMING && msg.screened && ui?.callId == msg.callId) {
            ringIsScreened(msg.callId, msg.expiresAtS * 1000, msg.ring, timing)
        }
        // The first ring's ended screen doesn't make the screened ring a known call.
        val known = ui?.callId == msg.callId && (msg.kind != PushMessage.Kind.INCOMING || msg.screened == ui.screened)
        when (PushPolicy.decide(msg, first, known, now)) {
            PushAction.RING -> {
                val ended = if (msg.screened) PushMessage.screenedKey(msg.callId, PushMessage.Kind.ENDED) else "${msg.callId}|${PushMessage.Kind.ENDED.wire}"
                val seen = seenViews[msg.callId]
                if (seen != null && ringOver(seen, msg.screened)) {
                    Log.i(TAG, "not ringing call=${msg.callId}: its view says ${seen.view.state}/${seen.view.device}")
                } else if ((ui == null || ui.phase == CallPhase.ENDED) && !dedupe.seen(ended, now)) {
                    startIncoming(msg.callId, msg.expiresAtS * 1000, caller, screened = msg.screened, ring = msg.ring, timing = timing)
                    // What this phone knew of the call may be out of date, and the stream won't say it
                    // again: one read now says whether the ring is still on.
                    if (seen != null && streamConnected) scope.launch { poll(msg.callId) }
                }
            }
            PushAction.STOP_RINGING ->
                // Also while this phone's Answer for the ring is still on its way: Link sends call.ended
                // only to a phone it still rings, so that Answer can no longer win. Another phone or
                // the assistant took the call (quietly), or the caller hung up (missed), as for the
                // ring; the Answer's late reply (none, or a 409) changes nothing. Unless a view already
                // says this phone answered: the push was then another enrollment's sharing this phone's
                // FCM token (after a lost enrollment reply), and the view wins.
                if (ui != null && known && (ui.phase == CallPhase.RINGING || ui.phase == CallPhase.ANSWERING && answerOut == (ui.callId to turn))) {
                    if (ui.phase == CallPhase.ANSWERING && answeredHere(ui.callId)) {
                        Log.i(TAG, "call.ended for call=${msg.callId} ignored: its view says this phone answered")
                    } else {
                        finish(endFor(ui, CallRules.endOfPush(msg.reason)), causeFor(msg.reason))
                    }
                }
            PushAction.IGNORE -> Unit
        }
    }

    /**
     * [ui] with [ring] when it had no number yet and [ring] is that same ring's (contract 4.2,
     * Rings): an unnumbered push and then the numbered view, or the reverse. Answer, Decline and
     * Assistant then send it. The first ring is ring 1 and the put-through a later one, so a number
     * from another ring is never taken.
     */
    private fun numbered(ui: CallUi, ring: Int?): CallUi =
        if (ui.ring == null && ring != null && (ring > 1) == ui.screened) ui.copy(ring = ring) else ui

    /** The newest view of [callId] seen here says this phone answered it (`device: answered`). */
    private fun answeredHere(callId: String): Boolean =
        seenViews[callId]?.view?.deviceValue == DeviceCallState.ANSWERED

    /**
     * [v], a view seen before the push, already shows the ring the push announces is over. The
     * first ring: once this phone's ring ended (Link sent it to the assistant, a phone took it),
     * the assistant has it, it is put through, answered or ended. A screened ring (contract 4.16)
     * may follow the assistant's turn: over once this phone's screened ring ended, or the call
     * is answered or ended. A state this app doesn't know rings, as before.
     */
    private fun ringOver(seen: Seen, screened: Boolean): Boolean {
        val v = seen.view
        if (screened) {
            return when {
                v.stateValue == CallState.ENDED -> true
                v.stateValue == CallState.SCREENING -> v.deviceValue != DeviceCallState.RINGING
                // The put-through was seen, or a later view carries it, and the call moved on (back to
                // the assistant, answered, connected elsewhere): it happens once per call.
                seen.screening -> true
                // Not seen: it may still come (a pickup that failed elsewhere, a missed return to the
                // assistant). It rings, and a read right away says whether it still should.
                else -> false
            }
        }
        return when (v.stateValue) {
            CallState.RINGING -> CallRules.stopsRinging(v)
            CallState.ASSISTANT, CallState.SCREENING, CallState.ANSWERING, CallState.CONNECTED, CallState.ENDED -> true
            else -> false
        }
    }

    /**
     * Rings for [callId]. [caller] is what is known before any request: from the
     * push, or from the stream's view. Null: “Link” until the number loads.
     * [withheld]: only when the server's view says restricted; an empty caller
     * in a push can be withheld or unavailable, so it reads “Unknown number”
     * until the view says which (as on the iPhone). [screened]: the ring of a call the
     * assistant put through; the caller's name and reason come with the call view. [ring]: its
     * number from the push or the view (contract 4.2, Rings), null from a server before rings.
     */
    private fun startIncoming(
        callId: String,
        expiresAtMs: Long,
        caller: PushCaller? = null,
        withheld: Boolean = false,
        screened: Boolean = false,
        ring: Int? = null,
        timing: RingTiming = RingTiming(),
    ) {
        view = null
        telecomInactive = false
        mutedBeforeInactive = false
        ringExpiresAtMs = expiresAtMs
        resetCallState()
        turn++
        startAudio()
        val number = caller?.number?.takeIf { it.isNotEmpty() }
        val contact = caller?.contact ?: number?.let(contacts::find)
        val ui = CallUi(
            callId, Direction.INBOUND, CallPhase.RINGING,
            number = number,
            name = contact?.name,
            contactLabel = contact?.label,
            withheld = number == null && withheld,
            numberLoaded = caller != null,
            ringing = true,
            screened = screened,
            assistantOffered = !screened && assistantAvailable(),
            ring = ring,
            turn = turn,
        )
        noteRing(callId, ring)
        _call.value = ui
        Log.i(TAG, "ringing call=$callId caller=${if (caller == null) "later" else "known"} screened=$screened ring=$ring")
        showRing(ui, timing)
        telecom.addIncoming(callId, TelecomCaller(CallerText.title(ui), number), TelecomCall(ui.key, timing))
        scheduleRingTimeout(callId, expiresAtMs)
        ensureStream()
        startPolling(callId)
        // While it rings: Answer then only has to invite.
        backend()?.let { sip.prepare(it.sip) }
    }

    /**
     * The ring of [callId] still showing becomes the screened one (contract 4.16): a late
     * first-ring call.ended no longer stops it, and it rings until [expiresAtMs], the screened
     * ring's deadline, when known. It is a new ring: one this phone was sending to the assistant
     * rings again and can be answered, and that send's late reply changes nothing. [ring]: the
     * screened ring's number from its push or view (contract 4.2, Rings), null from a server before rings.
     */
    private fun ringIsScreened(callId: String, expiresAtMs: Long?, ring: Int?, timing: RingTiming = RingTiming()) {
        val ui = current(callId)?.takeIf { !it.screened } ?: return
        // While this phone's Answer for the first ring is still out (Link took the call to the
        // assistant before answering it, and the event saying so was missed): the put-through
        // rings here too, and that Answer's late reply belongs to the first ring.
        val waiting = ui.phase == CallPhase.ANSWERING && answerOut == (callId to turn)
        if (ui.phase != CallPhase.RINGING && !waiting) return
        // Never a put-through this phone knows is over (contract 4.2, Rings).
        val now = clock()
        if (ringKnownOver(callId, ring, newestRings[callId]) || dedupe.seen(PushMessage.screenedKey(callId, PushMessage.Kind.ENDED), now)) return
        // Its push, should it come later (also once this ring ended here), is a repeat: as when the push starts it.
        if (dedupe.firstTime(PushMessage.screenedKey(callId, PushMessage.Kind.INCOMING), now)) saveDedupe(dedupe.snapshot())
        turn++
        // The screened ring is answered or declined; it never goes to the assistant again.
        val next = ui.copy(phase = CallPhase.RINGING, screened = true, assistantOffered = false, sendingToAssistant = false, ringing = true, ring = ring, turn = turn)
        noteRing(callId, ring)
        set(next)
        showRing(next, timing)
        Log.i(TAG, "ringing call=$callId screened=true ring=$ring")
        // A new ring, with a Telecom call of its own: a headset's or watch's late Answer or Reject
        // of the first ring's Telecom call (the assistant took that ring) never reaches this one.
        telecom.disconnect(callId, TelecomPort.ANSWERED_ELSEWHERE)
        telecom.addIncoming(callId, TelecomCaller(CallerText.title(next), next.number), TelecomCall(next.key, timing))
        if (expiresAtMs != null && expiresAtMs > clock()) {
            ringExpiresAtMs = expiresAtMs
            scheduleRingTimeout(callId, expiresAtMs)
        }
    }

    private fun scheduleRingTimeout(callId: String, expiresAtMs: Long) {
        ringJob?.cancel()
        ringJob = scope.launch {
            val remaining = expiresAtMs - clock()
            if (remaining > 0) delay(remaining)
            val ui = current(callId)
            when {
                ui?.phase != CallPhase.RINGING -> Unit
                // Nobody took the put-through: the assistant has the call again (contract 4.16).
                ui.screened -> finish(CallRules.ASSISTANT_BACK, TelecomPort.ANSWERED_ELSEWHERE)
                else -> finish(CallRules.RING_TIMEOUT, TelecomPort.MISSED)
            }
        }
    }

    /** [again]: the second try, at the address Link chose after the first couldn't reach it. */
    private suspend fun doAnswer(again: Boolean = false) {
        val ui = _call.value ?: return
        if (ui.phase != CallPhase.RINGING || ui.sendingToAssistant) return
        val b = backend() ?: return
        // The ring this Answer is for: Link may take the call to the assistant and put it through
        // again (a new ring) before it answers. The late reply never ends or changes that ring.
        val sent = turn
        set(ui.copy(phase = CallPhase.ANSWERING, ringing = false))
        val out = ui.callId to sent
        answerOut = out
        var unreached = false
        try {
            // The ring screen's Transcribe change reaches Link first: once answered, the call connects
            // (and is recorded) within a second, before a later PUT could turn it off (contract 4.14).
            if (!awaitTranscribe(ui.callId, CallPhase.ANSWERING) || turn != sent) return
            // The ring the person answered (contract 4.2, Rings), never a later one: Link refuses a
            // ring that is over (409 invalid_call_state), and the read below follows where the call is.
            val r = b.answer(ui.callId, ui.ring)
            if (!replyView(r.call, sent)) return
            val join = r.join
            if (current(ui.callId)?.phase != CallPhase.ANSWERING) {
                if (r.call.stateValue != CallState.ENDED) {
                    scope.launch { runCatching { b.hangup(ui.callId) } }
                }
                return
            }
            if (join == null) {
                finish(CallEnd("Couldn't connect the call"), TelecomPort.ERROR)
                return
            }
            ringJob?.cancel()
            telecom.answered(ui.callId)
            host.useMicrophone()
            answerOut = null
            sip.join(b.sip, join.extension, ui.callId, clock() + JOIN_INBOUND_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.httpStatus == 401) {
                unauthorized(sent)
                return
            }
            // Only the ring this Answer was for, while it still waits for this answer.
            answeringFor(ui.callId, sent) ?: return
            // Link may just have taken the call to the assistant, or (with a ring) this ring is over and
            // the put-through rings: where the call is now says how it ends. Never sent again without the ring.
            if (e.code == "invalid_call_state") {
                withTimeoutOrNull(FINAL_VIEW_MS) { readAfterRefusal(b, ui.callId, sent) }
            }
            answeringFor(ui.callId, sent) ?: return
            when (e.code) {
                "call_answered_elsewhere" -> finish(CallRules.ANSWERED_ELSEWHERE, TelecomPort.ANSWERED_ELSEWHERE)
                "call_ended" -> finish(CallRules.missed(view?.endReasonValue), TelecomPort.MISSED)
                "call_declined" -> finish(CallEnd("Declined"), TelecomPort.REJECTED)
                else -> finish(CallEnd("Couldn't connect the call"), TelecomPort.ERROR)
            }
        } catch (e: Exception) {
            // Out of reach: back to ringing (silently) so Answer can be tried again before the deadline.
            replyFailed(e, sent)
            answeringFor(ui.callId, sent)?.let {
                set(it.copy(phase = CallPhase.RINGING, ringing = false))
                scheduleRingTimeout(ui.callId, ringExpiresAtMs)
                unreached = !e.isPinMismatch()
            }
        } finally {
            if (answerOut == out) answerOut = null
        }
        // The address in use didn't answer: once more at the address Link chooses instead (contract
        // 3.1), while that same ring still waits. Never after another key, and never a third time.
        if (unreached && !again && reroute() && stillOn(ui.callId, sent)?.phase == CallPhase.RINGING) {
            Log.i(TAG, "answer call=${ui.callId}: again at the address chosen instead")
            doAnswer(again = true)
        }
    }

    /** [callId] in [turn] while this phone's Answer for it is still out; null once anything else happened. */
    private fun answeringFor(callId: String, turn: Long): CallUi? =
        stillOn(callId, turn)?.takeIf { it.phase == CallPhase.ANSWERING }

    /**
     * Reads [callId] after Link refused its Answer sent in [turn]: a view that says the assistant
     * took it ends the ring quietly. Like any reply, only while that turn is current.
     */
    private suspend fun readAfterRefusal(b: CallBackend, callId: String, turn: Long) {
        try {
            val first = b.call(callId)
            if (!replyView(first, turn, see = true)) return
            // The assistant can reserve this ring before Asterisk confirms pickup.
            // Give the stream a moment, then re-read once. Never repeat Answer.
            if (first.stateValue == CallState.RINGING && first.deviceValue == DeviceCallState.RINGING &&
                answeringFor(callId, turn) != null
            ) {
                delay(200)
                if (answeringFor(callId, turn) != null) replyView(b.call(callId), turn, see = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No answer: the refusal itself says how it ends.
        }
    }

    private suspend fun doDecline() {
        val ui = _call.value ?: return
        if (ui.phase != CallPhase.RINGING || ui.sendingToAssistant) return
        val b = backend()
        // Offline the button reads Silence: it only stops this phone ringing (board 4).
        finish(if (ui.serverReachable) CallEnd("Declined") else CallEnd("Silenced"), TelecomPort.REJECTED)
        // The ring the person declined (contract 4.2, Rings): a late decline never declines a later ring.
        if (ui.serverReachable && b != null) sendDecline(b, ui.callId, ui.ring, turn)
    }

    /**
     * Sends Decline for [ring] of [callId], sent in [turn], once that ring ended here. Link refusing
     * it because the ring is over (`409 invalid_call_state`, contract 4.2, Rings) means a later ring
     * may be on: one read of the call follows where it is, so the put-through rings here even when
     * its push is lost. Nothing is sent again.
     */
    private fun sendDecline(b: CallBackend, callId: String, ring: Int?, turn: Long) {
        scope.launch {
            try {
                b.decline(callId, ring)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (ring == null || e.code != "invalid_call_state" || this@CallManager.turn != turn) return@launch
                Log.i(TAG, "decline of ring $ring refused call=$callId: reading the call")
                followAfterRefusal(b, callId, turn)
            } catch (e: Exception) {
                // No answer: the ring already ended here.
            }
        }
    }

    /**
     * Reads [callId] after Link refused a request for a ring that ended here (sent in [turn]), and
     * follows it as a view from the stream: a later ring that rings this phone rings. Only while
     * that turn is current: a ring or call started meanwhile follows its own pushes and views.
     */
    private suspend fun followAfterRefusal(b: CallBackend, callId: String, turn: Long) {
        val v = try {
            b.call(callId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (this.turn != turn) {
            if (!oldAccount(turn)) learnFrom(v)
            return
        }
        handleView(v)
        reachable(true)
    }

    // ---- the assistant (contract 4.16) --------------------------------------------------

    private suspend fun doSendToAssistant() {
        val ui = _call.value ?: return
        if (!ui.canSendToAssistant) return
        val b = backend() ?: return
        // Quiet at once; Answer, Decline and Assistant wait for Link's answer.
        val sending = ui.copy(ringing = false, sendingToAssistant = true)
        set(sending)
        host.showCall(sending)
        sentToAssistant = ui.callId
        // The ring this send is for: the assistant may put the caller through before Link answers,
        // and that screened ring is another one, with its own number (contract 4.2, Rings).
        val sent = turn
        val ring = ui.ring
        // Only the given name, and only for the assistant's greeting: never logged.
        val firstName = ui.number?.let { n -> runCatching { givenName(n) }.getOrNull() }?.let(AssistantLiveRules::firstName)
        try {
            val r = b.sendToAssistant(ui.callId, firstName, ring)
            Log.i(TAG, "sent to the assistant call=${ui.callId} named=${firstName != null}")
            // A later ring (the screened one) or call follows its own views: this one is about the first ring.
            if (!replyView(r.call, sent)) return
            // Link took it (normally still ringing, with the assistant connecting): this phone is done ringing.
            ringFor(ui.callId, sent)?.let { finish(CallRules.SENT_TO_ASSISTANT, TelecomPort.ANSWERED_ELSEWHERE) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Log.i(TAG, "assistant refused call=${ui.callId}: ${e.httpStatus} ${e.code}")
            if (e.httpStatus == 401) {
                unauthorized(sent)
                return
            }
            // A later ring (the screened one) or call follows its own views and pushes; only this ring ends.
            if (turn != sent) return
            sentToAssistant = null
            ringFor(ui.callId, sent) ?: return
            if (ring != null && e.code == "invalid_call_state") {
                // This ring is over (contract 4.2, Rings): a later ring only comes once the assistant
                // had the call. Where the call is now says what follows (the put-through rings); nothing
                // is declined, and the send isn't tried again without the ring.
                readAfterRefusal(b, ui.callId, sent)
                ringFor(ui.callId, sent)?.let { finish(CallRules.ASSISTANT_ANSWERED, TelecomPort.ANSWERED_ELSEWHERE) }
                return
            }
            when (e.code) {
                "call_answered_elsewhere" -> finish(CallRules.ANSWERED_ELSEWHERE, TelecomPort.ANSWERED_ELSEWHERE)
                "call_ended" -> finish(CallRules.missed(view?.endReasonValue), TelecomPort.MISSED)
                "call_declined" -> finish(CallEnd("Declined"), TelecomPort.REJECTED)
                // 503 assistant_unavailable, an older Link (404), any other state: decline instead.
                else -> declineInstead(ui.callId, sent, ring)
            }
        } catch (e: Exception) {
            if (!replyFailed(e, sent)) return
            sentToAssistant = null
            declineInstead(ui.callId, sent, ring)
        }
    }

    /** [callId]'s ring in [turn] while it still rings here; null once it ended or a later ring or call took its place. */
    private fun ringFor(callId: String, turn: Long): CallUi? =
        stillOn(callId, turn)?.takeIf { it.phase == CallPhase.RINGING }

    /**
     * The assistant can't take the call: it is declined as if Decline was pressed (contract 4.16),
     * for the same [ring] the send was for (4.2, Rings).
     */
    private fun declineInstead(callId: String, turn: Long, ring: Int?) {
        ringFor(callId, turn) ?: return
        Log.i(TAG, "declining call=$callId instead of the assistant")
        finish(CallRules.ASSISTANT_DECLINED, TelecomPort.REJECTED)
        val b = backend() ?: return
        sendDecline(b, callId, ring, turn)
    }

    private fun startLive(callId: String) {
        if (_live.value?.callId == callId) {
            // Shown again (a new screen for the same call): read it again.
            reloadLive()
            return
        }
        endLive()
        val a = _assistantCall.value?.takeIf { it.callId == callId }
        val c = _call.value?.takeIf { it.callId == callId }
        _live.value = LiveCallUi(
            callId = callId,
            number = a?.number ?: c?.number,
            name = a?.name ?: c?.name,
            contactLabel = c?.contactLabel,
            withheld = a?.withheld ?: c?.withheld ?: false,
            stage = if (a != null) LiveStage.ASSISTANT else LiveStage.CONNECTING,
            pickUpOffered = _handoff.value != false,
            suspectedSpam = a?.suspectedSpam == true || c?.suspectedSpam == true,
        )
        liveView = null
        Log.i(TAG, "live view call=$callId")
        listener.onLiveShown(callId)
        ensureStream()
        reloadLive()
        startLivePolling(callId)
    }

    private fun endLive() {
        liveViewJob?.cancel()
        liveTranscriptJob?.cancel()
        livePollJob?.cancel()
        liveViewJob = null
        liveTranscriptJob = null
        livePollJob = null
        liveTranscriptAgain = false
        liveView = null
        if (_live.value != null) _live.value = null
        maybeStopStream()
    }

    /** Reads the watched call's view, then its live transcript. */
    private fun reloadLive() {
        val id = _live.value?.callId ?: return
        liveViewJob?.cancel()
        liveViewJob = scope.launch {
            if (readLiveView(id)) reloadLiveTranscript()
        }
    }

    /** False when the call is gone or out of reach. */
    private suspend fun readLiveView(id: String): Boolean {
        val b = backend() ?: return false
        // The call shown here takes this read only while it is still the turn the read began in.
        val sent = turn
        return try {
            val v = b.call(id)
            // Signed out meanwhile: what the old account read shows nowhere.
            if (oldAccount(sent)) return false
            liveReachable(id, true)
            seeView(v)
            if (_call.value?.callId == v.callId) replyView(v, sent) else if (turn == sent) reachable(true)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (oldAccount(sent)) return false
            when (e.httpStatus) {
                401 -> unauthorized()
                // Ended more than a day ago, or a call this phone can't see: nothing to follow.
                404 -> _live.value?.takeIf { it.callId == id }?.let { _live.value = it.copy(stage = LiveStage.ENDED, pickingUp = false) }
            }
            false
        } catch (e: Exception) {
            if (oldAccount(sent)) return false
            replyFailed(e, sent)
            liveReachable(id, false)
            false
        }
    }

    /**
     * Reads the whole live transcript. Asked again while a read is out (a gap, a hello), one more
     * read follows it: that read may be older than what was missed. After each answer the merged
     * indexes are checked again: a gap left while events came in during the read (so the answer
     * may be older than them) reads once more, at most [LIVE_REREADS] times in a row.
     */
    private fun reloadLiveTranscript() {
        val id = _live.value?.callId ?: return
        if (liveTranscriptJob?.isActive == true) {
            liveTranscriptAgain = true
            return
        }
        liveTranscriptJob = scope.launch {
            var rereads = 0
            do {
                liveTranscriptAgain = false
                val events = liveEvents
                val read = readLiveTranscript(id)
                val cur = _live.value?.takeIf { it.callId == id } ?: break
                if (read && liveEvents != events && AssistantLiveRules.hasGap(cur.segments) && rereads++ < LIVE_REREADS) liveTranscriptAgain = true
            } while (liveTranscriptAgain)
        }
    }

    /** True when Link answered with the live transcript. */
    private suspend fun readLiveTranscript(id: String): Boolean {
        val b = backend() ?: return false
        val sent = turn
        try {
            val t = b.liveTranscript(id)
            if (oldAccount(sent)) return false
            val cur = _live.value?.takeIf { it.callId == id } ?: return false
            // Events that came while it was out stay: the newer text of a segment wins either way.
            _live.value = cur.copy(segments = AssistantLiveRules.upsert(t.segments, cur.segments), transcriptLoaded = true, noLiveTranscript = false, reachable = true)
            Log.i(TAG, "live transcript call=$id segments=${t.segments.size}")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (oldAccount(sent)) return false
            if (e.httpStatus == 401) {
                unauthorized()
                return false
            }
            val cur = _live.value?.takeIf { it.callId == id } ?: return false
            // 404 while the assistant has the call: an older Link, without a live transcript or
            // Pick up. (Connecting, or ended: none yet, or none any more.)
            if (e.httpStatus == 404 && (cur.stage == LiveStage.ASSISTANT || cur.stage == LiveStage.SCREENING)) {
                _live.value = cur.copy(noLiveTranscript = !cur.transcriptLoaded)
                routeMissing(id)
            }
        } catch (e: Exception) {
            if (oldAccount(sent)) return false
            if (e.isPinMismatch()) onPinMismatch()
            liveReachable(id, false)
        }
        return false
    }

    /**
     * A hand-off route answered 404 for [callId]: an older Link, unless the live view's own view
     * of that call carries `transcribe` (then the call is gone instead, and its view says so).
     */
    private fun routeMissing(callId: String) {
        val v = liveView?.takeIf { it.callId == callId }
        if (v?.transcribe == null) learnHandoff(false)
    }

    /** What every call view tells: a Link with the hand-off routes always sends `transcribe`. */
    private fun learnFrom(v: CallView) = learnHandoff(v.transcribe != null)

    private fun learnHandoff(supported: Boolean) {
        if (_handoff.value == supported) return
        _handoff.value = supported
        Log.i(TAG, "hand-off routes ${if (supported) "present" else "missing"}")
        _live.value?.let { l -> if (l.pickUpOffered != supported) _live.value = l.copy(pickUpOffered = supported) }
    }

    private fun liveReachable(id: String, ok: Boolean) {
        val cur = _live.value?.takeIf { it.callId == id } ?: return
        if (cur.reachable != ok) _live.value = cur.copy(reachable = ok)
    }

    /** While the stream is down, the live view reads the call and what is said every 2 s. */
    private fun startLivePolling(callId: String) {
        livePollJob?.cancel()
        livePollJob = scope.launch {
            delay(FIRST_POLL_MS)
            while (isActive) {
                val l = _live.value?.takeIf { it.callId == callId } ?: break
                if (l.stage == LiveStage.ENDED) break
                if (!streamConnected && readLiveView(callId)) readLiveTranscript(callId)
                delay(POLL_MS)
            }
        }
    }

    private fun onLiveTranscript(event: LiveTranscriptEvent) {
        // Only for the call the live view shows: nothing said is kept otherwise.
        val cur = _live.value?.takeIf { it.callId == event.callId } ?: return
        liveEvents++
        val merged = AssistantLiveRules.upsert(cur.segments, event.segments)
        _live.value = cur.copy(segments = merged)
        // A missed event: read the whole transcript again.
        if (AssistantLiveRules.hasGap(merged)) reloadLiveTranscript()
    }

    /** The watched call's newer view: where it is now, and the caller. */
    private fun trackLive(v: CallView) {
        val cur = _live.value?.takeIf { it.callId == v.callId } ?: return
        if (!CallRules.newer(liveView, v)) return
        liveView = v
        val stage = AssistantLiveRules.stage(v)
        val number = v.remote.shownNumber ?: cur.number
        val contact = number?.let(contacts::find)
        val keep = number == cur.number && contact == null
        val screening = v.assistant?.screening
        val next = cur.copy(
            number = number,
            name = if (keep) cur.name else contact?.name,
            contactLabel = if (keep) cur.contactLabel else contact?.label,
            withheld = v.remote.presentationValue == Presentation.RESTRICTED,
            stage = stage,
            endReason = v.endReasonValue,
            assistantAnswered = cur.assistantAnswered || v.assistant?.answeredAt != null ||
                stage == LiveStage.ASSISTANT || stage == LiveStage.SCREENING,
            screenedName = screening?.callerName?.takeIf { it.isNotBlank() } ?: cur.screenedName,
            screenedReason = screening?.reason?.takeIf { it.isNotBlank() } ?: cur.screenedReason,
            pickingUp = cur.pickingUp && stage == LiveStage.ASSISTANT,
            notice = if (stage == cur.stage) cur.notice else null,
            suspectedSpam = cur.suspectedSpam || v.suspectedSpam == true,
        )
        if (next != cur) _live.value = next
        // The assistant answered: from now on there is something to read.
        if (cur.stage == LiveStage.CONNECTING && (stage == LiveStage.ASSISTANT || stage == LiveStage.SCREENING)) reloadLiveTranscript()
    }

    private suspend fun doPickUp() {
        val l = _live.value ?: return
        if (!l.canPickUp) return
        val own = _call.value
        if (own != null && own.phase != CallPhase.ENDED) {
            _live.value = l.copy(notice = "Another call is using the line.")
            return
        }
        val b = backend() ?: return
        _live.value = l.copy(pickingUp = true, notice = null)
        // A ring, a call placed or another pickup meanwhile is a later turn: this reply changes nothing.
        // A late success needs no hang-up either: Link gives the call back to the assistant when this
        // phone's join never comes (contract 4.16).
        val sent = turn
        try {
            val r = b.pickup(l.callId)
            Log.i(TAG, "picked up call=${l.callId} from the assistant")
            if (turn != sent) {
                if (!oldAccount(sent)) learnFrom(r.call)
                return
            }
            reachable(true)
            startPickedUp(l, r, b)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Log.i(TAG, "pickup refused call=${l.callId}: ${e.httpStatus} ${e.code}")
            if (e.httpStatus == 401) {
                unauthorized(sent)
                return
            }
            if (turn != sent) return
            // An older Link: no Pick up from now on.
            if (e.httpStatus == 404) routeMissing(l.callId)
            _live.value?.takeIf { it.callId == l.callId }?.let { _live.value = it.copy(pickingUp = false, notice = ReceptionistRules.pickupRefusal(e.code, e.httpStatus)) }
            // Where the call is now (picked up elsewhere, ended).
            liveViewJob?.cancel()
            liveViewJob = scope.launch { readLiveView(l.callId) }
        } catch (e: Exception) {
            if (!replyFailed(e, sent)) return
            _live.value?.takeIf { it.callId == l.callId }?.let { _live.value = it.copy(pickingUp = false, notice = ReceptionistRules.pickupRefusal(null, null)) }
        }
    }

    /** Link gave this phone the call: it joins exactly as after Answer, and the in-call screen shows it. */
    private fun startPickedUp(l: LiveCallUi, r: AnswerResponse, b: CallBackend) {
        val own = _call.value
        if (own != null && own.phase != CallPhase.ENDED) {
            // A call started here meanwhile: give the picked-up one back.
            scope.launch { runCatching { b.hangup(l.callId) } }
            return
        }
        view = null
        telecomInactive = false
        mutedBeforeInactive = false
        ringExpiresAtMs = 0L
        resetCallState()
        // A new turn: a reply for the ring this call had before (Answer, Assistant) never ends it.
        turn++
        startAudio()
        val ui = CallUi(
            l.callId, Direction.INBOUND, CallPhase.ANSWERING,
            number = l.number,
            name = l.name,
            contactLabel = l.contactLabel,
            withheld = l.withheld,
            numberLoaded = true,
            suspectedSpam = l.suspectedSpam,
            turn = turn,
        )
        _call.value = ui
        host.showCall(ui)
        telecom.addIncoming(l.callId, TelecomCaller(CallerText.title(ui), l.number), TelecomCall(ui.key))
        seeView(r.call)
        // The stream may have brought a newer view of the call before this reply: that one shows.
        applyView(seenViews[l.callId]?.view?.takeIf { it.version > r.call.version } ?: r.call, reachableNow = true)
        val cur = current(l.callId)
        if (cur?.phase != CallPhase.ANSWERING) return
        val join = r.join
        if (join == null) {
            finish(CallEnd("Couldn't connect the call"), TelecomPort.ERROR)
            return
        }
        telecom.answered(l.callId)
        host.useMicrophone()
        ensureStream()
        startPolling(l.callId)
        sip.prepare(b.sip)
        sip.join(b.sip, join.extension, l.callId, clock() + JOIN_INBOUND_MS)
    }

    // ---- transcribe one call (contract 4.14) --------------------------------------------

    /**
     * Shows the switch's change at once and sends it; each PUT waits for the one before, so the
     * last choice is what Link keeps. Null when there is nothing to send.
     */
    private fun startTranscribe(on: Boolean): Job? {
        val ui = _call.value ?: return null
        if (ui.transcribe == null || ui.phase == CallPhase.ENDED || ui.callId.startsWith("local-")) return null
        if (ui.transcribe == on) return null
        if (!on && ui.transcribeLocked) return null
        val b = backend() ?: return null
        val callId = ui.callId
        val seq = ++transcribeSeq
        val sent = turn
        transcribeWanted = on
        transcribeRefused = null
        set(ui.copy(transcribe = on, transcribeFailed = false))
        val before = transcribePut
        val put = scope.launch {
            before?.join()
            putTranscribe(b, callId, on, seq, sent)
        }
        transcribePut = put
        return put
    }

    private suspend fun putTranscribe(b: CallBackend, callId: String, on: Boolean, seq: Long, turn: Long) {
        // A later change is on its way: it decides what the switch shows. The switch is the call's
        // (one choice per call, which its screened ring keeps); a new call starts a new [transcribeSeq].
        val latest = { seq == transcribeSeq && !oldAccount(turn) }
        try {
            val r = b.setTranscribe(callId, on)
            Log.i(TAG, "transcribe call=$callId on=$on")
            if (this.turn != turn) {
                if (oldAccount(turn)) return
                learnFrom(r.call)
                // A later ring of the call (the screened one): the view is the earlier ring's and
                // changes nothing, but Link took the change. The switch shows what Link says from
                // here on: the newer of this reply and the ring's own view, then each newer view.
                if (latest()) {
                    transcribeWanted = null
                    current(callId)?.let { cur ->
                        val says = view?.takeIf { it.callId == callId && it.version >= r.call.version } ?: r.call
                        withTranscribe(cur, says).takeIf { it != cur }?.let(::set)
                    }
                }
                return
            }
            if (latest()) transcribeWanted = null
            replyView(r.call, turn)
            // An event may have brought this version first: show what Link says now.
            if (latest()) current(callId)?.let { cur -> withTranscribe(cur, view).takeIf { it != cur }?.let(::set) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Log.i(TAG, "transcribe refused call=$callId: ${e.httpStatus} ${e.code}")
            if (e.httpStatus == 401) {
                unauthorized(turn)
                return
            }
            if (!latest()) return
            transcribeWanted = null
            when {
                // An older Link: no per-call switch.
                e.httpStatus == 404 -> {
                    transcribeUnsupported = true
                    current(callId)?.let { set(it.copy(transcribe = null, transcribeLocked = false, transcribeFailed = false)) }
                }
                // Recorded and connected: it stays on, and the switch says it couldn't be turned off.
                e.code == "transcribe_locked" -> {
                    transcribeRefused = true
                    current(callId)?.let { set(it.copy(transcribe = true, transcribeLocked = true, transcribeFailed = true)) }
                }
                else -> refusedTranscribe(callId)
            }
        } catch (e: Exception) {
            replyFailed(e, turn)
            if (!latest()) return
            transcribeWanted = null
            refusedTranscribe(callId)
        }
    }

    /** Link didn't take the change (or couldn't be reached): the switch shows what Link has, and says so. */
    private fun refusedTranscribe(callId: String) {
        val cur = current(callId) ?: return
        transcribeRefused = view?.takeIf { it.callId == callId }?.transcribe
        set(withTranscribe(cur, view))
    }

    /**
     * Waits for the switch's changes still out (at most [TRANSCRIBE_WAIT_MS]) before the call can
     * connect, so Link has the choice first. False when [callId] is no longer in [phase] after.
     */
    private suspend fun awaitTranscribe(callId: String, phase: CallPhase): Boolean {
        val put = transcribePut?.takeIf { it.isActive } ?: return true
        if (withTimeoutOrNull(TRANSCRIBE_WAIT_MS) { put.join() } == null) {
            Log.w(TAG, "transcribe call=$callId still out after ${TRANSCRIBE_WAIT_MS}ms; going on")
        }
        return current(callId)?.phase == phase
    }

    /**
     * [ui] with the per-call switch as [v] says: hidden without `transcribe` (an older Link), when
     * Link has no transcripts or answered 404. Once a recorded call is connected it shows on and
     * locked, also while a change to off is still out: Link records it, and the switch never says
     * otherwise.
     */
    private fun withTranscribe(ui: CallUi, v: CallView?): CallUi {
        val value = v?.transcribe
        if (value == null || transcribeUnsupported || !transcriptsOffered() || ui.phase == CallPhase.ENDED) {
            return if (ui.phase == CallPhase.ENDED) ui else ui.copy(transcribe = null, transcribeLocked = false, transcribeFailed = false)
        }
        val connected = ui.phase == CallPhase.CONNECTED || v.stateValue == CallState.CONNECTED
        val locked = connected && value
        val shown = if (locked) true else transcribeWanted ?: value
        // The refusal's words fit only while the switch still shows the value Link kept.
        val failed = transcribeWanted == null && transcribeRefused == shown
        return ui.copy(transcribe = shown, transcribeLocked = locked, transcribeFailed = failed)
    }

    /** A new call here: the assistant and transcribe state of the last one goes. */
    private fun resetCallState() {
        sentToAssistant = null
        transcribeUnsupported = false
        transcribeWanted = null
        transcribeRefused = null
        transcribePut = null
        // A PUT of the last call still out no longer decides anything.
        transcribeSeq++
    }

    // ---- outgoing -----------------------------------------------------------------------

    private suspend fun doPlace(raw: String, e164: String, transcribe: Boolean?) {
        val b = backend() ?: return
        val localId = "local-" + UUID.randomUUID()
        view = null
        telecomInactive = false
        mutedBeforeInactive = false
        resetCallState()
        // A new turn: a late reply for an earlier ring (Answer, Assistant) never ends this call.
        val sent = ++turn
        startAudio()
        val contact = contacts.find(e164)
        set(CallUi(localId, Direction.OUTBOUND, CallPhase.CALLING, number = e164, name = contact?.name, contactLabel = contact?.label, numberLoaded = true, turn = sent))
        host.showCall(_call.value!!)
        host.useMicrophone()
        Log.i(TAG, "placing to=${Redact.number(e164)}")
        val key = UUID.randomUUID().toString()
        // Runs on the main thread while POST /v1/calls is in flight.
        sip.prepare(b.sip)
        var resp: PlaceCallResponse? = null
        var tries = 0
        while (resp == null) {
            try {
                resp = b.place(raw, key)
                if (turn == sent) reachable(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // Only this call: hung up meanwhile, it may be another call that shows now.
                if (e.httpStatus == 401) unauthorized(sent) else if (stillOn(localId, sent) != null) finish(placeError(e), TelecomPort.ERROR)
                return
            } catch (e: Exception) {
                if (e.isPinMismatch()) {
                    if (!oldAccount(sent)) onPinMismatch()
                    if (stillOn(localId, sent) != null) finish(CallEnd("Couldn't place the call", "The Link server's key changed"), TelecomPort.ERROR)
                    return
                }
                tries++
                val cur = stillOn(localId, sent)
                if (tries >= PLACE_TRIES || cur?.phase != CallPhase.CALLING) {
                    if (cur != null) {
                        reachable(false)
                        finish(CallEnd("Couldn't place the call", "The Link server is out of reach"), TelecomPort.ERROR)
                    }
                    return
                }
                delay(1000L * tries)
            }
        }
        val callId = resp.call.callId
        val joinBy = clock() + JOIN_OUTBOUND_MS
        val cur = current(localId)
        if (cur == null || cur.phase != CallPhase.CALLING) {
            // Hung up while the request was in flight: the call exists now, so end it. Not with a
            // signed-out account's key: Link ends a call whose join never comes.
            if (!oldAccount(sent)) scope.launch { runCatching { b.hangup(callId) } }
            return
        }
        set(cur.copy(callId = callId))
        applyView(resp.call)
        val placed = current(callId) ?: cur.copy(callId = callId)
        telecom.addOutgoing(callId, TelecomCaller(CallerText.title(placed), e164), TelecomCall(placed.key))
        ensureStream()
        startPolling(callId)
        // The dialer's choice differs from Link's setting: changed for this call right after the
        // 201 (contract 4.3), and before the join, so the call can't connect (and be recorded) first.
        val linkSays = resp.call.transcribe
        if (transcribe != null && linkSays != null && transcribe != linkSays) {
            startTranscribe(transcribe)
            // Hung up meanwhile: that hung the call up on Link too.
            if (!awaitTranscribe(callId, CallPhase.CALLING)) return
        }
        sip.join(b.sip, resp.join.extension, callId, joinBy)
    }

    private fun placeError(e: ApiException): CallEnd {
        NumberRefusal.fromCode(e.code)?.let { return CallEnd(it.message) }
        return when {
            e.code == "line_busy" -> CallEnd("Another call is using the line.")
            e.httpStatus == 429 -> CallEnd("Too many calls in a short time. Try again in ${e.retryAfterS ?: 60} s.")
            e.httpStatus == 503 -> CallEnd("The line isn't available right now.")
            e.code == "device_disabled" -> CallEnd("This phone is paused on the server.")
            else -> CallEnd("Couldn't place the call")
        }
    }

    // ---- in call ------------------------------------------------------------------------

    private fun doHangup() {
        val ui = _call.value ?: return
        if (ui.phase == CallPhase.RINGING || ui.phase == CallPhase.ENDED) return
        val leg = sip.leg.value
        if (leg != null && leg.callId == ui.callId && !leg.isOver) {
            sip.hangup()
            guardJob?.cancel()
            guardJob = scope.launch {
                delay(HANGUP_GUARD_MS)
                if (current(ui.callId)?.phase != CallPhase.ENDED) {
                    serverHangup(ui.callId)
                    finish(ended(ui), TelecomPort.LOCAL)
                }
            }
        } else {
            serverHangup(ui.callId)
            finish(ended(ui), TelecomPort.LOCAL)
        }
    }

    private fun serverHangup(callId: String) {
        if (callId.startsWith("local-")) return
        val b = backend() ?: return
        scope.launch { runCatching { b.hangup(callId) } }
    }

    private fun doMute(muted: Boolean) {
        val ui = _call.value ?: return
        if (ui.phase == CallPhase.ENDED) return
        if (telecomInactive) {
            mutedBeforeInactive = muted
            return
        }
        sip.setMuted(muted)
        set(ui.copy(muted = muted))
    }

    private fun doBoost(boost: VoiceBoost) {
        val ui = activeAudio ?: return
        if (ui.boost == boost) return
        sip.setBoost(boost)
        set(ui.copy(boost = boost))
        Log.i(TAG, "louder call=${ui.callId} limit=${boost.db}dB")
    }

    private fun doSetInactive() {
        val ui = _call.value ?: return
        if (ui.phase == CallPhase.RINGING || ui.phase == CallPhase.ENDED || telecomInactive) return
        mutedBeforeInactive = ui.muted
        telecomInactive = true
        sip.setMuted(true)
        sip.setSpeakerMuted(true)
        set(ui.copy(muted = true))
        Log.i(TAG, "telecom inactive call=${ui.callId}; muted mic and speaker (wasMuted=$mutedBeforeInactive)")
    }

    private fun doSetActive() {
        if (!telecomInactive) return
        val restoreMuted = mutedBeforeInactive
        telecomInactive = false
        mutedBeforeInactive = false
        val ui = _call.value ?: return
        if (ui.phase == CallPhase.ENDED) return
        sip.setSpeakerMuted(false)
        sip.setMuted(restoreMuted)
        set(ui.copy(muted = restoreMuted))
        Log.i(TAG, "telecom active call=${ui.callId}; restored mute=$restoreMuted")
    }

    private fun onLeg(leg: SipLeg?) {
        val ui = _call.value ?: return
        if (leg == null || leg.callId != ui.callId || ui.phase == CallPhase.ENDED) return
        var next = ui.copy(
            muted = if (telecomInactive) true else leg.muted,
            boost = leg.boost,
            routes = leg.routes,
            route = leg.route ?: ui.route,
            codec = leg.codec?.let(CallRules::codecLabel) ?: ui.codec,
        )
        val live = ui.phase == CallPhase.ANSWERING || ui.phase == CallPhase.CALLING || ui.phase == CallPhase.CONNECTED
        when (leg.state) {
            SipLegState.CONNECTED -> if (ui.phase == CallPhase.ANSWERING || ui.phase == CallPhase.CALLING) {
                next = withTranscribe(next.copy(phase = CallPhase.CONNECTED, connectedAtMs = clock()), view)
                set(next)
                telecom.active(ui.callId)
                host.showCall(next)
                routesChanged(next, connected = true)
                flushHello()
                return
            }
            SipLegState.FAILED, SipLegState.ENDED -> if (live) {
                set(next)
                legOver(next, failed = leg.state == SipLegState.FAILED)
                return
            }
            else -> Unit
        }
        if (next != ui) set(next)
        if (live) routesChanged(next, connected = false)
    }

    /**
     * A connected leg ended: its quality report goes to Link once, best effort. Never retried and
     * never waited for: the call's end, the next call and everything else go on meanwhile, and
     * whatever Link answers changes nothing here.
     */
    private fun sendQuality(r: LegReport) {
        val b = backend() ?: return
        scope.launch {
            val outcome = try {
                withTimeoutOrNull(QUALITY_TIMEOUT_MS) { b.reportQuality(r.callId, r.report) }?.let { "sent" } ?: "timed out"
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                "HTTP ${e.httpStatus}"
            } catch (e: Exception) {
                if (e.isPinMismatch()) "pin mismatch" else "unavailable"
            }
            Log.i(TAG, "quality end=${r.report.end} delivery=$outcome")
        }
    }

    // ---- audio output -------------------------------------------------------------------

    private fun startAudio() {
        userChoseRoute = false
        requestedRoute = null
        routesKnown = false
        headsetPresent = false
        displayUnfolded = fold.watch { open -> scope.launch { onFold(open) } }
        // What a stopped screen saw before this call may be stale: the display decides until a screen reports.
        heldTabletop = false
        posture = PostureRules.effective(reportedPosture, displayUnfolded)
    }

    private fun stopAudio() {
        fold.stop()
        requestedRoute = null
    }

    /** The output can change once the leg exists and its outputs are known: calling, answering, connected. */
    private fun audioLive(ui: CallUi): Boolean =
        (ui.phase == CallPhase.CALLING || ui.phase == CallPhase.ANSWERING || ui.phase == CallPhase.CONNECTED) && ui.routes.isNotEmpty()

    /** The leg's outputs: when they are first known, at connect and when a headset goes, Speaker when unfolded decides again. */
    private fun routesChanged(ui: CallUi, connected: Boolean) {
        if (!audioLive(ui)) return
        val headset = RouteRules.hasHeadset(ui.routes)
        val first = !routesKnown
        val headsetGone = headsetPresent && !headset
        routesKnown = true
        headsetPresent = headset
        when {
            connected -> autoSpeaker("connect")
            first -> autoSpeaker("start")
            headsetGone -> autoSpeaker("headset gone")
        }
    }

    private fun onFold(open: Boolean) {
        val ui = _call.value ?: return
        if (ui.phase == CallPhase.ENDED || open == displayUnfolded) return
        displayUnfolded = open
        heldTabletop = false
        Log.i(TAG, "call=${ui.callId} display ${if (open) "unfolded" else "folded"}")
        postureChanged()
    }

    private fun onPostureReport(screen: String, reported: Posture?) {
        if (reported == null && postureScreen != screen) return
        val ui = _call.value
        val inCall = ui != null && ui.phase != CallPhase.ENDED
        // Only during a call is the display watched, so only then can a held tabletop be let go of in time.
        heldTabletop = reported == null && inCall && PostureRules.holdsTabletop(reportedPosture, displayUnfolded)
        reportedPosture = reported
        postureScreen = screen.takeIf { reported != null }
        if (!inCall) return
        postureChanged()
    }

    /** The posture may have changed (the display, or a call screen's report): the speaker follows it. */
    private fun postureChanged() {
        val ui = _call.value ?: return
        val now = PostureRules.effective(reportedPosture, displayUnfolded, heldTabletop)
        if (now == posture) return
        Log.i(TAG, "call=${ui.callId} posture $posture -> $now${if (reportedPosture == null) (if (heldTabletop) " (held)" else " (display)") else ""}")
        posture = now
        autoSpeaker(now.name.lowercase())
    }

    private fun autoSpeaker(reason: String) {
        val ui = _call.value ?: return
        if (!audioLive(ui)) return
        val want = AutoSpeakerPolicy.desired(
            posture = posture,
            speakerWhenUnfolded = speakerWhenUnfolded(),
            speakerWhenHalfFolded = speakerWhenHalfFolded(),
            headsetPresent = RouteRules.hasHeadset(ui.routes),
            userChose = userChoseRoute,
            current = ui.route?.type,
            speakerByFold = ui.speakerByFold,
        ) ?: return
        val route = RouteRules.find(ui.routes, want) ?: return
        Log.i(TAG, "route call=${ui.callId} ${ui.route?.type ?: "default"} -> $want by=$reason")
        val byFold = want == RouteType.SPEAKER
        if (ui.speakerByFold != byFold) set(ui.copy(speakerByFold = byFold))
        applyRoute(ui, route.id, route)
    }

    /** The person or the system picked the output: the speaker, if on, is no longer the fold's doing. */
    private fun notByFold() {
        val ui = _call.value ?: return
        if (ui.speakerByFold) set(ui.copy(speakerByFold = false))
    }

    private fun doSelectRoute(routeId: String) {
        val ui = _call.value ?: return
        if (!audioLive(ui)) return
        val route = ui.routes.firstOrNull { it.id == routeId }
        userChoseRoute = true
        notByFold()
        Log.i(TAG, "route call=${ui.callId} ${ui.route?.type ?: "default"} -> ${route?.type ?: "unknown"} by=user")
        applyRoute(ui, routeId, route)
    }

    private fun doToggleSpeaker() {
        val ui = _call.value ?: return
        if (!audioLive(ui)) return
        val button = RouteRules.button(ui.routes, ui.route) as? AudioButton.Speaker ?: return
        userChoseRoute = true
        notByFold()
        Log.i(TAG, "route call=${ui.callId} ${ui.route?.type ?: "default"} -> ${button.target.type} by=user (speaker ${if (button.on) "off" else "on"})")
        applyRoute(ui, button.target.id, button.target)
    }

    /**
     * Linphone plays the audio, so it switches first; Telecom, which keeps the call's
     * route for the system (headsets, the volume keys, its own UI), is asked for the
     * same endpoint once the call is registered with it.
     */
    private fun applyRoute(ui: CallUi, routeId: String, route: AudioRoute?) {
        sip.selectRoute(routeId)
        if (route != null && !ui.callId.startsWith("local-")) {
            requestedRoute = route.type
            telecom.requestRoute(ui.callId, route.type, route.name)
        }
    }

    /** Telecom moved the audio by itself: Linphone follows, so the call screen shows what plays. */
    private fun onTelecomEndpoint(type: RouteType, name: String) {
        val ui = _call.value ?: return
        if (!audioLive(ui)) return
        if (requestedRoute == type) {
            // The echo of Link's own request.
            requestedRoute = null
            return
        }
        requestedRoute = null
        if (ui.route?.type == type) {
            Log.i(TAG, "telecom endpoint call=${ui.callId} $type: in step")
            return
        }
        val match = RouteRules.find(ui.routes, type, name)
        if (match == null) {
            Log.w(TAG, "telecom endpoint call=${ui.callId} $type: Linphone has no such output (${ui.routes.map { it.type }})")
            return
        }
        Log.i(TAG, "route call=${ui.callId} ${ui.route?.type ?: "default"} -> $type by=system")
        notByFold()
        sip.selectRoute(match.id)
    }

    /** The SIP leg is gone: learn why from the server (briefly), then end. */
    private fun legOver(ui: CallUi, failed: Boolean) {
        val sent = turn
        scope.launch {
            val b = backend()
            val final = if (b == null || ui.callId.startsWith("local-")) null else withTimeoutOrNull(FINAL_VIEW_MS) {
                runCatching { b.call(ui.callId) }.getOrNull()
            }
            // Only the call whose leg this was.
            val cur = stillOn(ui.callId, sent) ?: return@launch
            if (cur.phase == CallPhase.ENDED) return@launch
            if (final != null && final.stateValue == CallState.ENDED) {
                view = final
                finish(summary(final, cur), causeOf(final))
            } else if (final != null && final.stateValue == CallState.ASSISTANT && cur.connectedAtMs == null) {
                // The join didn't come up: Link gave the call back to the assistant (contract 4.16).
                view = final
                finish(CallRules.BACK_TO_ASSISTANT, TelecomPort.ERROR)
            } else {
                serverHangup(ui.callId)
                finish(if (failed && cur.connectedAtMs == null) CallEnd("Couldn't connect the call") else ended(cur), if (failed) TelecomPort.ERROR else TelecomPort.LOCAL)
            }
        }
    }

    // ---- server views -------------------------------------------------------------------

    private fun ensureStream() {
        if (pinMismatch || streamJob?.isActive == true) return
        streamJob = scope.launch {
            var backoff = 1000L
            while (isActive && wantStream() && !pinMismatch) {
                val b = backend() ?: break
                try {
                    b.events(
                        // The call shown here hears it after the hello's views (or its read), so a ring
                        // they end isn't posted again as reachable just before.
                        onConnected = { scope.launch { streamConnected = true; backoff = 1000L; reachable(true, call = false) } },
                        onEvent = { e -> withContext(confined) { onEvent(e) } },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    if (e.httpStatus == 401) {
                        streamConnected = false
                        unauthorized()
                        break
                    }
                } catch (e: Exception) {
                    if (e.isPinMismatch()) {
                        streamConnected = false
                        onPinMismatch()
                        break
                    }
                    // Polling is the judge while the stream is down; a recent answer wins.
                    if (!streamConnected && clock() - lastOkAtMs > STALE_MS) reachable(false)
                }
                streamConnected = false
                if (!wantStream() || pinMismatch) break
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(8000L)
            }
            streamConnected = false
        }
    }

    private fun wantStream(): Boolean =
        foreground || _live.value != null || (_call.value?.let { it.phase != CallPhase.ENDED } ?: false)

    private fun maybeStopStream() {
        if (wantStream()) return
        streamJob?.cancel()
        streamJob = null
        streamConnected = false
    }

    private fun startPolling(callId: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            delay(FIRST_POLL_MS)
            while (isActive && !pinMismatch) {
                val ui = current(callId) ?: break
                if (ui.phase == CallPhase.ENDED) break
                if (!streamConnected) poll(callId)
                delay(POLL_MS)
            }
        }
    }

    private suspend fun poll(callId: String) {
        val b = backend() ?: return
        val sent = turn
        try {
            // The view first, then “reachable”: a ring this view ends isn't posted again just before.
            replyView(b.call(callId), sent, see = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            // Link answered, if not with the call.
            if (e.httpStatus == 401) unauthorized(sent) else if (turn == sent) reachable(true)
        } catch (e: Exception) {
            replyFailed(e, sent)
        }
    }

    private suspend fun onEvent(e: LinkEvent) {
        when (e) {
            is LinkEvent.Hello -> {
                // Reloading texts, favourites and deletes competes with a call being set up:
                // after it connects or ends instead.
                if (settingUp(_call.value)) helloDeferred = true else listener.onStreamHello()
                // The assistant's call: gone when the hello no longer lists it.
                _assistantCall.value?.let { a -> if (e.hello.activeCalls.none { it.callId == a.callId }) clearAssistantCall() }
                e.hello.activeCalls.forEach { handleView(it) }
                val ui = _call.value
                if (ui != null && ui.phase != CallPhase.ENDED && !ui.callId.startsWith("local-") &&
                    e.hello.activeCalls.none { it.callId == ui.callId }
                ) {
                    poll(ui.callId)
                } else {
                    // The stream is up: after the views, so a ring they end isn't posted again first.
                    reachable(true)
                }
                // The live view reads again what was said while the stream was down; a call the
                // hello no longer lists is read on its own (it ended, or the view says where it is).
                _live.value?.let { l ->
                    if (e.hello.activeCalls.any { it.callId == l.callId }) reloadLiveTranscript() else reloadLive()
                }
            }
            is LinkEvent.Call -> handleView(e.call)
            is LinkEvent.Device -> listener.onDevice(e.device)
            is LinkEvent.Sms -> listener.onSms(e.message)
            is LinkEvent.Favourites -> listener.onFavourites(e.version)
            is LinkEvent.Deleted -> listener.onDeleted(e.event)
            is LinkEvent.Settings -> listener.onSettings(e.version)
            is LinkEvent.Transcript -> listener.onTranscript(e.event)
            is LinkEvent.LiveTranscript -> onLiveTranscript(e.event)
            is LinkEvent.WhatsApp -> listener.onWhatsApp(e.event)
        }
    }

    /** What every view of a call tells beyond this phone's own call: the assistant's bar, the live view, its notice. */
    private fun seeView(v: CallView) {
        learnFrom(v)
        remember(v)
        trackAssistant(v)
        trackLive(v)
        val over = v.stateValue == CallState.ENDED ||
            v.deviceValue == DeviceCallState.ANSWERED || v.deviceValue == DeviceCallState.ANSWERED_ELSEWHERE
        if (v.assistant != null && over) listener.onAssistantCallOver(v.callId)
    }

    private fun handleView(v: CallView) {
        // Older than a view this phone has of the call: it changes nothing here and never rings.
        val newest = seenViews[v.callId]?.view
        if (newest != null && v.version < newest.version) {
            learnFrom(v)
            return
        }
        // The newest ring seen before this view (contract 4.2, Rings).
        val newestRing = newestRings[v.callId]
        seeView(v)
        val ui = _call.value
        // The ring of a call the assistant put through (contract 4.16), a second ring of the call.
        val screenedRing = v.directionValue == Direction.INBOUND && v.deviceValue == DeviceCallState.RINGING &&
            v.stateValue == CallState.SCREENING
        if (ui != null && ui.callId == v.callId && !(screenedRing && ui.phase == CallPhase.ENDED && !ui.screened)) {
            applyView(v)
            return
        }
        // A call ringing for this phone that no push announced (the app is open): ring it too.
        val idle = ui == null || ui.phase == CallPhase.ENDED
        if (idle && v.directionValue == Direction.INBOUND && v.deviceValue == DeviceCallState.RINGING &&
            (v.stateValue == CallState.RINGING || screenedRing)
        ) {
            val now = clock()
            // A ring this phone already knows is over never rings again: an older ring than one seen,
            // or one a call.ended push or a view ended (a view can come late, from a read or a hello).
            val ended = if (screenedRing) PushMessage.screenedKey(v.callId, PushMessage.Kind.ENDED) else "${v.callId}|${PushMessage.Kind.ENDED.wire}"
            if (ringKnownOver(v.callId, v.ring, newestRing) || dedupe.seen(ended, now)) {
                Log.i(TAG, "not ringing call=${v.callId} ring=${v.ring}: that ring is over")
                return
            }
            val key = if (screenedRing) PushMessage.screenedKey(v.callId, PushMessage.Kind.INCOMING) else "${v.callId}|${PushMessage.Kind.INCOMING.wire}"
            if (!dedupe.firstTime(key, now)) return
            saveDedupe(dedupe.snapshot())
            val expires = v.ringExpiresAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
                ?: (now + DEFAULT_RING_MS)
            // The view already names the caller: the first CallStyle post and Core-Telecom get the
            // number (tel:) and the name, as with a push's caller (Do Not Disturb decides on these).
            val caller = PushCaller(v.remote.shownNumber.orEmpty())
            startIncoming(v.callId, expires, caller, withheld = v.remote.presentationValue == Presentation.RESTRICTED, screened = screenedRing, ring = v.ring)
            applyView(v)
        }
    }

    /**
     * A call the assistant is talking on (state `assistant`), shown with “The assistant is
     * answering”, as on the iPhone. Any other state of that call takes it away, also `screening`
     * (the phones ring then), and a later `assistant` brings it back. Versions only move
     * forward, as for this phone's own call.
     */
    private fun trackAssistant(v: CallView) {
        val cur = _assistantCall.value
        val same = cur?.callId == v.callId
        if (same && v.version <= assistantVersion) return
        assistantGone?.let { (id, version) -> if (id == v.callId && v.version <= version) return }
        val withAssistant = v.directionValue == Direction.INBOUND && v.stateValue == CallState.ASSISTANT
        if (!withAssistant) {
            if (same) {
                clearAssistantCall()
                assistantGone = v.callId to v.version
            }
            return
        }
        assistantVersion = v.version
        val number = v.remote.shownNumber
        val next = AssistantCallUi(
            callId = v.callId,
            number = number,
            name = number?.let(contacts::find)?.name,
            withheld = v.remote.presentationValue == Presentation.RESTRICTED,
            suspectedSpam = v.suspectedSpam == true || (same && cur?.suspectedSpam == true),
        )
        if (next != cur) {
            _assistantCall.value = next
            if (!same) Log.i(TAG, "assistant has call=${v.callId}")
        }
        // A stream that stops telling: the bar goes after the assistant's longest call.
        assistantExpiry?.cancel()
        assistantExpiry = scope.launch {
            delay(ASSISTANT_SHOWN_MS)
            if (_assistantCall.value?.callId == v.callId) clearAssistantCall()
        }
    }

    private fun clearAssistantCall() {
        _assistantCall.value?.let { assistantGone = it.callId to assistantVersion }
        assistantExpiry?.cancel()
        assistantExpiry = null
        assistantVersion = 0L
        _assistantCall.value = null
    }

    private fun applyView(v: CallView, reachableNow: Boolean = false) {
        learnFrom(v)
        // Never over a newer view of the call, also across its rings (a reply can come late).
        val newest = seenViews[v.callId]?.view
        if (newest != null && v.version < newest.version) return
        remember(v)
        if (_call.value?.callId != v.callId || !CallRules.newer(view, v)) return
        view = v
        // The put-through's view for the ring still showing here: it is the screened ring now.
        if (v.stateValue == CallState.SCREENING && v.directionValue == Direction.INBOUND) {
            ringIsScreened(v.callId, v.ringExpiresAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }, v.ring)
        }
        val ui = _call.value ?: return
        val number = v.remote.shownNumber ?: ui.number
        // A name from the push's own lookup stays until the index knows better.
        val contact = number?.let(contacts::find)
        val keep = number == ui.number && contact == null
        // What the caller told the assistant: from the view only, while this is its screened ring.
        val screening = v.assistant?.screening?.takeIf { ui.screened }
        val next = ui.copy(
            number = number,
            name = if (keep) ui.name else contact?.name,
            contactLabel = if (keep) ui.contactLabel else contact?.label,
            withheld = v.remote.presentationValue == Presentation.RESTRICTED,
            numberLoaded = true,
            screenedName = screening?.callerName?.takeIf { it.isNotBlank() } ?: ui.screenedName,
            screenedReason = screening?.reason?.takeIf { it.isNotBlank() } ?: ui.screenedReason,
            // The label can come while it rings (contract 4.19): the ring goes on, its notification updates in place.
            suspectedSpam = ui.suspectedSpam || v.suspectedSpam == true,
            // A reply from Link: it is reachable, said in the same post as the view (or none when it ends the ring).
            serverReachable = ui.serverReachable || reachableNow,
            // Only what the screens say: the join, Telecom and the controls go on as without it.
            audioPending = v.audioPending == true,
        ).let { numbered(it, v.ring) }.let { withTranscribe(it, v) }
        if (next.audioPending != ui.audioPending) Log.i(TAG, "audio pending=${next.audioPending}")
        // How this view ends the call here, if it does; the ended call keeps what the view added (the label).
        // The screened ring follows only views from the put-through on: an older one (still queued,
        // or read late) never ends it, unless the call ended.
        val end: Pair<CallEnd, Int>? = if (next.screened && !putThrough(v) && v.stateValue != CallState.ENDED) null else when (next.phase) {
            CallPhase.RINGING ->
                if (CallRules.stopsRinging(v) && v.deviceValue != DeviceCallState.ANSWERED) endFor(next, CallRules.endOf(v)) to causeOf(v) else null
            CallPhase.ANSWERING, CallPhase.CALLING, CallPhase.CONNECTED -> when {
                v.stateValue == CallState.ENDED -> summary(v, next) to causeOf(v)
                // This phone's Answer is still on its way and Link says it can no longer win: Link took
                // the call to the assistant (contract 4.19 does so about a second into the ring), or
                // another phone answered first (4.2). Quietly, as for the ring: no missed-call notice,
                // and the Answer's late reply (none, or a 409) changes nothing.
                next.phase == CallPhase.ANSWERING && answerOut == (next.callId to turn) &&
                    (v.deviceValue == DeviceCallState.ASSISTANT || v.deviceValue == DeviceCallState.ANSWERED_ELSEWHERE) ->
                    endFor(next, CallRules.endOf(v)) to causeOf(v)
                // This phone's join didn't come up in time: the assistant has the call again (contract 4.16).
                next.phase == CallPhase.ANSWERING && v.stateValue == CallState.ASSISTANT && v.deviceValue == DeviceCallState.ASSISTANT ->
                    CallRules.BACK_TO_ASSISTANT to TelecomPort.ERROR
                else -> null
            }
            CallPhase.ENDED -> null
        }
        if (next != ui) {
            set(next)
            // Not posted again when the same view ends it: the notification goes at once.
            if (next.phase != CallPhase.ENDED && end == null) host.showCall(next)
        }
        // finish() hangs up this call's SIP leg too.
        end?.let { (e, cause) -> finish(e, cause) }
    }

    /** Keeps [v] as the newest view of its call seen here, for [ringOver]; the oldest go first. */
    private fun remember(v: CallView) {
        noteRing(v.callId, v.ring)
        noteOver(v)
        val had = seenViews[v.callId]
        val screening = had?.screening == true || putThrough(v)
        if (had != null && had.view.version >= v.version) {
            if (screening && !had.screening) seenViews[v.callId] = had.copy(screening = true)
            return
        }
        seenViews.remove(v.callId)
        seenViews[v.callId] = Seen(v, screening)
        while (seenViews.size > SEEN_VIEWS) seenViews.remove(seenViews.keys.first())
    }

    // ---- ending -------------------------------------------------------------------------

    private fun finish(end: CallEnd, cause: Int) {
        val ui = _call.value ?: return
        if (ui.phase == CallPhase.ENDED) return
        ringJob?.cancel()
        pollJob?.cancel()
        guardJob?.cancel()
        if (telecomInactive) {
            telecomInactive = false
            mutedBeforeInactive = false
            sip.setSpeakerMuted(false)
        }
        val leg = sip.leg.value
        if (leg != null && leg.callId == ui.callId && !leg.isOver) sip.hangup()
        stopAudio()
        val done = ui.copy(phase = CallPhase.ENDED, ringing = false, end = end)
        _call.value = done
        val shownEnd = ++endSeq
        Log.i(TAG, "ended call=${ui.callId}: ${end.title}")
        telecom.disconnect(ui.callId, cause)
        host.clearCall()
        if (end.missed && ui.isIncoming) host.missed(done)
        // Prepared for a join that never came (declined, missed, answered elsewhere): stop it.
        if (leg == null || leg.callId != ui.callId) sip.unprepare()
        flushHello()
        maybeStopStream()
        scope.launch {
            delay(END_SHOWN_MS)
            // This end, still showing: a view may have added to it since (the label), so not by identity.
            if (endSeq == shownEnd && _call.value?.let { it.callId == done.callId && it.phase == CallPhase.ENDED } == true) {
                _call.value = null
                sip.reset()
                listener.onCallFinished()
            }
        }
    }

    /** A screened ring the assistant took back says so; anything else as it is. */
    private fun endFor(ui: CallUi, end: CallEnd): CallEnd = when {
        end != CallRules.ASSISTANT_ANSWERED -> end
        ui.screened -> CallRules.ASSISTANT_BACK
        sentToAssistant == ui.callId -> CallRules.SENT_TO_ASSISTANT
        else -> end
    }

    private fun summary(v: CallView, ui: CallUi): CallEnd =
        if (ui.connectedAtMs != null) ended(ui) else CallRules.endOf(v)

    private fun ended(ui: CallUi): CallEnd =
        CallEnd("Call ended", ui.connectedAtMs?.let { CallRules.timer(clock() - it) })

    private fun causeOf(v: CallView): Int = when (v.deviceValue) {
        DeviceCallState.ANSWERED_ELSEWHERE -> TelecomPort.ANSWERED_ELSEWHERE
        DeviceCallState.DECLINED -> TelecomPort.REJECTED
        DeviceCallState.CLEARED -> TelecomPort.MISSED
        // The assistant answered: not a missed call (contract 4.16).
        DeviceCallState.ASSISTANT -> TelecomPort.ANSWERED_ELSEWHERE
        else -> TelecomPort.REMOTE
    }

    private fun causeFor(reason: nl.digitalpals.link.api.EndReason?): Int = when (reason) {
        nl.digitalpals.link.api.EndReason.ANSWERED_ELSEWHERE, nl.digitalpals.link.api.EndReason.ASSISTANT -> TelecomPort.ANSWERED_ELSEWHERE
        nl.digitalpals.link.api.EndReason.DECLINED -> TelecomPort.REJECTED
        else -> TelecomPort.MISSED
    }

    private fun unauthorized() {
        finish(CallEnd("This phone was signed out"), TelecomPort.ERROR)
        listener.onUnauthorized()
    }

    /** Link answered (or not). [call]: the call shown here hears it too (else it waits for the view on its way). */
    private fun reachable(ok: Boolean, call: Boolean = true) {
        if (ok) {
            pinMismatch = false
            lastOkAtMs = clock()
        }
        listener.onReachable(ok)
        if (!call) return
        val ui = _call.value ?: return
        if (ui.serverReachable != ok && ui.phase != CallPhase.ENDED) {
            set(ui.copy(serverReachable = ok))
            if (ui.phase == CallPhase.RINGING) host.showCall(_call.value!!)
        }
    }

    private fun onPinMismatch() {
        pinMismatch = true
        listener.onPinMismatch()
        val ui = _call.value ?: return
        if (ui.serverReachable && ui.phase != CallPhase.ENDED) {
            set(ui.copy(serverReachable = false))
            if (ui.phase == CallPhase.RINGING) host.showCall(_call.value!!)
        }
    }

    private fun current(callId: String): CallUi? = _call.value?.takeIf { it.callId == callId }

    /** [callId] while [turn], the one a request was sent in, is still current: else its reply is for an earlier ring or call. */
    private fun stillOn(callId: String, turn: Long): CallUi? = current(callId)?.takeIf { this.turn == turn }

    /**
     * The view a reply brings, for the request sent in [turn]. Only while that turn is current, and
     * never over a newer view of the call ([applyView]); then Link counts as reachable, in the same
     * post as the view, so a ring the view ends isn't posted again first. False for a late reply:
     * only what it says about Link's routes is kept. [see]: also what the view tells beyond this
     * phone's own call (the assistant's bar, the live view), as for a read of the call.
     */
    private fun replyView(v: CallView, turn: Long, see: Boolean = false): Boolean {
        if (this.turn != turn) {
            if (!oldAccount(turn)) learnFrom(v)
            return false
        }
        if (see) seeView(v)
        applyView(v, reachableNow = true)
        reachable(true)
        return true
    }

    /**
     * A request sent in [turn] got no answer: Link is out of reach for the call shown only while
     * that turn is current (a late failure never turns a later ring's Decline into Silence). A
     * changed server key counts whatever the turn. False for a late failure.
     */
    private fun replyFailed(e: Exception, turn: Long): Boolean {
        if (oldAccount(turn)) return false
        if (e.isPinMismatch()) onPinMismatch() else if (this.turn == turn) reachable(false)
        return this.turn == turn
    }

    /** Sent in [turn], before this phone signed out: the account signed out's, and its reply does nothing. */
    private fun oldAccount(turn: Long): Boolean = turn < signedOutTurn

    /** A 401 for a request sent in [turn]: signs this phone out, unless it was the account signed out already. */
    private fun unauthorized(turn: Long) {
        if (!oldAccount(turn)) unauthorized()
    }

    /** Ringing, answering or calling: the moments a reload would slow down. */
    private fun settingUp(ui: CallUi?): Boolean =
        ui != null && (ui.phase == CallPhase.RINGING || ui.phase == CallPhase.ANSWERING || ui.phase == CallPhase.CALLING)

    /** A stream hello that came while a call was being set up: its reloads, now. */
    private fun flushHello() {
        if (!helloDeferred) return
        helloDeferred = false
        listener.onStreamHello()
    }

    private fun set(ui: CallUi) {
        _call.value = ui
    }

    companion object {
        private const val TAG = "LinkCall"
        const val JOIN_INBOUND_MS = 10_000L
        const val JOIN_OUTBOUND_MS = 15_000L
        const val FIRST_POLL_MS = 3_000L
        const val POLL_MS = 2_000L
        const val HANGUP_GUARD_MS = 3_000L
        const val FINAL_VIEW_MS = 2_500L
        const val END_SHOWN_MS = 1_500L

        /** How long a leg's quality report may take before it is dropped. */
        const val QUALITY_TIMEOUT_MS = 10_000L

        /** How many calls' views [CallManager] keeps to tell a late push from a ring (a handful is plenty). */
        const val SEEN_VIEWS = 32
        const val DEFAULT_RING_MS = 45_000L
        const val PLACE_TRIES = 3
        const val STALE_MS = 5_000L

        /** How long Answer and the dialer's join wait for a Transcribe change still out (contract 4.14). */
        const val TRANSCRIBE_WAIT_MS = 5_000L

        /** Reads in a row of a live transcript whose answers still leave a gap. */
        const val LIVE_REREADS = 2

        /** The assistant's longest call and a put-through's ring (contract 4.16), and some slack. */
        const val ASSISTANT_SHOWN_MS = 6 * 60_000L
    }
}
