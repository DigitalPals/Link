package nl.digitalpals.link.call

import java.io.IOException
import java.security.cert.CertificateException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.AnswerResponse
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.AssistantResponse
import nl.digitalpals.link.api.AssistantScreening
import nl.digitalpals.link.api.CallAssistant
import nl.digitalpals.link.api.CallQualityReport
import nl.digitalpals.link.api.RingReport
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.DeclineResponse
import nl.digitalpals.link.api.HangupResponse
import nl.digitalpals.link.api.HelloEvent
import nl.digitalpals.link.api.LinkEvent
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.LiveSegment
import nl.digitalpals.link.api.LiveTranscript
import nl.digitalpals.link.api.LiveTranscriptEvent
import nl.digitalpals.link.api.PlaceCallResponse
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.api.TranscribeResponse
import nl.digitalpals.link.domain.AssistantLiveRules
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.CallKey
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.LiveStage
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.ContactMatch
import nl.digitalpals.link.domain.Posture
import nl.digitalpals.link.domain.PushCaller
import nl.digitalpals.link.domain.PushDedupe
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.domain.VoiceBoost
import nl.digitalpals.link.sip.LegReport
import nl.digitalpals.link.sip.SipConfig
import nl.digitalpals.link.sip.SipEngine
import nl.digitalpals.link.sip.SipLeg
import nl.digitalpals.link.sip.SipLegState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The call flows of design README section 5 against fakes for the call
 * service, SIP, Core-Telecom and the notifications. Time is virtual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallManagerTest {
    private val callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
    private val outId = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"
    private val base = 1_796_936_645_000L // push sent_at_ms
    private val sipConfig = SipConfig("10.42.0.40", 5060, "dev-x", "pw", "link", listOf("tcp", "udp"))

    private fun view(
        version: Long,
        state: String,
        device: String,
        reason: String? = null,
        id: String = callId,
        direction: String = "inbound",
        number: String? = "+31201234567",
        presentation: String = "allowed",
    ) = CallView(id, version, direction, state, reason, device, RemoteParty(number, presentation), createdAt = "2026-12-10T21:04:05Z",
        ringExpiresAt = "2026-12-10T21:05:05Z")

    private fun incomingPush(id: String = callId, expiresInS: Long = 60) = PushMessage(PushMessage.Kind.INCOMING, id, base / 1000 + expiresInS, base, null)

    private fun endedPush(reason: String) =
        PushMessage.parse(mapOf("v" to "1", "kind" to "call.ended", "call_id" to callId, "reason" to reason, "expires_at" to "${base / 1000 + 74}"))!!

    // ---- fakes ----

    class FakeBackend(override val sip: SipConfig) : CallBackend {
        override val deviceId = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"
        val log = mutableListOf<String>()
        val placeKeys = mutableListOf<String>()
        var callView: suspend (String) -> CallView = { throw IOException("offline") }
        var answerResult: suspend (String) -> AnswerResponse = { throw IOException("offline") }
        var placeResult: suspend (String) -> PlaceCallResponse = { throw IOException("offline") }
        var assistantResult: suspend (String) -> AssistantResponse = { throw IOException("offline") }
        var pickupResult: suspend (String) -> AnswerResponse = { throw IOException("offline") }
        var liveResult: suspend (String) -> LiveTranscript = { throw IOException("offline") }
        var transcribeResult: suspend (String, Boolean) -> TranscribeResponse = { _, _ -> throw IOException("offline") }
        /** The first names sent with POST /assistant, null for none. */
        val firstNames = mutableListOf<String?>()
        /** The ring each answer, decline and assistant request named (contract 4.2, Rings): "answer 1", "decline null". */
        val rings = mutableListOf<String>()
        var streamConnects = true
        var streamError: (() -> Exception)? = null
        var streamAttempts = 0
        val events = Channel<LinkEvent>(Channel.UNLIMITED)

        override suspend fun call(callId: String): CallView { log += "GET $callId"; return callView(callId) }
        override suspend fun answer(callId: String, ring: Int?): AnswerResponse { log += "answer"; rings += "answer $ring"; return answerResult(callId) }
        var declineResult: suspend (String) -> DeclineResponse = { throw IOException("ignored") }
        override suspend fun decline(callId: String, ring: Int?): DeclineResponse { log += "decline"; rings += "decline $ring"; return declineResult(callId) }
        override suspend fun hangup(callId: String): HangupResponse { log += "hangup $callId"; throw IOException("ignored") }
        override suspend fun place(to: String, idempotencyKey: String): PlaceCallResponse {
            log += "place $to"; placeKeys += idempotencyKey; return placeResult(to)
        }
        override suspend fun sendToAssistant(callId: String, firstName: String?, ring: Int?): AssistantResponse {
            log += "assistant"; firstNames += firstName; rings += "assistant $ring"; return assistantResult(callId)
        }
        override suspend fun pickup(callId: String): AnswerResponse { log += "pickup"; return pickupResult(callId) }
        override suspend fun liveTranscript(callId: String): LiveTranscript { log += "live $callId"; return liveResult(callId) }
        override suspend fun setTranscribe(callId: String, enabled: Boolean): TranscribeResponse {
            log += "transcribe $enabled"; return transcribeResult(callId, enabled)
        }
        val ringReports = mutableListOf<Pair<String, RingReport>>()
        var ringResult: suspend () -> Unit = {}
        override suspend fun reportRing(callId: String, report: RingReport) {
            ringReports += callId to report
            ringResult()
        }
        /** Every quality report sent, as (call id, body); [qualityResult] answers it. */
        val qualities = mutableListOf<Pair<String, CallQualityReport>>()
        var qualityResult: suspend () -> Unit = {}
        override suspend fun reportQuality(callId: String, report: CallQualityReport) {
            qualities += callId to report; qualityResult()
        }

        override suspend fun events(onConnected: () -> Unit, onEvent: suspend (LinkEvent) -> Unit) {
            streamAttempts++
            streamError?.let { throw it() }
            if (!streamConnects) throw IOException("no route to host")
            onConnected()
            for (e in events) onEvent(e)
            awaitCancellation()
        }
    }

    class FakeSip : SipEngine {
        val flow = MutableStateFlow<SipLeg?>(null)
        override val leg: StateFlow<SipLeg?> = flow
        /** What the engine reports for a connected leg at its end. */
        val reportFlow = MutableSharedFlow<LegReport>(extraBufferCapacity = 8)
        override val reports: Flow<LegReport> = reportFlow
        val log = mutableListOf<String>()
        /** prepare and unprepare, apart from [log]: the other tests' SIP logs stay as they were. */
        val warm = mutableListOf<String>()
        var failJoinImmediately: String? = null
        override fun prepare(config: SipConfig) { warm += "prepare ${config.username}"; hosts += "prepare ${config.host}" }
        override fun unprepare() { warm += "unprepare" }
        /** The host of every prepare and join, apart from [log]. */
        val hosts = mutableListOf<String>()
        override fun join(config: SipConfig, extension: String, callId: String, deadlineAtMs: Long) {
            log += "join $extension $callId"
            hosts += "join ${config.host}"
            val immediateFailure = failJoinImmediately
            flow.value = if (immediateFailure != null) {
                SipLeg(callId, SipLegState.FAILED, failure = immediateFailure)
            } else {
                SipLeg(callId, SipLegState.DIALING)
            }
        }
        override fun hangup() {
            log += "hangup"
            flow.value?.let { flow.value = it.copy(state = SipLegState.ENDED) }
        }
        override fun setMuted(muted: Boolean) {
            log += "mute $muted"
            flow.value?.let { flow.value = it.copy(muted = muted) }
        }
        override fun setSpeakerMuted(muted: Boolean) {
            log += "speakerMute $muted"
        }
        override fun setBoost(boost: VoiceBoost) {
            log += "louder $boost"
            flow.value?.let { flow.value = it.copy(boost = boost) }
        }
        override fun sendDtmf(digit: Char) { log += "dtmf $digit" }
        override fun selectRoute(routeId: String) { log += "route $routeId" }
        override suspend fun checkAccount(config: SipConfig) = true
        override fun reset() { flow.value = null }
        fun state(s: SipLegState, codec: String? = null) {
            flow.value = flow.value!!.copy(state = s, codec = codec ?: flow.value!!.codec)
        }
    }

    class FakeTelecom : TelecomPort {
        val log = mutableListOf<String>()
        val callers = mutableListOf<TelecomCaller>()
        /** The last Telecom call's callbacks. */
        var callbacks: TelecomPort.Callbacks? = null
        /** Every Telecom call's callbacks, oldest first: a ring's old Telecom call can still call back. */
        val added = mutableListOf<TelecomPort.Callbacks>()
        /** The Telecom calls Telecom still has, by call id, as TelecomBridge keeps them. */
        private val open = mutableMapOf<String, TelecomPort.Callbacks>()
        override fun addIncoming(callId: String, caller: TelecomCaller, callbacks: TelecomPort.Callbacks) {
            log += "incoming"; callers += caller; this.callbacks = callbacks; added += callbacks; open[callId] = callbacks
        }
        override fun addOutgoing(callId: String, caller: TelecomCaller, callbacks: TelecomPort.Callbacks) {
            log += "outgoing ${caller.number}"; callers += caller; this.callbacks = callbacks; added += callbacks; open[callId] = callbacks
        }
        override fun answered(callId: String) { log += "answered" }
        override fun active(callId: String) { log += "active" }
        override fun disconnect(callId: String, cause: Int) { log += "disconnect $cause"; open.remove(callId) }
        /** Asked to close a Telecom call: "close" even when Telecom no longer has it, "closed" when it did. */
        override fun close(callbacks: TelecomPort.Callbacks, cause: Int) {
            log += "close $cause"
            val id = open.entries.firstOrNull { it.value === callbacks }?.key ?: return
            open.remove(id)
            log += "closed $cause"
        }
        /** Whether Telecom still has the call added with [callbacks]. */
        fun isOpen(callbacks: TelecomPort.Callbacks): Boolean = open.values.any { it === callbacks }
        val routes = mutableListOf<String>()
        override fun requestRoute(callId: String, type: RouteType, name: String?) { routes += "$type $callId" }
    }

    class FakeFold(var open: Boolean = false) : FoldPort {
        var onChange: ((Boolean) -> Unit)? = null
        var watching = false
        override fun watch(onChange: (Boolean) -> Unit): Boolean {
            this.onChange = onChange
            watching = true
            return open
        }
        override fun stop() { watching = false }
        fun set(unfolded: Boolean) {
            open = unfolded
            onChange?.invoke(unfolded)
        }
    }

    class FakeHost : CallHost {
        val shown = mutableListOf<CallUi>()
        val missed = mutableListOf<CallUi>()
        var mic = false
        var cleared = 0
        override fun showCall(ui: CallUi): Boolean = shown.add(ui)
        override suspend fun ringSoundState() = "vibrate"
        override fun useMicrophone() { mic = true }
        override fun missed(ui: CallUi) { missed += ui }
        override fun clearCall() { cleared++ }
    }

    class Listener : CallManager.Listener {
        var unauthorized = 0
        var finished = 0
        var pinMismatch = 0
        var hellos = 0
        val liveShown = mutableListOf<String>()
        val over = mutableListOf<String>()
        override fun onStreamHello() { hellos++ }
        override fun onLiveShown(callId: String) { liveShown += callId }
        override fun onAssistantCallOver(callId: String) { over += callId }
        override fun onUnauthorized() { unauthorized++ }
        override fun onCallFinished() { finished++ }
        override fun onPinMismatch() { pinMismatch++ }
    }

    private inner class Rig(scope: TestScope, contacts: ContactLookup = ContactLookup.NONE, unfolded: Boolean = false, handoff: Boolean? = null) {
        /** What `backend()` returns; replaced to move the phone to another server address. */
        var backend = FakeBackend(sipConfig)
        val sip = FakeSip()
        val telecom = FakeTelecom()
        val fold = FakeFold(unfolded)
        var speakerWhenUnfolded = true
        var speakerWhenHalfFolded = true
        val host = FakeHost()
        val listener = Listener()
        var saved: Map<String, Long> = emptyMap()
        var enrolled = true
        var assistant = false
        var transcripts = true
        var givenNames: Map<String, String> = emptyMap()
        /** Link chooses the server's address again (contract 3.1); true when it switched. */
        var reroute: suspend () -> Boolean = { false }
        var reroutes = 0
        val manager = CallManager(
            scope = scope.backgroundScope,
            backend = { if (enrolled) backend else null },
            sip = sip,
            telecom = telecom,
            host = host,
            dedupe = PushDedupe(),
            saveDedupe = { saved = it },
            clock = { base + scope.testScheduler.currentTime },
            listener = listener,
            contacts = contacts,
            fold = fold,
            speakerWhenUnfolded = { speakerWhenUnfolded },
            speakerWhenHalfFolded = { speakerWhenHalfFolded },
            assistantAvailable = { assistant },
            transcriptsOffered = { transcripts },
            givenName = { n -> givenNames[n] },
            handoffAtStart = handoff,
            reroute = { reroutes++; reroute() },
        )
        val call: CallUi? get() = manager.call.value
    }

    private fun answerResponse(): AnswerResponse =
        LinkJson.decodeFromString(AnswerResponse.serializer(), RepoFiles.fixture("answer_response.json"))

    /** Answer, Decline and Assistant pressed on the ring that shows now (the screen and notification carry its key). */
    private fun CallManager.answer() = answer(shownKey())

    private fun CallManager.decline() = decline(shownKey())

    private fun CallManager.sendToAssistant() = sendToAssistant(shownKey())

    private fun CallManager.shownKey(): CallKey = call.value?.key ?: CallKey("no call", null, -1)

    // ---- incoming ----

    @Test
    fun ringTimingUsesOnlyMonotonicDurationAndCoarseOutcomes() {
        val t = RingTiming(1_000_000, 2, 1)
        assertEquals("ring_timing source=push priority=2/1 ring=2 notification=accepted elapsed_ms=12",
            t.sample(2, "notification", true, 13_500_000))
        assertEquals("ring_timing source=push priority=2/1 ring=2 telecom=failed elapsed_ms=15",
            t.sample(2, "telecom", false, 16_000_000))
    }

    @Test
    fun ringReportsKeepLateTelecomCallbacksOnTheirOwnRing() = runTest {
        val r = Rig(this)
        r.backend.ringResult = { throw IOException("offline") }
        r.manager.onPush(incomingPush().copy(ring = 1), priority = 2, originalPriority = 1, receivedAtMs = base)
        runCurrent()
        r.manager.onPush(incomingPush().copy(ring = 2, screened = true), receivedAtMs = base + 500)
        runCurrent()
        r.telecom.added[0].onAdded(false)
        r.telecom.added[1].onAdded(true)
        runCurrent()
        val reports = r.backend.ringReports
        assertTrue(reports.all { it.first == callId && it.second.source == "push" })
        fun events(ring: Int) = reports.map { it.second }.filter { it.ring == ring }.map { it.event }.sorted()
        assertEquals(listOf("notification_accepted", "received", "telecom_failed"), events(1))
        assertEquals(listOf("notification_accepted", "received", "telecom_accepted"), events(2))
        assertEquals("vibrate", reports.first { it.second.event == "notification_accepted" }.second.soundState)
        assertEquals("normal", reports.first { it.second.ring == 1 && it.second.event == "received" }.second.pushPriority)
        assertEquals(base, reports.first { it.second.ring == 1 }.second.receivedAtMs)
        assertTrue(r.call!!.ringing)
    }

    @Test
    fun expiredPushIsReportedWithoutRinging() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = -1).copy(ring = 1))
        runCurrent()
        assertEquals(listOf("expired", "received"), r.backend.ringReports.map { it.second.event }.sorted())
        assertNull(r.call)
    }

    @Test
    fun pushRingsOnceAndLearnsTheNumberFromHello() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        r.manager.onPush(incomingPush())
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        assertFalse(r.call!!.numberLoaded)
        assertEquals(listOf("incoming"), r.telecom.log)
        assertTrue(r.saved.containsKey("$callId|call.incoming"))

        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(view(1, "ringing", "ringing")))))
        runCurrent()
        assertEquals("+31201234567", r.call!!.number)
        assertTrue(r.call!!.numberLoaded)
        assertEquals("+31201234567", r.host.shown.last().number)
    }

    @Test
    fun withheldCaller() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing", number = null, presentation = "restricted")))
        runCurrent()
        assertTrue(r.call!!.withheld)
        assertNull(r.call!!.number)
    }

    /** A made-up address book for the name tests. */
    private class FakeContacts(var byNumber: Map<String, ContactMatch>) : ContactLookup {
        override fun find(number: String): ContactMatch? = byNumber[number]
    }

    @Test
    fun callerInThePushNamesTheCallFromTheFirstPost() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(), PushCaller("+31612345678", ContactMatch("Anna de Vries", "Mobile")))
        runCurrent()
        // Core-Telecom and the first CallStyle post get the name and the tel: number (DND "calls from contacts").
        assertEquals(listOf(TelecomCaller("Anna de Vries", "+31612345678")), r.telecom.callers)
        val first = r.host.shown.first()
        assertEquals("+31612345678", first.number)
        assertEquals("Anna de Vries", first.name)
        assertEquals("Mobile", first.contactLabel)
        assertTrue(first.numberLoaded)
        assertFalse(first.withheld)
    }

    @Test
    fun callerInThePushWithoutAContactShowsTheNumber() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(), PushCaller("+31201234567"))
        runCurrent()
        assertEquals(listOf(TelecomCaller("020 123 4567", "+31201234567")), r.telecom.callers)
        assertNull(r.host.shown.first().name)
    }

    @Test
    fun emptyCallerInThePushIsUnknownUntilTheViewSaysWithheld() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(), PushCaller(""))
        runCurrent()
        // Withheld and unavailable both arrive as an empty caller: the neutral wording first.
        assertEquals(listOf(TelecomCaller("Unknown number", null)), r.telecom.callers)
        assertFalse(r.host.shown.first().withheld)
        assertTrue(r.host.shown.first().numberLoaded)
        assertNull(r.host.shown.first().number)
    }

    @Test
    fun noCallerInThePushReadsLinkUntilTheNumberLoads() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        assertEquals(listOf(TelecomCaller("Link", null)), r.telecom.callers)
        assertFalse(r.host.shown.first().withheld)
    }

    @Test
    fun theNameComesFromTheAddressBookOnceTheNumberLoadsAndFollowsChanges() = runTest {
        val book = FakeContacts(mapOf("+31201234567" to ContactMatch("Huisarts", "Work")))
        val r = Rig(this, book)
        r.manager.onPush(incomingPush())
        runCurrent()
        assertNull(r.call!!.name)
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(view(1, "ringing", "ringing")))))
        runCurrent()
        assertEquals("Huisarts", r.call!!.name)
        assertEquals("Work", r.call!!.contactLabel)

        book.byNumber = mapOf("+31201234567" to ContactMatch("Dr. Jansen", "Work"))
        r.manager.contactsChanged()
        runCurrent()
        assertEquals("Dr. Jansen", r.call!!.name)
        assertEquals("Dr. Jansen", r.host.shown.last().name)
    }

    @Test
    fun aContactDeletedMidCallLosesItsName() = runTest {
        val book = FakeContacts(mapOf("+31201234567" to ContactMatch("Huisarts", "Work")))
        val r = Rig(this, book)
        r.manager.onPush(incomingPush(), PushCaller("+31201234567"))
        runCurrent()
        assertEquals("Huisarts", r.call!!.name)
        // Deleted, or the permission withdrawn (the index is dropped): the number alone.
        book.byNumber = emptyMap()
        r.manager.contactsChanged()
        runCurrent()
        assertNull(r.call!!.name)
        assertNull(r.call!!.contactLabel)
        assertNull(r.host.shown.last().name)
        assertEquals("+31201234567", r.host.shown.last().number)
    }

    @Test
    fun aRingingEventBeforeThePushNamesTheCallFromTheFirstPost() = runTest {
        val r = Rig(this, FakeContacts(mapOf("+31612345678" to ContactMatch("Anna de Vries", "Mobile"))))
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing", number = "+31612345678")))
        runCurrent()
        // Core-Telecom and the first CallStyle post have the name and the tel: number, as with a push's caller.
        assertEquals(listOf(TelecomCaller("Anna de Vries", "+31612345678")), r.telecom.callers)
        val first = r.host.shown.first()
        assertEquals("+31612345678", first.number)
        assertEquals("Anna de Vries", first.name)
        assertEquals("Mobile", first.contactLabel)
        assertTrue(first.numberLoaded)
        assertEquals(1, r.host.shown.size)
        // The push that follows is a repeat and changes nothing.
        r.manager.onPush(incomingPush(), PushCaller("+31612345678"))
        runCurrent()
        assertEquals(listOf("incoming"), r.telecom.log)
    }

    // ---- server address (Settings › Server address) ----

    @Test
    fun aNewServerAddressMovesTheEventStreamThere() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        val old = r.backend
        assertEquals(1, old.streamAttempts)
        val moved = FakeBackend(sipConfig.copy(host = "100.101.102.103"))
        r.backend = moved
        r.manager.serverChanged()
        runCurrent()
        assertEquals(1, moved.streamAttempts)
        assertEquals(1, old.streamAttempts)
        // The old stream is gone: its events no longer reach the phone, the new one's do.
        old.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        assertNull(r.call)
        moved.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
    }

    @Test
    fun aConnectedCallKeepsItsStreamWhenTheAddressChanges() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        val old = r.backend
        assertEquals(1, old.streamAttempts)
        r.backend = FakeBackend(sipConfig.copy(host = "100.101.102.103"))
        r.manager.serverChanged()
        runCurrent()
        // The call keeps its stream (and its SIP leg) where they are.
        assertEquals(0, r.backend.streamAttempts)
        assertEquals(1, old.streamAttempts)
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
    }

    @Test
    fun aRingingCallMovesToTheNewAddress() = runTest {
        // Link chose another address while a call rings (contract 3.1): nothing is joined yet, so the
        // stream and the SIP account being readied for Answer move there.
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val old = r.backend
        assertEquals(listOf("prepare 10.42.0.40"), r.sip.hosts)
        val moved = FakeBackend(sipConfig.copy(host = "100.101.102.103"))
        r.backend = moved
        r.manager.serverChanged()
        runCurrent()
        assertEquals(1, moved.streamAttempts)
        assertEquals(listOf("prepare 10.42.0.40", "prepare 100.101.102.103"), r.sip.hosts)
        old.events.send(LinkEvent.Call(view(2, "ended", "cleared", reason = "caller_cancelled")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        moved.events.send(LinkEvent.Call(view(2, "ended", "cleared", reason = "caller_cancelled")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
    }

    @Test
    fun anAnswerThatCantReachLinkIsSentOnceMoreAtTheAddressChosenInstead() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val old = r.backend
        val moved = FakeBackend(sipConfig.copy(host = "100.101.102.103")).apply { answerResult = { answerResponse() } }
        r.reroute = { r.backend = moved; true }
        r.manager.answer() // the address in use doesn't answer
        runCurrent()
        assertEquals(1, r.reroutes)
        assertEquals(listOf("answer"), old.log.filter { it == "answer" })
        assertEquals(1, moved.log.count { it == "answer" })
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        // Joined over SIP at the new host.
        assertEquals("join 100.101.102.103", r.sip.hosts.last())
        assertEquals(listOf("join attach0f1e2d3c4b5a69788796a5b4c3d2e1f0 $callId"), r.sip.log)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
    }

    @Test
    fun anAnswerIsSentOnceMoreOnlyWhenLinkSwitchedAndOnlyOnce() = runTest {
        // No other address answered: the ring stays, as before, and Answer can be pressed again.
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(1, r.reroutes)
        assertEquals(1, r.backend.log.count { it == "answer" })
        assertEquals(CallPhase.RINGING, r.call!!.phase)

        // Switched, and the new address doesn't answer either: no third try.
        val s = Rig(this)
        s.manager.onPush(incomingPush())
        runCurrent()
        val moved = FakeBackend(sipConfig.copy(host = "100.101.102.103"))
        s.reroute = { s.backend = moved; true }
        s.manager.answer()
        runCurrent()
        assertEquals(1, s.reroutes)
        assertEquals(1, moved.log.count { it == "answer" })
        assertEquals(CallPhase.RINGING, s.call!!.phase)
        assertTrue(s.sip.log.isEmpty())
    }

    @Test
    fun anotherKeyIsNoReasonToTryAnotherAddress() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.answerResult = { throw IOException("handshake", CertificateException("server key does not match the enrolled pin")) }
        r.reroute = { error("never") }
        r.manager.answer()
        runCurrent()
        assertEquals(0, r.reroutes)
        assertEquals(1, r.listener.pinMismatch)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
    }

    @Test
    fun aRingingEventBeforeThePushTellsWithheldFromUnavailable() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing", number = null, presentation = "restricted")))
        runCurrent()
        assertEquals(TelecomCaller("Withheld number", null), r.telecom.callers.single())
        assertTrue(r.host.shown.first().withheld)

        val other = Rig(this)
        other.manager.setForeground(true)
        runCurrent()
        other.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing", id = outId, number = null, presentation = "unavailable")))
        runCurrent()
        assertEquals(TelecomCaller("Unknown number", null), other.telecom.callers.single())
        assertFalse(other.host.shown.first().withheld)
    }

    @Test
    fun aPushNameStaysWhenTheIndexHasNone() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(), PushCaller("+31201234567", ContactMatch("Huisarts", null)))
        runCurrent()
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(view(1, "ringing", "ringing")))))
        runCurrent()
        assertEquals("Huisarts", r.call!!.name)
    }

    @Test
    fun answerJoinsOverSipAndConnects() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertFalse(r.call!!.ringing)
        assertEquals(listOf("join attach0f1e2d3c4b5a69788796a5b4c3d2e1f0 $callId"), r.sip.log)
        assertTrue(r.host.mic)
        assertEquals(listOf("incoming", "answered"), r.telecom.log)

        r.sip.state(SipLegState.CONNECTED, codec = "G722")
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals("HD voice · G.722", r.call!!.codec)
        assertEquals(base + testScheduler.currentTime, r.call!!.connectedAtMs)
        assertEquals("active", r.telecom.log.last())

        // The ring deadline no longer applies once answered.
        advanceTimeBy(120_000)
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
    }

    @Test
    fun answeredElsewhereOnAnswer() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { throw ApiException(409, "call_answered_elsewhere") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals("Answered on another phone", r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertTrue(r.sip.log.isEmpty())
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        assertNull(r.call)
        assertEquals(1, r.listener.finished)
    }

    @Test
    fun answeredElsewhereFromTheStream() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(3, "answering", "answered_elsewhere")))
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing"))) // older: ignored
        runCurrent()
        assertEquals("Answered on another phone", r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun endedPushStopsRingingAndPostsMissed() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.onPush(endedPush("caller_cancelled"))
        runCurrent()
        assertEquals("Missed call", r.call!!.end!!.title)
        assertEquals("the caller hung up", r.call!!.end!!.detail)
        assertEquals(1, r.host.missed.size)
        assertEquals("disconnect ${TelecomPort.MISSED}", r.telecom.log.last())
        assertEquals(1, r.host.cleared)
    }

    @Test
    fun endedPushForAnsweredElsewhereIsNotMissed() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.onPush(endedPush("answered_elsewhere"))
        runCurrent()
        assertEquals("Answered on another phone", r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun ringDeadlineEndsAsMissed() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = 30))
        runCurrent()
        advanceTimeBy(29_000)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        advanceTimeBy(1_001)
        assertEquals("Missed call", r.call!!.end!!.title)
        assertEquals(1, r.host.missed.size)
    }

    @Test
    fun expiredOrUnenrolledPushesAreIgnored() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = -1))
        runCurrent()
        assertNull(r.call)
        r.enrolled = false
        r.manager.onPush(incomingPush(id = outId))
        runCurrent()
        assertNull(r.call)
    }

    @Test
    fun pollsWhileTheStreamIsDown() = runTest {
        val r = Rig(this)
        r.backend.streamConnects = false
        var v = view(1, "ringing", "ringing")
        r.backend.callView = { v }
        r.manager.onPush(incomingPush())
        runCurrent()
        assertFalse(r.call!!.serverReachable)
        advanceTimeBy(CallManager.FIRST_POLL_MS + 1)
        assertTrue(r.call!!.serverReachable)
        assertEquals("+31201234567", r.call!!.number)
        v = view(2, "ended", "cleared", reason = "timeout")
        advanceTimeBy(CallManager.POLL_MS + 1)
        assertEquals("Missed call", r.call!!.end!!.title)
        assertEquals("nobody answered", r.call!!.end!!.detail)
    }

    @Test
    fun declineOnlineAndSilenceOffline() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.decline()
        runCurrent()
        assertEquals("Declined", r.call!!.end!!.title)
        assertTrue(r.backend.log.contains("decline"))
        assertEquals("disconnect ${TelecomPort.REJECTED}", r.telecom.log.last())
        assertTrue(r.host.missed.isEmpty())

        val off = Rig(this)
        off.backend.streamConnects = false
        off.manager.onPush(incomingPush(id = outId))
        runCurrent()
        off.manager.decline()
        runCurrent()
        assertEquals("Silenced", off.call!!.end!!.title)
        assertFalse("offline Silence must not send decline to server", off.backend.log.contains("decline"))
    }

    @Test
    fun answerOfflineReturnsToRinging() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer() // answerResult throws IOException
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertFalse(r.call!!.serverReachable)
        assertTrue(r.sip.log.isEmpty())
    }

    // ---- another phone wins while this phone's Answer is on its way ----

    /** Rings [r], presses Answer and holds its reply until the returned gate opens; then [reply] answers. */
    private fun TestScope.answerHeld(r: Rig, reply: suspend () -> AnswerResponse = { throw IOException("offline") }): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        r.backend.answerResult = { gate.await(); reply() }
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        return gate
    }

    /** No ring was posted again since [from] posts (the CallStyle notification or Link's own screen). */
    private fun noRingPostedSince(r: Rig, from: Int) =
        assertTrue(r.host.shown.drop(from).none { it.phase == CallPhase.RINGING })

    @Test
    fun anotherPhonesWinFromTheStreamWhileAnswerIsOutEndsTheCall() = runTest {
        // Was the review's probe missedOrdinaryEndDuringAnswer: the iPhone's win comes before this phone's
        // Answer fails with no answer from Link.
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val gate = answerHeld(r)
        val posts = r.host.shown.size
        r.backend.events.send(LinkEvent.Call(view(2, "answering", "answered_elsewhere")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        // The push and the connected view that follow are about the same end.
        r.manager.onPush(endedPush("answered_elsewhere"))
        r.backend.events.send(LinkEvent.Call(view(3, "connected", "answered_elsewhere")))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
        assertTrue(r.host.missed.isEmpty())
        assertTrue(r.sip.log.isEmpty())
        noRingPostedSince(r, posts)
    }

    @Test
    fun aNetworkFailureAfterAnotherPhonesWinPostsNoMissedCallLater() = runTest {
        // Was the review's probe sameTurnNetworkFailureAfterPeerAnswerShouldNotPostMissed.
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val gate = answerHeld(r)
        val posts = r.host.shown.size
        r.backend.events.send(LinkEvent.Call(view(2, "answering", "answered_elsewhere")))
        r.manager.onPush(endedPush("answered_elsewhere"))
        r.backend.events.send(LinkEvent.Call(view(3, "connected", "answered_elsewhere")))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        // Past the ring's deadline: no silent ring that ends as “Missed call”.
        advanceTimeBy(60_001)
        runCurrent()
        assertTrue(r.host.missed.isEmpty())
        assertEquals(listOf("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}"), r.telecom.log.filter { it.startsWith("disconnect") })
        assertNull(r.call)
        assertEquals(1, r.listener.finished)
        noRingPostedSince(r, posts)
    }

    @Test
    fun anotherPhonesWinInThePushWhileAnswerIsOutEndsTheCall() = runTest {
        // A locked phone woken by the push, Link out of reach for the stream: the push is all it hears.
        for (reply in listOf<suspend () -> AnswerResponse>({ throw IOException("offline") }, { throw ApiException(409, "call_answered_elsewhere") })) {
            val r = Rig(this)
            r.backend.streamConnects = false
            // Each round starts where the last one's time ended.
            r.manager.onPush(incomingPush(expiresInS = testScheduler.currentTime / 1000 + 60))
            runCurrent()
            val gate = answerHeld(r, reply)
            val posts = r.host.shown.size
            r.manager.onPush(endedPush("answered_elsewhere"))
            runCurrent()
            assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
            assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
            gate.complete(Unit)
            runCurrent()
            assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
            advanceTimeBy(60_001)
            runCurrent()
            assertTrue(r.host.missed.isEmpty())
            assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
            noRingPostedSince(r, posts)
        }
    }

    @Test
    fun aPushThatOtherwiseEndsTheRingNeverEndsACallThisPhoneWon() = runTest {
        // Two enrollments share this phone's FCM token (a lost enrollment reply): Link pushes both. This
        // phone wins, its view says so, then the other enrollment's call.ended comes before the Answer's 200.
        for (ended in listOf(ringEndedPush(base + 1_000, "answered_elsewhere", ring = 1), endedPush("answered_elsewhere"))) {
            val r = Rig(this)
            r.manager.onPush(ringPush(base + testScheduler.currentTime))
            runCurrent()
            val gate = answerHeld(r) { answerResponse() }
            r.backend.events.send(LinkEvent.Call(view(2, "answering", "answered")))
            runCurrent()
            assertEquals(CallPhase.ANSWERING, r.call!!.phase)
            r.manager.onPush(ended)
            runCurrent()
            // The view wins over the push.
            assertEquals(CallPhase.ANSWERING, r.call!!.phase)
            assertNull(r.call!!.end)
            gate.complete(Unit)
            runCurrent()
            assertEquals(CallPhase.ANSWERING, r.call!!.phase)
            assertEquals(1, r.sip.log.count { it.startsWith("join") })
            assertTrue(r.backend.log.none { it.startsWith("hangup") })
            assertTrue(r.telecom.log.none { it.startsWith("disconnect") })
            assertTrue(r.host.missed.isEmpty())
        }
    }

    @Test
    fun anotherPhonesWinBeforeTheAnswersRefusalEndsTheCallOnce() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val gate = answerHeld(r) { throw ApiException(409, "call_answered_elsewhere") }
        r.backend.events.send(LinkEvent.Call(view(3, "connected", "answered_elsewhere")))
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        gate.complete(Unit)
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun theCallerHangingUpWhileAnswerIsOutIsMissedAtOnce() = runTest {
        // Only the push says so: Link sends call.ended only to a phone it still rings.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(incomingPush())
        runCurrent()
        val gate = answerHeld(r)
        val posts = r.host.shown.size
        r.manager.onPush(endedPush("caller_cancelled"))
        runCurrent()
        assertEquals("Missed call", r.call!!.end!!.title)
        assertEquals("the caller hung up", r.call!!.end!!.detail)
        assertEquals(1, r.host.missed.size)
        assertEquals("disconnect ${TelecomPort.MISSED}", r.telecom.log.last())
        // No answer from Link for the Answer, then the deadline: still that one notice.
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(1, r.host.missed.size)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
        noRingPostedSince(r, posts)
    }

    @Test
    fun anAnswerWithNoAnswerFromLinkStillRingsOnWhenNoPhoneWon() = runTest {
        // A view that still rings for this phone (the spam label arriving) doesn't end the call.
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = 30))
        runCurrent()
        val gate = answerHeld(r)
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(suspectedSpam = true)))
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertTrue(r.call!!.suspectedSpam)
        gate.complete(Unit)
        runCurrent()
        // Back to ringing, silently, so Answer can be tried again before the deadline.
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertFalse(r.call!!.ringing)
        assertFalse(r.call!!.serverReachable)
        assertTrue(r.host.missed.isEmpty())
        advanceTimeBy(30_001)
        assertEquals(CallRules.RING_TIMEOUT, r.call!!.end)
        assertEquals(1, r.host.missed.size)
        assertEquals("disconnect ${TelecomPort.MISSED}", r.telecom.log.last())
    }

    @Test
    fun anotherPhonesWinWhileAnsweringASuspectedSpamCallKeepsTheLabel() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val ringing = spamView("call_inbound_spam_ringing.json")
        r.backend.events.send(LinkEvent.Call(ringing))
        runCurrent()
        val gate = answerHeld(r)
        r.backend.events.send(LinkEvent.Call(ringing.copy(version = ringing.version + 1, state = "answering", device = "answered_elsewhere")))
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        assertTrue(r.call!!.suspectedSpam)
        assertTrue(r.host.missed.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
    }

    @Test
    fun anotherPhonesWinWhileAnsweringTheScreenedRingSaysSo() = runTest {
        // From the stream, and from the screened ring's own call.ended push: never “Back to the
        // assistant” at the screened ring's deadline after the Answer got no answer.
        for (fromPush in listOf(false, true)) {
            val r = Rig(this)
            r.backend.streamConnects = !fromPush
            // Each round starts where the last one's time ended.
            val sent = base + testScheduler.currentTime
            r.manager.onPush(screenedPush(sent))
            runCurrent()
            val gate = answerHeld(r)
            val posts = r.host.shown.size
            if (fromPush) {
                r.manager.onPush(screenedEndedPush(sent + 2_000, "answered_elsewhere"))
            } else {
                r.backend.events.send(LinkEvent.Call(assistantView(6, "connected", "answered_elsewhere", screening = AssistantScreening())))
            }
            runCurrent()
            assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
            gate.complete(Unit)
            runCurrent()
            advanceTimeBy(20_001)
            runCurrent()
            assertTrue(r.host.missed.isEmpty())
            assertEquals(listOf("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}"), r.telecom.log.filter { it.startsWith("disconnect") })
            noRingPostedSince(r, posts)
        }
    }

    @Test
    fun unauthorizedSignsOut() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { throw ApiException(401, "unauthorized") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(1, r.listener.unauthorized)
        assertEquals(CallPhase.ENDED, r.call!!.phase)
    }

    @Test
    fun systemAnswerAndDisconnectDriveTheSameCode() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.telecom.callbacks!!.onAnswer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        r.telecom.callbacks!!.onDisconnect()
        runCurrent()
        assertEquals("hangup", r.sip.log.last())
    }

    @Test
    fun aRingingEventWithoutPushRingsWhileTheAppIsOpen() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // The push that follows is a repeat.
        r.manager.onPush(incomingPush())
        runCurrent()
        assertEquals(listOf("incoming"), r.telecom.log)
    }

    // ---- outgoing ----

    private fun placed(): PlaceCallResponse =
        LinkJson.decodeFromString(PlaceCallResponse.serializer(), RepoFiles.fixture("place_call_response.json"))

    @Test
    fun localRefusalsNeverReachTheServer() = runTest {
        val r = Rig(this)
        assertEquals("Premium-rate numbers can't be called from Link.", r.manager.place("0900 1234567"))
        assertEquals("Only Dutch numbers are supported.", r.manager.place("+49301234567"))
        runCurrent()
        assertTrue(r.backend.log.isEmpty())
        assertNull(r.call)
    }

    @Test
    fun placesJoinsAndConnects() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        assertNull(r.manager.place("06 1234 5678"))
        runCurrent()
        assertEquals(listOf("place 06 1234 5678"), r.backend.log.take(1))
        assertEquals(outId, r.call!!.callId)
        assertEquals(CallPhase.CALLING, r.call!!.phase)
        assertEquals("outgoing +31612345678", r.telecom.log.first())
        assertEquals("join attacha1b2c3d4e5f60718293a4b5c6d7e8f90 $outId", r.sip.log.single())
        r.sip.state(SipLegState.RINGING)
        runCurrent()
        assertEquals(CallPhase.CALLING, r.call!!.phase)
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals("HD voice · Opus", r.call!!.codec)
    }

    @Test
    fun voicemailIsPlacedAs1233AndShownAsVoicemail() = runTest {
        val r = Rig(this)
        // The server shows the call's remote number as dialled: 1233.
        r.backend.placeResult = { placed().let { it.copy(call = it.call.copy(remote = RemoteParty("1233", "allowed"))) } }
        assertNull(r.manager.place("1233"))
        runCurrent()
        assertEquals("place 1233", r.backend.log.first())
        assertEquals(TelecomCaller("Voicemail", "1233"), r.telecom.callers.single())
        assertEquals("1233", r.host.shown.first().number)
        assertEquals("Voicemail", CallNotifications.callerTitle(r.call!!))
    }

    @Test
    fun anOutgoingCallToAContactIsNamed() = runTest {
        val r = Rig(this, FakeContacts(mapOf("+31612345678" to ContactMatch("Anna de Vries", "Mobile"))))
        r.backend.placeResult = { placed() }
        r.manager.place("06 1234 5678")
        runCurrent()
        assertEquals(TelecomCaller("Anna de Vries", "+31612345678"), r.telecom.callers.single())
        assertEquals("Anna de Vries", r.host.shown.first().name)
    }

    @Test
    fun networkRetriesReuseTheIdempotencyKey() = runTest {
        val r = Rig(this)
        var tries = 0
        r.backend.placeResult = { if (++tries < 2) throw IOException("reset") else placed() }
        r.manager.place("0612345678")
        advanceUntilIdleBounded()
        assertEquals(2, r.backend.placeKeys.size)
        assertEquals(1, r.backend.placeKeys.toSet().size)
        assertEquals(outId, r.call!!.callId)
    }

    @Test
    fun placeErrorsReadLikeTheDesign() = runTest {
        val cases = listOf(
            ApiException(409, "line_busy") to "Another call is using the line.",
            ApiException(429, "rate_limited", retryAfterS = 42) to "Too many calls in a short time. Try again in 42 s.",
            ApiException(503, "service_unavailable") to "The line isn't available right now.",
            ApiException(422, "number_premium_blocked", field = "to") to "Premium-rate numbers can't be called from Link.",
        )
        for ((error, text) in cases) {
            val r = Rig(this)
            r.backend.placeResult = { throw error }
            r.manager.place("0201234567")
            runCurrent()
            assertEquals(text, r.call!!.end!!.title)
            assertEquals("disconnect ${TelecomPort.ERROR}", r.telecom.log.last())
        }
    }

    @Test
    fun hangupSendsByeAndShowsTheDuration() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        advanceTimeBy(192_000)
        r.backend.callView = { view(5, "ended", "originator", reason = "completed", id = outId, direction = "outbound") }
        r.manager.hangup()
        runCurrent()
        assertEquals("hangup", r.sip.log.last())
        assertEquals("Call ended", r.call!!.end!!.title)
        assertEquals("03:12", r.call!!.end!!.detail)
        assertFalse(r.backend.log.any { it.startsWith("hangup") })
    }

    @Test
    fun hangupBeforeThePlaceAnswerEndsTheCallOnTheServer() = runTest {
        val r = Rig(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.backend.placeResult = { gate.await(); placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.manager.hangup()
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        gate.complete(Unit)
        runCurrent()
        assertTrue(r.backend.log.contains("hangup $outId"))
        assertTrue(r.sip.log.isEmpty())
    }

    @Test
    fun sipFailureEndsWithTheServersReason() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.backend.callView = { view(3, "ended", "originator", reason = "remote_busy", id = outId, direction = "outbound") }
        r.sip.state(SipLegState.FAILED)
        runCurrent()
        assertEquals("Busy", r.call!!.end!!.title)
    }

    @Test
    fun sipFailureWithoutServerAnswerSaysCouldntConnect() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        r.backend.callView = { throw IOException("offline") }
        r.sip.state(SipLegState.FAILED)
        runCurrent()
        assertEquals("Couldn't connect the call", r.call!!.end!!.title)
        assertTrue(r.backend.log.contains("hangup $callId"))
    }

    @Test
    fun immediateSipAccountFailureEndsInboundAnswerVisiblyAndHangsUpServer() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.backend.callView = { view(2, "answering", "answered") }
        r.sip.failJoinImmediately = "sip account not configured"
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals("Couldn't connect the call", r.call!!.end!!.title)
        assertTrue(r.backend.log.contains("hangup $callId"))
        assertEquals("disconnect ${TelecomPort.ERROR}", r.telecom.log.last())
    }

    @Test
    fun immediateSipAccountFailureEndsOutboundCallVisiblyAndHangsUpServer() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.backend.callView = { view(1, "dialing", "originator", id = outId, direction = "outbound") }
        r.sip.failJoinImmediately = "account not bound to call"
        r.manager.place("0612345678")
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals("Couldn't connect the call", r.call!!.end!!.title)
        assertTrue(r.backend.log.contains("hangup $outId"))
        assertEquals("disconnect ${TelecomPort.ERROR}", r.telecom.log.last())
    }

    @Test
    fun muteDtmfAndRoutes() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.sip.flow.value = r.sip.flow.value!!.copy(
            state = SipLegState.CONNECTED,
            routes = listOf(AudioRoute("e", RouteType.EARPIECE, "Phone"), AudioRoute("b", RouteType.BLUETOOTH, "Galaxy Buds")),
            route = AudioRoute("b", RouteType.BLUETOOTH, "Galaxy Buds"),
        )
        runCurrent()
        assertEquals("Galaxy Buds", r.call!!.route!!.name)
        assertEquals(2, r.call!!.routes.size)
        r.manager.setMuted(true)
        r.manager.sendDtmf('1')
        r.manager.sendDtmf('#')
        r.manager.selectRoute("e")
        runCurrent()
        assertTrue(r.call!!.muted)
        assertEquals("1#", r.call!!.dtmf)
        assertEquals(listOf("mute true", "dtmf 1", "dtmf #", "route e"), r.sip.log.drop(1))
        // System mute (Core-Telecom) is mirrored.
        r.telecom.callbacks!!.onMuteChanged(false)
        runCurrent()
        assertFalse(r.call!!.muted)
    }

    @Test
    fun volumeKeysBelongToLinkOnlyDuringActiveAudio() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        assertEquals(null, r.manager.activeAudio)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(VoiceBoost.OFF, r.manager.activeAudio?.boost)
        r.manager.setBoost(VoiceBoost.LOW)
        runCurrent()
        r.telecom.callbacks!!.onSetInactive()
        runCurrent()
        assertEquals(null, r.manager.activeAudio)
        r.manager.setBoost(VoiceBoost.HIGH)
        runCurrent()
        r.telecom.callbacks!!.onSetActive()
        runCurrent()
        assertEquals(VoiceBoost.LOW, r.manager.activeAudio?.boost)
        r.manager.hangup()
        runCurrent()
        assertEquals(null, r.manager.activeAudio)
    }

    @Test
    fun louderIsForTheConnectedCallOnlyAndLeavesMuteAlone() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        assertEquals("every call starts without", VoiceBoost.OFF, r.call!!.boost)
        // Not while it's still calling.
        r.manager.setBoost(VoiceBoost.HIGH)
        runCurrent()
        assertEquals(VoiceBoost.OFF, r.call!!.boost)
        assertTrue(r.sip.log.none { it.startsWith("louder") })

        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        r.manager.setBoost(VoiceBoost.HIGH)
        runCurrent()
        assertEquals(VoiceBoost.HIGH, r.call!!.boost)
        assertEquals("louder HIGH", r.sip.log.last())
        // The leg's later updates keep it.
        r.sip.flow.value = r.sip.flow.value!!.copy(codec = "opus")
        runCurrent()
        assertEquals(VoiceBoost.HIGH, r.call!!.boost)
        r.manager.setBoost(VoiceBoost.OFF)
        runCurrent()
        assertEquals(VoiceBoost.OFF, r.call!!.boost)
        assertEquals("louder OFF", r.sip.log.last())
        // Only Louder: the microphone and the speaker mute are untouched.
        assertFalse(r.call!!.muted)
        assertTrue(r.sip.log.none { it.startsWith("mute") || it.startsWith("speakerMute") })

        r.manager.hangup()
        runCurrent()
        r.manager.setBoost(VoiceBoost.HIGH)
        runCurrent()
        assertEquals("not after the end", 2, r.sip.log.count { it.startsWith("louder") })
    }

    // ---- audio output: Speaker, Telecom, Speaker when unfolded ----

    private val earpiece = AudioRoute("e", RouteType.EARPIECE, "Earpiece")
    private val speaker = AudioRoute("s", RouteType.SPEAKER, "Speaker")
    private val wired = AudioRoute("w", RouteType.WIRED, "Wired headset")
    private val buds = AudioRoute("b", RouteType.BLUETOOTH, "Galaxy Buds")

    /** An outgoing call whose leg is [state] with [routes], playing on [route]. */
    private fun TestScope.leg(r: Rig, routes: List<AudioRoute>, route: AudioRoute?, state: SipLegState = SipLegState.CONNECTED) {
        r.sip.flow.value = r.sip.flow.value!!.copy(state = state, routes = routes, route = route)
        runCurrent()
    }

    private fun TestScope.placedCall(r: Rig) {
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
    }

    private fun FakeSip.routes() = log.filter { it.startsWith("route ") }

    @Test
    fun speakerTogglesAndAsksTelecomForTheSameEndpoint() = runTest {
        val r = Rig(this)
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece)
        r.manager.toggleSpeaker()
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
        assertEquals(listOf("SPEAKER $outId"), r.telecom.routes)
        // Linphone reports the speaker; Telecom's echo of the request changes nothing.
        leg(r, listOf(earpiece, speaker), speaker)
        r.telecom.callbacks!!.onEndpointChanged(RouteType.SPEAKER, "Speaker")
        runCurrent()
        r.manager.toggleSpeaker()
        runCurrent()
        assertEquals(listOf("route s", "route e"), r.sip.routes())
        assertEquals(listOf("SPEAKER $outId", "EARPIECE $outId"), r.telecom.routes)
    }

    @Test
    fun speakerWorksWhileCallingOnceTheOutputsAreKnown() = runTest {
        val r = Rig(this)
        placedCall(r)
        r.manager.toggleSpeaker()
        runCurrent()
        assertTrue("no outputs yet", r.sip.routes().isEmpty())
        leg(r, listOf(earpiece, speaker), earpiece, state = SipLegState.RINGING)
        assertEquals(CallPhase.CALLING, r.call!!.phase)
        r.manager.toggleSpeaker()
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
    }

    @Test
    fun unfoldingMovesToTheSpeakerAndFoldingBackToTheEarpiece() = runTest {
        val r = Rig(this)
        placedCall(r)
        assertTrue(r.fold.watching)
        leg(r, listOf(earpiece, speaker), earpiece)
        assertTrue("folded: stays on the earpiece", r.sip.routes().isEmpty())
        r.fold.set(true)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
        assertEquals(listOf("SPEAKER $outId"), r.telecom.routes)
        leg(r, listOf(earpiece, speaker), speaker)
        r.fold.set(false)
        runCurrent()
        assertEquals(listOf("route s", "route e"), r.sip.routes())
        r.manager.hangup()
        runCurrent()
        advanceTimeBy(CallManager.HANGUP_GUARD_MS + 100)
        runCurrent()
        assertFalse("stops watching when the call ends", r.fold.watching)
    }

    @Test
    fun aCallThatStartsUnfoldedStartsOnTheSpeaker() = runTest {
        val r = Rig(this, unfolded = true)
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece, state = SipLegState.DIALING)
        assertEquals(listOf("route s"), r.sip.routes())
    }

    @Test
    fun theUsersOwnChoiceStaysForTheRestOfTheCall() = runTest {
        val r = Rig(this)
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece)
        r.manager.selectRoute("e")
        runCurrent()
        r.fold.set(true)
        runCurrent()
        r.fold.set(false)
        runCurrent()
        assertEquals(listOf("route e"), r.sip.routes())
    }

    @Test
    fun aHeadsetAlwaysWinsAndTheSettingCanBeOff() = runTest {
        val r = Rig(this)
        placedCall(r)
        leg(r, listOf(earpiece, speaker, buds), buds)
        r.fold.set(true)
        runCurrent()
        assertTrue(r.sip.routes().isEmpty())
        // The headset goes while the phone is open: now the speaker.
        leg(r, listOf(earpiece, speaker), earpiece)
        assertEquals(listOf("route s"), r.sip.routes())

        val off = Rig(this)
        off.speakerWhenUnfolded = false
        placedCall(off)
        leg(off, listOf(earpiece, speaker), earpiece)
        off.fold.set(true)
        runCurrent()
        assertTrue(off.sip.routes().isEmpty())
    }

    // ---- Speaker when half-folded: the posture the call screens report ----

    @Test
    fun halfFoldingMovesToTheSpeakerAndClosingBackToTheEarpiece() = runTest {
        val r = Rig(this, unfolded = true)
        r.speakerWhenUnfolded = false
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece)
        assertTrue("open flat, Speaker when unfolded off: stays", r.sip.routes().isEmpty())
        r.manager.reportPosture("call", Posture.FLAT)
        runCurrent()
        assertTrue(r.sip.routes().isEmpty())
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
        assertEquals(listOf("SPEAKER $outId"), r.telecom.routes)
        leg(r, listOf(earpiece, speaker), speaker)
        assertTrue("the half-folded screen says why", r.call!!.speakerByFold)
        // Folded shut: the window loses its fold, and the display turns into the cover.
        r.manager.reportPosture("call", null)
        r.fold.set(false)
        runCurrent()
        assertEquals(listOf("route s", "route e"), r.sip.routes())
        assertFalse(r.call!!.speakerByFold)
    }

    @Test
    fun aCallThatConnectsHalfFoldedStartsOnTheSpeaker() = runTest {
        val r = Rig(this, unfolded = true)
        r.speakerWhenUnfolded = false
        // The screen reports before the call (the live view before Pick up, say).
        r.manager.reportPosture("live", Posture.TABLETOP)
        runCurrent()
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece, state = SipLegState.DIALING)
        assertEquals(listOf("route s"), r.sip.routes())
    }

    @Test
    fun speakerWhenHalfFoldedOffLeavesTheTabletopAlone() = runTest {
        val r = Rig(this, unfolded = true)
        r.speakerWhenHalfFolded = false
        r.speakerWhenUnfolded = false
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece)
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertTrue(r.sip.routes().isEmpty())

        // Speaker when unfolded on, half-folded off: flat turns it on, the tabletop takes it back, flat again turns it on.
        val flat = Rig(this, unfolded = true)
        flat.speakerWhenHalfFolded = false
        placedCall(flat)
        leg(flat, listOf(earpiece, speaker), earpiece)
        assertEquals(listOf("route s"), flat.sip.routes())
        leg(flat, listOf(earpiece, speaker), speaker)
        assertTrue(flat.call!!.speakerByFold)
        flat.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertEquals("half-folded follows its own switch", listOf("route s", "route e"), flat.sip.routes())
        assertFalse(flat.call!!.speakerByFold)
        leg(flat, listOf(earpiece, speaker), earpiece)
        flat.manager.reportPosture("call", Posture.FLAT)
        runCurrent()
        assertEquals(listOf("route s", "route e", "route s"), flat.sip.routes())
        leg(flat, listOf(earpiece, speaker), speaker)
        flat.manager.reportPosture("call", null)
        flat.fold.set(false)
        runCurrent()
        assertEquals(listOf("route s", "route e", "route s", "route e"), flat.sip.routes())
    }

    @Test
    fun aStoppedScreenKeepsTheTabletopWhileTheDisplaySaysUnfolded() = runTest {
        // Speaker when unfolded on, half-folded off, standing half-folded on the table.
        val r = Rig(this, unfolded = true)
        r.speakerWhenHalfFolded = false
        placedCall(r)
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        leg(r, listOf(earpiece, speaker), earpiece)
        assertTrue(r.sip.routes().isEmpty())
        // The call screen stops (the home screen in front): the display says unfolded, which isn't flat.
        r.manager.reportPosture("call", null)
        runCurrent()
        assertTrue("the tabletop holds", r.sip.routes().isEmpty())
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertTrue(r.sip.routes().isEmpty())
        // Stopped again, then shut and opened flat without the screen: the display decides once it changes.
        r.manager.reportPosture("call", null)
        r.fold.set(false)
        runCurrent()
        assertTrue(r.sip.routes().isEmpty())
        r.fold.set(true)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
    }

    @Test
    fun theTabletopTakesBackASpeakerTheDisplayTurnedOnFirst() = runTest {
        // Unfolding from the cover straight into the tabletop: the display's listener fires before the window's report.
        val r = Rig(this)
        r.speakerWhenHalfFolded = false
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece)
        r.fold.set(true)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
        leg(r, listOf(earpiece, speaker), speaker)
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertEquals(listOf("route s", "route e"), r.sip.routes())
        assertFalse(r.call!!.speakerByFold)

        // The person's own speaker stays in the tabletop.
        val chose = Rig(this)
        chose.speakerWhenHalfFolded = false
        placedCall(chose)
        leg(chose, listOf(earpiece, speaker), earpiece)
        chose.manager.toggleSpeaker()
        runCurrent()
        leg(chose, listOf(earpiece, speaker), speaker)
        chose.fold.set(true)
        chose.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertEquals(listOf("route s"), chose.sip.routes())

        // So does one the system chose (not the fold's doing).
        val system = Rig(this)
        system.speakerWhenHalfFolded = false
        placedCall(system)
        leg(system, listOf(earpiece, speaker), earpiece)
        system.fold.set(true)
        runCurrent()
        leg(system, listOf(earpiece, speaker), speaker)
        system.telecom.callbacks!!.onEndpointChanged(RouteType.EARPIECE, "Earpiece")
        runCurrent()
        leg(system, listOf(earpiece, speaker), earpiece)
        system.telecom.callbacks!!.onEndpointChanged(RouteType.SPEAKER, "Speaker")
        runCurrent()
        leg(system, listOf(earpiece, speaker), speaker)
        assertFalse(system.call!!.speakerByFold)
        system.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertEquals(listOf("route s", "route e", "route s"), system.sip.routes())

        // With a headset nothing moves.
        val headset = Rig(this)
        headset.speakerWhenHalfFolded = false
        placedCall(headset)
        leg(headset, listOf(earpiece, speaker, buds), buds)
        headset.fold.set(true)
        headset.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertTrue(headset.sip.routes().isEmpty())
    }

    @Test
    fun theDisplayDecidesOnlyWhileNoScreenReports() = runTest {
        val r = Rig(this, unfolded = true)
        r.speakerWhenUnfolded = false
        placedCall(r)
        leg(r, listOf(earpiece, speaker), earpiece)
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
        leg(r, listOf(earpiece, speaker), speaker)
        // The live view closes after the call screen reported: its null doesn't count.
        r.manager.reportPosture("live", null)
        runCurrent()
        // The call screen stops (the home screen in front): the display says open, so the speaker stays.
        r.manager.reportPosture("call", null)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
        // A report outranks the display: the window's fold says flat while the display still says unfolded.
        r.manager.reportPosture("call", Posture.FLAT)
        runCurrent()
        assertEquals(listOf("route s"), r.sip.routes())
    }

    @Test
    fun theUsersChoiceAndAHeadsetWinWhenHalfFolded() = runTest {
        val r = Rig(this, unfolded = true)
        placedCall(r)
        r.manager.reportPosture("call", Posture.FLAT)
        runCurrent()
        leg(r, listOf(earpiece, speaker), earpiece)
        assertEquals(listOf("route s"), r.sip.routes())
        leg(r, listOf(earpiece, speaker), speaker)
        assertTrue(r.call!!.speakerByFold)
        r.manager.toggleSpeaker()
        runCurrent()
        assertFalse("the person's choice: not the fold's any more", r.call!!.speakerByFold)
        leg(r, listOf(earpiece, speaker), earpiece)
        r.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        r.manager.reportPosture("call", null)
        r.fold.set(false)
        runCurrent()
        assertEquals(listOf("route s", "route e"), r.sip.routes())

        val headset = Rig(this, unfolded = true)
        placedCall(headset)
        headset.manager.reportPosture("call", Posture.TABLETOP)
        runCurrent()
        leg(headset, listOf(earpiece, speaker, buds), buds)
        assertTrue(headset.sip.routes().isEmpty())
        assertFalse(headset.call!!.speakerByFold)
    }

    @Test
    fun telecomEndpointChangesMoveLinphoneAlong() = runTest {
        val r = Rig(this)
        placedCall(r)
        leg(r, listOf(earpiece, speaker, wired), earpiece)
        // A headset plugged in: Telecom moves the call, Linphone follows.
        r.telecom.callbacks!!.onEndpointChanged(RouteType.WIRED, "Wired headset")
        runCurrent()
        assertEquals(listOf("route w"), r.sip.routes())
        // Already in step: nothing to do.
        leg(r, listOf(earpiece, speaker, wired), wired)
        r.telecom.callbacks!!.onEndpointChanged(RouteType.WIRED, "Wired headset")
        // An endpoint Linphone doesn't have is only logged.
        r.telecom.callbacks!!.onEndpointChanged(RouteType.BLUETOOTH, "Car")
        runCurrent()
        assertEquals(listOf("route w"), r.sip.routes())
        assertTrue("system changes aren't requested back", r.telecom.routes.isEmpty())
    }

    @Test
    fun oneCallAtATime() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        assertEquals("Another call is using the line.", r.manager.place("0201234567"))
        r.manager.onPush(incomingPush())
        runCurrent()
        assertEquals(outId, r.call!!.callId)
    }

    @Test
    fun endedPushBeforeIncomingPreventsLateRing() = runTest {
        val r = Rig(this)
        r.manager.onPush(endedPush("caller_cancelled"))
        r.manager.onPush(incomingPush())
        runCurrent()
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun answerOfflineRestoresRingDeadlineAndHangupDuringAnswerHangsUpServer() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = 20))
        runCurrent()
        r.manager.answer() // throws IOException -> returns to RINGING with deadline intact
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        advanceTimeBy(20_001)
        assertEquals("Missed call", r.call!!.end!!.title)

        val r2 = Rig(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        r2.backend.answerResult = { gate.await(); answerResponse() }
        r2.manager.onPush(incomingPush())
        runCurrent()
        r2.manager.answer()
        runCurrent()
        r2.manager.hangup()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertTrue(r2.backend.log.contains("hangup $callId"))
        assertTrue(r2.sip.log.isEmpty())
    }

    @Test
    fun pinMismatchStopsStreamRetryUntilRetried() = runTest {
        val r = Rig(this)
        r.backend.streamError = { IOException("tls", CertificateException("pin mismatch")) }
        r.manager.setForeground(true)
        runCurrent()
        advanceTimeBy(20_000)
        assertEquals(1, r.listener.pinMismatch)
        assertEquals(1, r.backend.streamAttempts)

        r.backend.streamError = null
        r.manager.retryStream()
        runCurrent()
        assertEquals(2, r.backend.streamAttempts)
    }

    @Test
    fun signOutStopsLiveSipLegAndIgnoresInvalidDtmf() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        r.manager.sendDtmf('+')
        runCurrent()
        assertEquals("", r.call!!.dtmf)
        r.manager.onSignedOut()
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertTrue(r.sip.log.contains("hangup"))
    }

    @Test
    fun telecomInactiveMutesMicAndSpeakerAndRestoresPriorMuteState() = runTest {
        // Case 1: call was unmuted -> inactive mutes mic+speaker, ignores Telecom mute toggle, active restores unmuted.
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertFalse(r.call!!.muted)

        r.telecom.callbacks!!.onSetInactive()
        runCurrent()
        assertTrue(r.call!!.muted)
        assertTrue(r.sip.log.contains("mute true"))
        assertTrue(r.sip.log.contains("speakerMute true"))

        // Duplicate inactive callback and system mute toggle during the SIM call must not clobber saved state.
        r.telecom.callbacks!!.onSetInactive()
        r.telecom.callbacks!!.onMuteChanged(false)
        runCurrent()
        assertTrue(r.call!!.muted)

        r.telecom.callbacks!!.onSetActive()
        runCurrent()
        assertFalse(r.call!!.muted)
        assertEquals("speakerMute false", r.sip.log[r.sip.log.size - 2])
        assertEquals("mute false", r.sip.log.last())

        // Case 2: call was already muted -> inactive mutes speaker too, active unmutes speaker while preserving mic mute.
        r.manager.setMuted(true)
        runCurrent()
        assertTrue(r.call!!.muted)
        r.sip.log.clear()

        r.telecom.callbacks!!.onSetInactive()
        runCurrent()
        assertTrue(r.call!!.muted)
        assertEquals(listOf("mute true", "speakerMute true"), r.sip.log)

        r.telecom.callbacks!!.onSetActive()
        runCurrent()
        assertTrue(r.call!!.muted)
        assertEquals(listOf("mute true", "speakerMute true", "speakerMute false", "mute true"), r.sip.log)

        // Case 3: ending a call while inactive clears speaker mute cleanly.
        r.sip.log.clear()
        r.telecom.callbacks!!.onSetInactive()
        runCurrent()
        r.manager.hangup()
        runCurrent()
        assertTrue(r.sip.log.contains("speakerMute false"))
    }

    // ---- warming SIP up, and reloads that wait for the call ----

    @Test
    fun ringingPreparesSipAndAnswerJoinsTheSameAccount() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        assertEquals(listOf("prepare dev-x"), r.sip.warm)
        assertTrue("preparing places nothing", r.sip.log.isEmpty())
        r.manager.answer()
        runCurrent()
        assertEquals(listOf("join attach0f1e2d3c4b5a69788796a5b4c3d2e1f0 $callId"), r.sip.log)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(listOf("prepare dev-x"), r.sip.warm)
    }

    @Test
    fun aCallThatEndsWithoutAJoinStopsThePreparedSip() = runTest {
        val declined = Rig(this)
        declined.manager.onPush(incomingPush())
        runCurrent()
        declined.manager.decline()
        runCurrent()
        assertEquals(listOf("prepare dev-x", "unprepare"), declined.sip.warm)

        val missed = Rig(this)
        missed.manager.onPush(incomingPush(id = outId, expiresInS = 10))
        runCurrent()
        advanceTimeBy(11_000)
        runCurrent()
        assertEquals(CallPhase.ENDED, missed.call!!.phase)
        assertEquals(listOf("prepare dev-x", "unprepare"), missed.sip.warm)

        val elsewhere = Rig(this)
        elsewhere.manager.onPush(incomingPush())
        runCurrent()
        elsewhere.manager.onPush(endedPush("answered_elsewhere"))
        runCurrent()
        assertEquals(CallPhase.ENDED, elsewhere.call!!.phase)
        assertEquals(listOf("prepare dev-x", "unprepare"), elsewhere.sip.warm)
    }

    @Test
    fun placingPreparesSipWhileThePostIsInFlight() = runTest {
        val r = Rig(this)
        r.backend.placeResult = {
            // The POST is out: SIP is already being prepared.
            assertEquals(listOf("prepare dev-x"), r.sip.warm)
            placed()
        }
        assertNull(r.manager.place("06 1234 5678"))
        runCurrent()
        assertEquals("join attacha1b2c3d4e5f60718293a4b5c6d7e8f90 $outId", r.sip.log.single())

        val refused = Rig(this)
        refused.backend.placeResult = { throw ApiException(403, "number_not_allowed") }
        refused.manager.place("06 1234 5678")
        runCurrent()
        assertEquals(CallPhase.ENDED, refused.call!!.phase)
        assertEquals(listOf("prepare dev-x", "unprepare"), refused.sip.warm)
    }

    @Test
    fun aHelloWhileRingingReloadsOnceTheCallConnects() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(view(1, "ringing", "ringing")))))
        runCurrent()
        // The hello's call views still apply at once; only the reloads wait.
        assertEquals("+31201234567", r.call!!.number)
        assertEquals(0, r.listener.hellos)
        r.manager.answer()
        runCurrent()
        assertEquals(0, r.listener.hellos)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals(1, r.listener.hellos)
        // Once only: hanging up doesn't reload again.
        r.manager.hangup()
        runCurrent()
        assertEquals(1, r.listener.hellos)
    }

    @Test
    fun aHelloWhileRingingReloadsWhenTheCallEndsAndAtOnceWhenIdle() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(view(1, "ringing", "ringing")))))
        runCurrent()
        assertEquals(0, r.listener.hellos)
        r.manager.decline()
        runCurrent()
        assertEquals(1, r.listener.hellos)

        val idle = Rig(this)
        idle.manager.setForeground(true)
        runCurrent()
        idle.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", emptyList())))
        runCurrent()
        assertEquals(1, idle.listener.hellos)
    }

    @Test
    fun signingOutDropsAWaitingHello() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(view(1, "ringing", "ringing")))))
        runCurrent()
        r.manager.onSignedOut()
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(0, r.listener.hellos)
    }

    // ---- the assistant (contract 4.16) ----

    private fun assistantView(version: Long, state: String, device: String, reason: String? = null, screening: AssistantScreening? = null) =
        view(version, state, device, reason).copy(
            ringExpiresAt = if (state == "screening") "2026-12-10T21:05:25Z" else null,
            assistant = CallAssistant("2026-12-10T21:04:20Z", screening),
        )

    private fun push(kind: String, sentAtMs: Long, vararg extra: Pair<String, String>) = PushMessage.parse(
        mapOf("v" to "1", "kind" to kind, "call_id" to callId, "expires_at" to "${sentAtMs / 1000 + 20}", "sent_at_ms" to "$sentAtMs") + extra,
    )!!

    private fun screenedPush(sentAtMs: Long) = push("call.incoming", sentAtMs, "screened" to "1")

    private fun screenedEndedPush(sentAtMs: Long, reason: String) = push("call.ended", sentAtMs, "reason" to reason, "screened" to "1")

    @Test
    fun theAssistantAnsweringEndsTheRingingQuietly() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(ReceptionistRules.ANSWERED, r.call!!.end!!.title)
        assertFalse(r.call!!.end!!.missed)
        // No missed-call notice: the call shows in Recents with what came of it.
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
    }

    @Test
    fun theStreamEndsTheRingingQuietlyAndShowsTheAssistantsCall() = runTest {
        val r = Rig(this)
        // In front: the stream stays open after the ringing ends (in the background it closes,
        // and the next foreground's hello says what the assistant has).
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        runCurrent()
        assertEquals(ReceptionistRules.ANSWERED, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertEquals("The assistant is answering · 020 123 4567", r.manager.assistantCall.value!!.text)
        // Ended: the bar goes; an older view doesn't bring it back.
        r.backend.events.send(LinkEvent.Call(assistantView(6, "ended", "assistant", reason = "assistant")))
        r.backend.events.send(LinkEvent.Call(assistantView(4, "assistant", "assistant")))
        runCurrent()
        assertNull(r.manager.assistantCall.value)
    }

    // ---- suspected spam (contract 4.19) ----

    private fun spamView(fixture: String): CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture(fixture)).copy(callId = callId)

    @Test
    fun theSpamLabelArrivingWhileRingingUpdatesTheRingInPlace() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_ringing.json").copy(version = 1, suspectedSpam = null)))
        runCurrent()
        assertFalse(r.call!!.suspectedSpam)
        assertFalse(r.host.shown.last().suspectedSpam)
        val posted = r.host.shown.size
        // The Gateway's label comes a moment later, in a newer view of the same ringing call.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_ringing.json")))
        runCurrent()
        assertTrue(r.call!!.suspectedSpam)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        // The notification is posted again with the label; Telecom isn't told of a second ring.
        assertEquals(posted + 1, r.host.shown.size)
        assertTrue(r.host.shown.last().suspectedSpam)
        assertEquals(listOf("incoming"), r.telecom.log)
        // An older view without the label never takes it away.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_ringing.json").copy(version = 1, suspectedSpam = null)))
        runCurrent()
        assertTrue(r.call!!.suspectedSpam)
        // The number never reaches a log through toString.
        assertFalse("+316" in r.call.toString())
        assertTrue("spam=true" in r.call.toString())
    }

    @Test
    fun linkSendingSuspectedSpamToTheAssistantEndsTheRingAsIfAnotherPhoneDid() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        // No phone of ours pressed Assistant: Link took the call on the Gateway's label.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(ReceptionistRules.ANSWERED, r.call!!.end!!.title)
        assertFalse(r.call!!.end!!.missed)
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertFalse("assistant" in r.backend.log)
        // Then the assistant answers: the card and the bar carry the label.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_assistant.json")))
        runCurrent()
        assertTrue(r.manager.assistantCall.value!!.suspectedSpam)
        assertEquals("The assistant is answering · 06 1234 5678 · Suspected spam", r.manager.assistantCall.value!!.text)
        // A later view without it (an older server) keeps the label.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_assistant.json").copy(version = 4, suspectedSpam = null)))
        runCurrent()
        assertTrue(r.manager.assistantCall.value!!.suspectedSpam)
    }

    @Test
    fun theLiveViewAndThePickedUpCallKeepTheSpamLabel() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant").copy(suspectedSpam = true) }
        r.backend.liveResult = { liveTranscript() }
        r.backend.pickupResult = { pickupResponse() }
        r.manager.watchLive(liveId)
        runCurrent()
        assertTrue(r.manager.live.value!!.suspectedSpam)
        assertFalse("+316" in r.manager.live.value.toString())
        r.manager.pickUp()
        runCurrent()
        assertTrue(r.call!!.suspectedSpam)
        assertTrue(r.host.shown.last().suspectedSpam)
    }

    @Test
    fun aCallWithoutTheLabelShowsNone() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        r.manager.watchLive(liveId)
        runCurrent()
        assertFalse(r.manager.live.value!!.suspectedSpam)
    }

    // Link sends a suspected spam call to the assistant about a second into the ring, so these
    // races are likely now: a slow push, Answer pressed just then, the label after the end.

    @Test
    fun aPushThatComesAfterTheAssistantTookTheCallDoesntRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        val taken = spamView("call_inbound_spam_assistant.json")
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:06Z", listOf(taken))))
        runCurrent()
        // FCM delivers the first ring's push late: the stream already said the assistant has it.
        r.manager.onPush(incomingPush())
        runCurrent()
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
        advanceTimeBy(60_001)
        assertTrue(r.host.missed.isEmpty())
        // The assistant puts the caller through: that ring's own push rings.
        r.manager.onPush(push("call.incoming", base + 61_000, "screened" to "1"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
    }

    @Test
    fun aPushAfterTheViewSaysLinkIsSendingItToTheAssistantDoesntRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        // The stream says Link is sending the ring to the assistant before this phone's push came.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertNull(r.call)
        r.manager.onPush(incomingPush())
        runCurrent()
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
        // A call that ended before its push came doesn't ring either.
        val other = "6b7c8d9e-0f1a-4b2c-8d3e-4f5a6b7c8d9e"
        r.backend.events.send(LinkEvent.Call(view(2, "ended", "cleared", reason = "caller_cancelled", id = other)))
        runCurrent()
        r.manager.onPush(incomingPush(id = other))
        runCurrent()
        assertNull(r.call)
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun aLateAnswerRefusalNeverEndsTheScreenedRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw ApiException(409, "invalid_call_state") }
        r.manager.answer()
        runCurrent()
        // Link takes it to the assistant, which puts the caller through: a new ring of the same call.
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_assistant.json")))
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        r.manager.onPush(push("call.incoming", base + 20_000, "screened" to "1"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // The first ring's Answer is refused only now: the screened ring rings on.
        reply.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertNull(r.call!!.end)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
    }

    @Test
    fun aLateAnswerReplyFromOfflineNeverTouchesTheScreenedRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw IOException("offline") }
        r.manager.answer()
        runCurrent()
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        r.manager.onPush(push("call.incoming", base + 20_000, "screened" to "1"))
        runCurrent()
        reply.complete(Unit)
        runCurrent()
        // Not set back to a silent ring: it rings as it did (only Link out of reach is learned).
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
        assertNull(r.call!!.end)
    }

    @Test
    fun answerPressedAsLinkTakesTheCallEndsQuietly() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw ApiException(409, "invalid_call_state") }
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertTrue(r.host.missed.isEmpty())
        reply.complete(Unit)
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
    }

    @Test
    fun answerRefusedBeforeTheTakeoverIsHeardReadsWhereTheCallIs() = runTest {
        // In the background: no stream, the refusal comes first.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.backend.answerResult = { throw ApiException(409, "invalid_call_state") }
        r.backend.callView = { spamView("call_inbound_spam_assistant.json") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertTrue(r.host.missed.isEmpty())
        // A refusal for anything else still says so.
        val s = Rig(this)
        s.backend.streamConnects = false
        s.backend.answerResult = { throw ApiException(409, "invalid_call_state") }
        s.backend.callView = { view(2, "ringing", "ringing") }
        s.manager.onPush(incomingPush())
        runCurrent()
        s.manager.answer()
        advanceTimeBy(201)
        runCurrent()
        assertEquals("Couldn't connect the call", s.call!!.end!!.title)
    }

    @Test
    fun answerRefusedDuringAssistantReservationChecksOnceMoreWithoutAnsweringAgain() = runTest {
        val r = Rig(this)
        r.backend.streamConnects = false
        r.backend.answerResult = { throw ApiException(409, "invalid_call_state") }
        r.manager.onPush(incomingPush())
        runCurrent()
        var reads = 0
        r.backend.callView = {
            if (++reads == 1) view(1, "ringing", "ringing") else spamView("call_inbound_spam_assistant.json")
        }
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        advanceTimeBy(201)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(1, r.backend.log.count { it.startsWith("answer") })
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun answerPressedAsThePushSaysTheAssistantTookItEndsQuietly() = runTest {
        val r = Rig(this)
        r.backend.streamConnects = false
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw ApiException(409, "invalid_call_state") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        assertTrue(r.host.missed.isEmpty())
        reply.complete(Unit)
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
    }

    @Test
    fun aJoinThatDoesntComeUpAfterAnswerStillSaysTheAssistantHasItAgain() = runTest {
        // Answered and joining: the assistant taking the call back is a failed join, not Link's takeover.
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        r.backend.events.send(LinkEvent.Call(view(3, "assistant", "assistant")))
        runCurrent()
        assertEquals(CallRules.BACK_TO_ASSISTANT, r.call!!.end)
    }

    @Test
    fun anEndedRingThatGainsTheLabelStillClosesTheCallScreen() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        // The push ends the ring before the stream's labelled view arrives.
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        runCurrent()
        assertNull(r.call)
        assertEquals(1, r.listener.finished)
    }

    @Test
    fun anEndCleanupNeverClosesALaterRingOfTheSameCall() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        // Put through at once: the screened ring of the same call starts before the end screen goes.
        r.manager.onPush(push("call.incoming", base + 1_000, "screened" to "1"))
        runCurrent()
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertEquals(0, r.listener.finished)
    }

    @Test
    fun aRingTheSameViewEndsIsntPostedAgainAsRinging() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_ringing.json").copy(version = 1, suspectedSpam = null)))
        runCurrent()
        val posted = r.host.shown.size
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(posted, r.host.shown.size)
        assertTrue(r.call!!.suspectedSpam)
    }

    // Every request remembers the turn it was sent in (each ring, the screened one too, each call
    // placed or picked up); its reply counts only while that turn is current, and a view never
    // goes over a newer one of the call.

    @Test
    fun aReadAfterAnAnswerRefusalNeverEndsTheScreenedRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.answerResult = { throw ApiException(409, "invalid_call_state") }
        val read = CompletableDeferred<Unit>()
        var reads = 0
        r.backend.callView = { if (++reads == 1) { read.await(); spamView("call_inbound_spam_assistant.json") } else assistantView(4, "screening", "ringing") }
        r.manager.answer()
        runCurrent()
        // Refused: the read of where the call is goes out, and Link's takeover and put-through come first.
        assertEquals(1, reads)
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        r.manager.onPush(screenedPush(base + 2_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        // The read answers only now, with the assistant's view from before the put-through.
        read.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
        assertNull(r.call!!.end)
        assertEquals(1, r.telecom.log.count { it.startsWith("disconnect") })
    }

    @Test
    fun aPutThroughWhileAnswerIsOutRingsAsTheScreenedRing() = runTest {
        // In the background: the event saying Link took the call to the assistant never comes.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw ApiException(409, "invalid_call_state") }
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        r.manager.onPush(screenedPush(base + 2_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
        assertTrue(r.host.shown.last().screened)
        // The first ring's Answer is refused only now: the screened ring rings on, and answers.
        reply.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertNull(r.call!!.end)
        r.backend.answerResult = { answerResponse() }
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertEquals(1, r.sip.log.count { it.startsWith("join") })
    }

    @Test
    fun aLateAnswerRefusalNeverEndsAPickupOfTheSameCall() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw ApiException(409, "invalid_call_state") }
        r.manager.answer()
        runCurrent()
        val taken = spamView("call_inbound_spam_assistant.json")
        r.backend.events.send(LinkEvent.Call(taken))
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, r.call!!.end)
        // Picked up from the assistant's live view before the Answer's refusal comes.
        r.backend.callView = { taken }
        r.backend.liveResult = { liveTranscript() }
        r.backend.pickupResult = { pickupResponse().let { it.copy(call = it.call.copy(callId = callId)) } }
        r.manager.watchLive(callId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        reply.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertNull(r.call!!.end)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
    }

    @Test
    fun aLateAssistantRefusalNeverEndsACallPlacedAfter() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.assistantResult = { reply.await(); throw ApiException(409, "call_answered_elsewhere") }
        r.manager.sendToAssistant()
        runCurrent()
        // The caller hangs up; a call is placed and connects before the refusal comes.
        r.manager.onPush(endedPush("caller_cancelled"))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        r.backend.placeResult = { placed() }
        assertNull(r.manager.place("06 1234 5678"))
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        reply.complete(Unit)
        runCurrent()
        assertEquals(outId, r.call!!.callId)
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertNull(r.call!!.end)
    }

    @Test
    fun aLatePickupSuccessNeverHangsUpTheNewerPickup() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        val first = CompletableDeferred<Unit>()
        var pickups = 0
        r.backend.pickupResult = { if (++pickups == 1) first.await(); pickupResponse() }
        r.manager.watchLive(liveId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        assertTrue(r.manager.live.value!!.pickingUp)
        // The live view closes and opens again, and Pick up is pressed again: Link answers that one first.
        r.manager.stopWatchingLive(liveId)
        r.manager.watchLive(liveId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        first.complete(Unit)
        runCurrent()
        assertFalse("hangup $liveId" in r.backend.log)
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals(1, r.sip.log.count { it.startsWith("join") })
    }

    @Test
    fun aLateTranscribeReplyFromTheFirstRingNeverEndsTheScreenedRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.transcribeResult = { _, on -> reply.await(); TranscribeResponse(assistantView(3, "assistant", "assistant").copy(transcribe = on)) }
        r.manager.setTranscribe(true)
        runCurrent()
        // Link takes the call to the assistant, which puts the caller through before the PUT's reply comes.
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        val read = CompletableDeferred<Unit>()
        r.backend.callView = { read.await(); assistantView(4, "screening", "ringing").copy(transcribe = true) }
        r.manager.onPush(screenedPush(base + 2_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        reply.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
        assertNull(r.call!!.end)
        // The screened ring's own view comes after: it rings on, with the switch as Link has it.
        read.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertEquals(true, r.call!!.transcribe)
    }

    @Test
    fun aPutThroughAfterAMissedReturnToTheAssistantStillRings() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        // The last this phone heard: another phone picked the call up from the assistant.
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        r.backend.events.send(LinkEvent.Call(assistantView(4, "answering", "answered_elsewhere")))
        runCurrent()
        // Its join failed and the call went back to the assistant, unheard here; then it was put through.
        r.backend.callView = { assistantView(7, "screening", "ringing") }
        r.manager.onPush(screenedPush(base + 1_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        // A read right away says the ring is still on.
        assertTrue("GET $callId" in r.backend.log)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
    }

    @Test
    fun aScreenedPushAfterThePutThroughIsOverDoesntRing() = runTest {
        // The stream is down: the live view of the assistant's call reads it every 2 s.
        val r = Rig(this)
        r.backend.streamConnects = false
        var now = assistantView(3, "assistant", "assistant")
        r.backend.callView = { now }
        r.backend.liveResult = { liveTranscript() }
        r.manager.watchLive(callId)
        runCurrent()
        // It reads the put-through (whose push is slow here), and then, nobody taking it, the assistant again.
        now = assistantView(4, "screening", "ringing")
        advanceTimeBy(CallManager.FIRST_POLL_MS + 1)
        runCurrent()
        assertEquals(LiveStage.SCREENING, r.manager.live.value!!.stage)
        now = assistantView(5, "assistant", "assistant")
        advanceTimeBy(CallManager.POLL_MS)
        runCurrent()
        assertEquals(LiveStage.ASSISTANT, r.manager.live.value!!.stage)
        r.manager.onPush(screenedPush(base + 5_000))
        runCurrent()
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun aLateAnswerFailureNeverTurnsTheScreenedRingsDeclineIntoSilence() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw IOException("offline") }
        r.manager.answer()
        runCurrent()
        r.backend.events.send(LinkEvent.Call(spamView("call_inbound_spam_sent.json")))
        runCurrent()
        r.backend.callView = { assistantView(4, "screening", "ringing") }
        r.manager.onPush(screenedPush(base + 2_000))
        runCurrent()
        assertTrue(r.call!!.serverReachable)
        // The first ring's Answer fails only now.
        reply.complete(Unit)
        runCurrent()
        assertTrue(r.call!!.serverReachable)
        assertTrue(r.host.shown.last().serverReachable)
        r.manager.decline()
        runCurrent()
        assertEquals("Declined", r.call!!.end!!.title)
        assertTrue("decline" in r.backend.log)
    }

    @Test
    fun aReconnectsViewThatEndsTheRingIsntPostedAsRingingFirst() = runTest {
        // Polled while the stream is down.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(incomingPush())
        advanceTimeBy(CallManager.FIRST_POLL_MS + 1)
        runCurrent()
        assertFalse(r.call!!.serverReachable)
        val posted = r.host.shown.size
        r.backend.callView = { view(3, "ended", "cleared", reason = "caller_cancelled") }
        advanceTimeBy(CallManager.POLL_MS)
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertTrue(r.host.shown.drop(posted).none { it.phase == CallPhase.RINGING })
        // The stream comes back; its hello no longer lists the call, and the read says it ended.
        val s = Rig(this)
        s.backend.streamConnects = false
        s.manager.onPush(incomingPush())
        runCurrent()
        assertFalse(s.call!!.serverReachable)
        val shown = s.host.shown.size
        s.backend.callView = { view(3, "ended", "cleared", reason = "caller_cancelled") }
        s.backend.streamConnects = true
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(CallPhase.RINGING, s.call!!.phase)
        s.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:07Z", emptyList())))
        runCurrent()
        assertEquals(CallPhase.ENDED, s.call!!.phase)
        assertTrue(s.host.shown.drop(shown).none { it.phase == CallPhase.RINGING })
    }

    // The ring follows the newest view. A view from before the put-through (it has no
    // `assistant.screening` yet) never ends the screened ring, and an older view never rings.

    @Test
    fun aQueuedAssistantViewNeverEndsTheScreenedRingThatFollowsIt() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        // The put-through's push comes before the stream's queued view of the assistant taking the call.
        r.manager.onPush(screenedPush(base + 3_000))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertNull(r.call!!.end)
        r.backend.events.send(LinkEvent.Call(assistantView(4, "screening", "ringing", screening = AssistantScreening())))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        // A newer view from the put-through on still ends it.
        r.backend.events.send(LinkEvent.Call(assistantView(5, "assistant", "assistant", screening = AssistantScreening())))
        runCurrent()
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
    }

    @Test
    fun aQueuedAssistantViewNeverEndsAScreenedRingStartedByItsPush() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        val read = CompletableDeferred<Unit>()
        val now = assistantView(4, "screening", "ringing", screening = AssistantScreening())
        r.backend.callView = { read.await(); now }
        r.manager.onPush(screenedPush(base + 3_000))
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        r.backend.events.send(LinkEvent.Call(now))
        runCurrent()
        read.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
    }

    @Test
    fun aScreenedPushAfterAViewOfThePutThroughConnectedElsewhereDoesntRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        // A reconnect's hello: another phone took the put-through, whose `screening` view this phone missed.
        val elsewhere = assistantView(6, "connected", "answered_elsewhere", screening = AssistantScreening())
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:07Z", listOf(elsewhere))))
        runCurrent()
        val read = CompletableDeferred<Unit>()
        r.backend.callView = { read.await(); elsewhere }
        r.manager.onPush(screenedPush(base + 5_000))
        runCurrent()
        assertEquals(0, r.host.shown.count { it.ringing })
        assertTrue(r.telecom.log.isEmpty())
        assertNull(r.call)
    }

    @Test
    fun anOlderPutThroughViewNeverRingsOverANewerOne() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(6, "connected", "answered_elsewhere", screening = AssistantScreening())))
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(4, "screening", "ringing", screening = AssistantScreening())))
        runCurrent()
        assertEquals(0, r.host.shown.count { it.ringing })
        assertTrue(r.telecom.log.isEmpty())
        assertNull(r.call)
    }

    @Test
    fun theSwitchShowsOnWhenAnotherPhoneTurnsItOnAfterAnEarlierRingsChange() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.transcribeResult = { _, on -> reply.await(); TranscribeResponse(view(2, "ringing", "ringing").copy(transcribe = on)) }
        r.manager.setTranscribe(false)
        runCurrent()
        r.manager.onPush(screenedPush(base + 5_000))
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(5, "screening", "ringing", screening = AssistantScreening()).copy(transcribe = false)))
        runCurrent()
        // The first ring's change is taken only now; then another phone turns it on.
        reply.complete(Unit)
        runCurrent()
        assertEquals(false, r.call!!.transcribe)
        r.backend.events.send(LinkEvent.Call(assistantView(6, "screening", "ringing", screening = AssistantScreening()).copy(transcribe = true)))
        runCurrent()
        assertEquals(true, r.call!!.transcribe)
        assertFalse(r.call!!.transcribeFailed)
    }

    @Test
    fun anEarlierRingsTranscribeOnIsShownThoughTheRingsViewIsOlder() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.transcribeResult = { _, on -> reply.await(); TranscribeResponse(view(2, "ringing", "ringing").copy(transcribe = on)) }
        r.manager.setTranscribe(true)
        runCurrent()
        r.manager.onPush(screenedPush(base + 5_000))
        runCurrent()
        reply.complete(Unit)
        runCurrent()
        // Link records it: the switch never says Off, though the ring's own view is older.
        assertEquals(true, r.call!!.transcribe)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
    }

    // Nothing sent before a sign-out acts after it.

    @Test
    fun aPickupThatSucceedsAfterSignOutNeverJoins() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        val reply = CompletableDeferred<Unit>()
        r.backend.pickupResult = { reply.await(); pickupResponse() }
        r.manager.watchLive(liveId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        assertTrue(r.manager.live.value!!.pickingUp)
        r.enrolled = false
        r.manager.onSignedOut()
        runCurrent()
        assertNull(r.manager.live.value)
        reply.complete(Unit)
        runCurrent()
        assertFalse(r.sip.log.any { it.startsWith("join") })
        assertFalse(r.host.mic)
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun aReadAfterARefusalThatAnswersAfterSignOutShowsNothing() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val read = CompletableDeferred<Unit>()
        r.backend.answerResult = { throw ApiException(409, "invalid_call_state") }
        r.backend.callView = { read.await(); assistantView(3, "assistant", "assistant") }
        r.manager.answer()
        runCurrent()
        assertTrue("GET $callId" in r.backend.log)
        r.enrolled = false
        r.manager.onSignedOut()
        runCurrent()
        read.complete(Unit)
        runCurrent()
        assertNull(r.manager.assistantCall.value)
        assertEquals("This phone was signed out", r.call!!.end!!.title)
    }

    @Test
    fun aLate401FromTheSignedOutAccountSignsNobodyOut() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        val reply = CompletableDeferred<Unit>()
        r.backend.answerResult = { reply.await(); throw ApiException(401, "unauthorized") }
        r.manager.answer()
        runCurrent()
        // Signed out, and in again, before the old account's Answer answers 401.
        r.manager.onSignedOut()
        runCurrent()
        reply.complete(Unit)
        runCurrent()
        assertEquals(0, r.listener.unauthorized)
    }

    @Test
    fun thePutThroughHidesTheAssistantsCallUntilItIsBack() = runTest {
        // As on the iPhone: “The assistant is answering” only while the call is `assistant`;
        // while it puts the caller through (`screening`) the phones ring instead.
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        runCurrent()
        assertNotNull(r.manager.assistantCall.value)
        r.backend.events.send(LinkEvent.Call(assistantView(4, "screening", "declined")))
        runCurrent()
        assertNull(r.manager.assistantCall.value)
        r.backend.events.send(LinkEvent.Call(assistantView(5, "assistant", "assistant")))
        runCurrent()
        assertEquals("The assistant is answering · 020 123 4567", r.manager.assistantCall.value!!.text)
    }

    @Test
    fun aPhoneThatNeverRangSeesTheAssistantsCall() = runTest {
        val contacts = ContactLookup { n -> if (n == "+31201234567") ContactMatch("Anna de Vries", "Work") else null }
        val r = Rig(this, contacts)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:04:30Z", listOf(assistantView(3, "assistant", "assistant")))))
        runCurrent()
        assertNull(r.call)
        assertEquals("The assistant is answering · Anna de Vries", r.manager.assistantCall.value!!.text)
        // The name and number never reach a log through toString.
        assertFalse("Anna" in r.manager.assistantCall.value.toString())
        // A reconnect's hello without it: gone.
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T21:06:30Z", emptyList())))
        runCurrent()
        assertNull(r.manager.assistantCall.value)
        // A stream that stops telling: the bar goes after the assistant's longest call.
        r.backend.events.send(LinkEvent.Call(assistantView(4, "assistant", "assistant")))
        runCurrent()
        advanceTimeBy(CallManager.ASSISTANT_SHOWN_MS + 1)
        assertNull(r.manager.assistantCall.value)
    }

    @Test
    fun aScreenedRingRingsAgainWithTheNameAndReasonFromTheView() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.onPush(push("call.ended", base + 15_000, "reason" to "assistant"))
        runCurrent()
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        assertNull(r.call)
        // The second ring of the same call: not a repeat of the first.
        r.manager.onPush(screenedPush(base + 40_000))
        r.manager.onPush(screenedPush(base + 40_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertNull(r.call!!.screenedName)
        assertEquals(listOf("incoming", "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", "incoming"), r.telecom.log)
        assertTrue(r.saved.containsKey("$callId|screened|call.incoming"))
        // The name and reason come with the view, never from the push.
        r.backend.events.send(LinkEvent.Call(assistantView(5, "screening", "ringing", screening = AssistantScreening("Jan de Vries", "Over de offerte"))))
        runCurrent()
        assertEquals("Jan de Vries", r.call!!.screenedName)
        assertEquals("Over de offerte", r.call!!.screenedReason)
        assertTrue(r.host.shown.last().screened)
        assertFalse("Jan" in r.call.toString() || "offerte" in r.call.toString())
    }

    @Test
    fun aLateFirstRingEndDoesntStopTheScreenedRing() = runTest {
        val r = Rig(this)
        r.manager.onPush(screenedPush(base + 40_000))
        runCurrent()
        assertTrue(r.call!!.screened)
        // The first ring's call.ended, delivered late: not screened, so not about this ring.
        r.manager.onPush(push("call.ended", base + 15_000, "reason" to "assistant"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // Nobody took it: the screened ring's own call.ended takes it back to the assistant, quietly.
        r.manager.onPush(screenedEndedPush(base + 60_000, "assistant"))
        runCurrent()
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        assertTrue(r.saved.containsKey("$callId|screened|call.ended"))
    }

    @Test
    fun aScreenedPushWhileTheFirstRingStillShowsMakesItTheScreenedRing() = runTest {
        // FCM may reorder in the background: the screened ring's push comes while the first ring
        // still shows here, before the first ring's call.ended.
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = 10))
        runCurrent()
        r.manager.onPush(screenedPush(base + 5_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.host.shown.last().screened)
        // The first ring's late call.ended (no screened flag) isn't about this ring.
        r.manager.onPush(push("call.ended", base + 3_000, "reason" to "assistant"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // The first ring's deadline no longer applies: the screened ring's does.
        advanceTimeBy(12_000)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // Nobody took it: the screened ring's own call.ended takes it back to the assistant.
        r.manager.onPush(screenedEndedPush(base + 20_000, "assistant"))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
        // The screened ring has a Telecom call of its own: the first ring's closes (the assistant took
        // that ring) when it starts, and the screened ring's when the assistant has the call back.
        val elsewhere = "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}"
        assertEquals(listOf("incoming", elsewhere, "incoming", elsewhere), r.telecom.log)
    }

    @Test
    fun aScreenedPushWhileTheFirstRingStillShowsRunsToItsOwnDeadline() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush(expiresInS = 10))
        runCurrent()
        r.manager.onPush(screenedPush(base + 5_000))
        runCurrent()
        // Past the first ring's deadline: still ringing; past the screened ring's: back to the assistant.
        advanceTimeBy(15_000)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        advanceTimeBy(10_001)
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun aScreeningViewWhileTheFirstRingStillShowsMakesItTheScreenedRing() = runTest {
        // The stream's view of the put-through reaches a phone still showing the first ring
        // (it missed the `assistant` view): it rings on as the screened one, with the name and reason.
        val r = Rig(this)
        r.manager.setForeground(true)
        r.manager.onPush(incomingPush(expiresInS = 10))
        runCurrent()
        r.backend.events.send(LinkEvent.Call(assistantView(4, "screening", "ringing", screening = AssistantScreening("Jan de Vries", "Over de offerte"))))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertEquals("Jan de Vries", r.call!!.screenedName)
        assertEquals("Over de offerte", r.call!!.screenedReason)
        assertTrue(r.host.shown.last().screened)
        // The first ring's late call.ended doesn't stop it.
        r.manager.onPush(push("call.ended", base + 3_000, "reason" to "assistant"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
    }

    @Test
    fun theScreenedRingsEndStopsItAfterTheFirstRingsEnd() = runTest {
        // The whole story in the background: the first ring, its end when the assistant answers,
        // the screened ring, and its own end when no phone takes it (contract 4.16).
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.onPush(push("call.ended", base + 15_000, "reason" to "assistant"))
        runCurrent()
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        r.manager.onPush(screenedPush(base + 40_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // A repeat of the first ring's end changes nothing.
        r.manager.onPush(push("call.ended", base + 15_000, "reason" to "assistant"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        r.manager.onPush(screenedEndedPush(base + 45_000, "assistant"))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
        // Its repeat is dropped, and a late screened ring doesn't ring again.
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        r.manager.onPush(screenedEndedPush(base + 45_000, "assistant"))
        r.manager.onPush(screenedPush(base + 40_000))
        runCurrent()
        assertEquals(listOf("incoming", "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", "incoming", "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}"), r.telecom.log)
    }

    @Test
    fun anotherPhoneTakingTheScreenedRingStopsIt() = runTest {
        val r = Rig(this)
        r.manager.onPush(screenedPush(base + 40_000))
        runCurrent()
        r.manager.onPush(screenedEndedPush(base + 42_000, "answered_elsewhere"))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun aScreenedRingsEndBeforeItsRingKeepsItSilent() = runTest {
        // FCM may reorder: the screened ring's end first, then the ring itself.
        val r = Rig(this)
        r.manager.onPush(screenedEndedPush(base + 45_000, "assistant"))
        r.manager.onPush(screenedPush(base + 40_000))
        runCurrent()
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun aScreenedRingThatRunsOutGoesBackQuietly() = runTest {
        val r = Rig(this)
        r.manager.onPush(screenedPush(base))
        runCurrent()
        advanceTimeBy(20_001)
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
    }

    @Test
    fun aScreenedRingTheAssistantTakesBackFromTheStreamSaysSo() = runTest {
        val r = Rig(this)
        r.manager.onPush(screenedPush(base))
        runCurrent()
        // Back with the assistant: the view keeps the put-through's `assistant.screening`.
        r.backend.events.send(LinkEvent.Call(assistantView(6, "assistant", "assistant", screening = AssistantScreening())))
        runCurrent()
        assertEquals(ReceptionistRules.BACK, r.call!!.end!!.title)
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun answeringAScreenedCallConnectsNormally() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(screenedPush(base))
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertEquals(listOf("join attach0f1e2d3c4b5a69788796a5b4c3d2e1f0 $callId"), r.sip.log)
        r.sip.state(SipLegState.CONNECTED, codec = "G722")
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        // The ring's 20 s no longer applies.
        advanceTimeBy(60_000)
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
    }

    @Test
    fun aScreenedRingFromTheStreamWithoutAPush() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertFalse(r.call!!.screened)
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        r.backend.events.send(LinkEvent.Call(assistantView(4, "screening", "ringing", screening = AssistantScreening(reason = "Over de offerte"))))
        runCurrent()
        // The screened ring follows the first ring's end at once.
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertNull(r.call!!.screenedName)
        assertEquals("Over de offerte", r.call!!.screenedReason)
        assertEquals(2, r.telecom.log.count { it == "incoming" })
    }

    // ---- rings (contract 4.2, Rings) ----

    /** The first ring's call.incoming from a Link with rings. */
    private fun ringPush(sentAtMs: Long = base) = push("call.incoming", sentAtMs, "ring" to "1")

    /** A put-through's call.incoming: screened, with its ring. */
    private fun putThroughPush(sentAtMs: Long, ring: Int = 2) = push("call.incoming", sentAtMs, "screened" to "1", "ring" to "$ring")

    /** A call.ended for [ring]: the first ring's has no screened, a later one's has. */
    private fun ringEndedPush(sentAtMs: Long, reason: String, ring: Int) =
        if (ring == 1) push("call.ended", sentAtMs, "reason" to reason, "ring" to "1")
        else push("call.ended", sentAtMs, "reason" to reason, "screened" to "1", "ring" to "$ring")

    private fun ringView(fixture: String): CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture(fixture))

    @Test
    fun answerDeclineAndAssistantSendTheFirstRingsNumber() = runTest {
        val a = Rig(this)
        a.manager.onPush(ringPush())
        runCurrent()
        assertEquals(1, a.call!!.ring)
        a.manager.answer()
        runCurrent()
        assertEquals(listOf("answer 1"), a.backend.rings)

        val d = Rig(this)
        d.manager.onPush(ringPush())
        runCurrent()
        d.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 1"), d.backend.rings)

        // The assistant can't take it: declined instead, for the same ring.
        val s = Rig(this)
        s.assistant = true
        s.backend.assistantResult = { throw ApiException(503, "assistant_unavailable") }
        s.manager.onPush(ringPush())
        runCurrent()
        s.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallRules.ASSISTANT_DECLINED, s.call!!.end)
        assertEquals(listOf("assistant 1", "decline 1"), s.backend.rings)
    }

    @Test
    fun thePutThroughSendsItsOwnRing() = runTest {
        // From its push, while the first ring still shows.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(ringPush())
        runCurrent()
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertEquals(2, r.call!!.ring)
        r.manager.answer()
        runCurrent()
        assertEquals(listOf("answer 2"), r.backend.rings)
        assertEquals(1, r.sip.log.count { it.startsWith("join") })

        // From its push alone, and declined.
        val d = Rig(this)
        d.manager.onPush(putThroughPush(base + testScheduler.currentTime))
        runCurrent()
        d.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 2"), d.backend.rings)

        // From the put-through's view, while the first ring still shows.
        val v = Rig(this)
        v.manager.onPush(ringPush(base + testScheduler.currentTime))
        runCurrent()
        v.backend.events.send(LinkEvent.Call(ringView("call_inbound_screening_ring.json")))
        runCurrent()
        assertTrue(v.call!!.screened)
        assertEquals(2, v.call!!.ring)
        v.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 2"), v.backend.rings)
    }

    @Test
    fun aRingFromTheStreamKeepsTheViewsNumber() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(ringView("call_inbound_ringing_ring.json")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertEquals(1, r.call!!.ring)
        val reports = r.backend.ringReports.map { it.second }
        assertEquals(listOf("notification_accepted", "received"), reports.map { it.event }.sorted())
        assertTrue(reports.all { it.source == "view" && it.ring == 1 && it.pushPriority == null })
        r.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 1"), r.backend.rings)
    }

    @Test
    fun noRingIsSentWhenLinkGaveTheCallNone() = runTest {
        // A Link before rings: no ring in the pushes or the views, so none in the requests ({}).
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        assertNull(r.call!!.ring)
        r.manager.answer()
        runCurrent()
        assertEquals(listOf("answer null"), r.backend.rings)

        val a = Rig(this)
        a.assistant = true
        a.backend.assistantResult = { throw ApiException(503, "assistant_unavailable") }
        a.manager.onPush(incomingPush())
        runCurrent()
        a.manager.sendToAssistant()
        runCurrent()
        assertEquals(listOf("assistant null", "decline null"), a.backend.rings)

        val s = Rig(this)
        s.backend.streamConnects = false
        s.manager.onPush(screenedPush(base + testScheduler.currentTime))
        runCurrent()
        assertNull(s.call!!.ring)
        s.manager.answer()
        runCurrent()
        assertEquals(listOf("answer null"), s.backend.rings)
        // Without rings the screened flag still keeps the first ring's late end off the screened ring.
        s.manager.onPush(endedPush("assistant"))
        runCurrent()
        assertEquals(CallPhase.RINGING, s.call!!.phase)
    }

    @Test
    fun anAnswerOnTheFirstRingSendsItsRingThoughThePutThroughCameMeanwhile() = runTest {
        val r = Rig(this)
        r.manager.onPush(ringPush())
        runCurrent()
        val gate = answerHeld(r) { throw ApiException(409, "invalid_call_state") }
        assertEquals(listOf("answer 1"), r.backend.rings)
        r.backend.events.send(LinkEvent.Call(ringView("call_inbound_screening_ring.json")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertEquals(2, r.call!!.ring)
        // Link refuses the first ring's Answer (its ring is over): dropped, never sent again without the ring.
        gate.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertNull(r.call!!.end)
        assertEquals(listOf("answer 1"), r.backend.rings)
        // Answer on the put-through: its own ring.
        r.backend.answerResult = { answerResponse() }
        r.manager.answer()
        runCurrent()
        assertEquals(listOf("answer 1", "answer 2"), r.backend.rings)
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertEquals(1, r.sip.log.count { it.startsWith("join") })
    }

    @Test
    fun aLateFirstRingEndNeverEndsThePutThroughRinging() = runTest {
        // FCM delivers the put-through's ring before the first ring's call.ended.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(ringPush())
        runCurrent()
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        r.manager.onPush(ringEndedPush(base + 1_000, "assistant", ring = 1))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        // The first ring's Telecom call closed when the put-through started (with a Telecom call of
        // its own); the late end closes nothing more.
        assertEquals(listOf("incoming", "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", "incoming"), r.telecom.log)
        assertTrue(r.telecom.isOpen(r.telecom.callbacks!!))
        // Its own end stops it.
        r.manager.onPush(ringEndedPush(base + 4_000, "answered_elsewhere", ring = 2))
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
    }

    @Test
    fun aLateFirstRingEndNeverEndsThePutThroughWhileAnswerIsOut() = runTest {
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(ringPush())
        runCurrent()
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        val gate = answerHeld(r) { answerResponse() }
        assertEquals(listOf("answer 2"), r.backend.rings)
        r.manager.onPush(ringEndedPush(base + 1_000, "assistant", ring = 1))
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertNull(r.call!!.end)
        gate.complete(Unit)
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertEquals(1, r.sip.log.count { it.startsWith("join") })
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun anEndForAnOlderRingIsIgnoredAndOneForTheShownRingOrLaterEndsIt() = runTest {
        // Rings beyond 2 (the contract doesn't promise only two): only the ring number tells them apart.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(putThroughPush(base, ring = 3))
        runCurrent()
        assertEquals(3, r.call!!.ring)
        r.manager.onPush(ringEndedPush(base + 1_000, "assistant", ring = 2))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        r.manager.onPush(ringEndedPush(base + 2_000, "answered_elsewhere", ring = 3))
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)

        // The first ring shows and the put-through's end comes (its ring missed): it ends the ring shown.
        val s = Rig(this)
        s.backend.streamConnects = false
        val t = base + testScheduler.currentTime
        s.manager.onPush(ringPush(t))
        runCurrent()
        s.manager.onPush(ringEndedPush(t + 3_000, "assistant", ring = 2))
        runCurrent()
        assertEquals(CallPhase.ENDED, s.call!!.phase)
        assertTrue(s.host.missed.isEmpty())
    }

    @Test
    fun aLateIncomingForAnOlderRingNeverRings() = runTest {
        // FCM delivers the first ring's call.incoming after the put-through's.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        r.manager.onPush(ringPush(base))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertEquals(2, r.call!!.ring)
        assertEquals(listOf("incoming"), r.telecom.log)

        // It comes only after the put-through ended and its screen closed (its first ring's end never came): still no ring.
        val s = Rig(this)
        s.backend.streamConnects = false
        val t = base + testScheduler.currentTime
        s.manager.onPush(putThroughPush(t + 2_000))
        runCurrent()
        s.manager.onPush(ringEndedPush(t + 4_000, "answered_elsewhere", ring = 2))
        runCurrent()
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        assertNull(s.call)
        s.manager.onPush(ringPush(t))
        runCurrent()
        assertNull(s.call)
        assertEquals(1, s.telecom.log.count { it == "incoming" })
    }

    @Test
    fun anAnswerRefusedForItsRingFollowsWhereTheCallIs() = runTest {
        // Link refuses the first ring's Answer before this phone heard of the put-through: the read rings it.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.backend.answerResult = { throw ApiException(409, "invalid_call_state") }
        r.backend.callView = { ringView("call_inbound_screening_ring.json") }
        r.manager.onPush(ringPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertEquals(2, r.call!!.ring)
        assertNull(r.call!!.end)
        assertEquals(listOf("answer 1"), r.backend.rings)
        assertEquals(1, r.backend.log.count { it == "answer" })
    }

    @Test
    fun anAssistantSendRefusedForItsRingIsNeverDeclined() = runTest {
        // Link is in reach here (the stream is up): offline the Assistant button doesn't show.
        // The read finds the put-through ringing: it rings here, and nothing is declined.
        val r = Rig(this)
        r.assistant = true
        r.backend.assistantResult = { throw ApiException(409, "invalid_call_state") }
        r.backend.callView = { ringView("call_inbound_screening_ring.json") }
        r.manager.onPush(ringPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertTrue(r.call!!.ringing)
        assertEquals(listOf("assistant 1"), r.backend.rings)

        // No read: the ring ends quietly as the assistant's (a later ring only follows the assistant), not declined.
        val s = Rig(this)
        s.assistant = true
        s.backend.assistantResult = { throw ApiException(409, "invalid_call_state") }
        s.manager.onPush(ringPush(base + testScheduler.currentTime))
        runCurrent()
        s.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallRules.ASSISTANT_ANSWERED, s.call!!.end)
        assertTrue(s.host.missed.isEmpty())
        assertEquals(listOf("assistant 1"), s.backend.rings)

        // Without a ring the refusal declines instead, as before rings.
        val o = Rig(this)
        o.assistant = true
        o.backend.assistantResult = { throw ApiException(409, "invalid_call_state") }
        o.manager.onPush(incomingPush(expiresInS = testScheduler.currentTime / 1000 + 60))
        runCurrent()
        o.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallRules.ASSISTANT_DECLINED, o.call!!.end)
        assertEquals(listOf("assistant null", "decline null"), o.backend.rings)
    }

    /**
     * The put-through's [ended] push comes first (FCM), then [late], a view from before it (a read, a
     * hello, the stream). [firstRing]: the first ring rang here before, and its ended screen shows.
     */
    private suspend fun TestScope.viewAfterTheEnd(ended: PushMessage, late: CallView, firstRing: Boolean = false): Rig {
        val r = Rig(this)
        if (firstRing) {
            r.manager.onPush(ringPush())
            runCurrent()
        }
        r.manager.onPush(ended)
        runCurrent()
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(late))
        runCurrent()
        return r
    }

    @Test
    fun theFirstRingsLateViewNeverRingsOnceThePutThroughEnded() = runTest {
        // The first ring is older than the one that ended.
        val r = viewAfterTheEnd(ringEndedPush(base + 3_000, "answered_elsewhere", ring = 2), ringView("call_inbound_ringing_ring.json"))
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun thePutThroughsLateViewNeverRingsOnceItEnded() = runTest {
        val r = viewAfterTheEnd(ringEndedPush(base + 3_000, "answered_elsewhere", ring = 2), ringView("call_inbound_screening_ring.json"))
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun thePutThroughsLateViewNeverRingsOnceItEndedWithoutRings() = runTest {
        // A Link before rings: the put-through's call.ended (screened) says it.
        val r = viewAfterTheEnd(screenedEndedPush(base + 3_000, "answered_elsewhere"), assistantView(4, "screening", "ringing"))
        assertNull(r.call)
        assertTrue(r.telecom.log.isEmpty())
    }

    @Test
    fun thePutThroughsLateViewNeverRingsWhileTheFirstRingsEndShows() = runTest {
        // The first ring rang here and the put-through's end ended it.
        val r = viewAfterTheEnd(ringEndedPush(base + 3_000, "answered_elsewhere", ring = 2), ringView("call_inbound_screening_ring.json"), firstRing = true)
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertFalse(r.call!!.screened)
        assertEquals(1, r.telecom.log.count { it == "incoming" })
    }

    @Test
    fun aPutThroughStartedByItsViewNeverRingsAgainForItsLatePush() = runTest {
        // The screening view turns the first ring into the put-through; it is declined and its screen
        // closes; then the put-through's push comes, late.
        val r = Rig(this)
        r.manager.onPush(ringPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(ringView("call_inbound_screening_ring.json")))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertEquals(2, r.call!!.ring)
        assertTrue(PushMessage.screenedKey(callId, PushMessage.Kind.INCOMING) in r.saved)
        r.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 2"), r.backend.rings)
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        assertNull(r.call)
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        assertNull(r.call)
        assertEquals(2, r.telecom.log.count { it == "incoming" })

        // A Link before rings: the same.
        val s = Rig(this)
        s.manager.onPush(incomingPush(expiresInS = testScheduler.currentTime / 1000 + 60))
        runCurrent()
        s.backend.events.send(LinkEvent.Call(assistantView(4, "screening", "ringing")))
        runCurrent()
        assertTrue(s.call!!.screened)
        s.manager.decline()
        runCurrent()
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        s.manager.onPush(screenedPush(base + testScheduler.currentTime))
        runCurrent()
        assertNull(s.call)
    }

    @Test
    fun anUnnumberedPushTakesTheRingFromTheViewOfTheSameRing() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        assertNull(r.call!!.ring)
        r.backend.events.send(LinkEvent.Call(ringView("call_inbound_ringing_ring.json")))
        runCurrent()
        assertEquals(1, r.call!!.ring)
        r.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 1"), r.backend.rings)

        // The put-through: an unnumbered screened push, then its own view.
        val p = Rig(this)
        p.manager.onPush(screenedPush(base + testScheduler.currentTime))
        runCurrent()
        assertNull(p.call!!.ring)
        p.backend.events.send(LinkEvent.Call(ringView("call_inbound_screening_ring.json")))
        runCurrent()
        assertEquals(2, p.call!!.ring)
        p.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 2"), p.backend.rings)
    }

    @Test
    fun anUnnumberedViewTakesTheRingFromThePushOfTheSameRing() = runTest {
        val r = Rig(this)
        r.manager.setForeground(true)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        assertNull(r.call!!.ring)
        r.manager.onPush(ringPush(base + testScheduler.currentTime))
        runCurrent()
        assertEquals(1, r.call!!.ring)
        assertEquals(1, r.telecom.log.count { it == "incoming" })
        r.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 1"), r.backend.rings)

        // Never another ring's number: the put-through's push doesn't number the first ring (it becomes the put-through).
        val s = Rig(this)
        s.manager.setForeground(true)
        runCurrent()
        s.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing")))
        runCurrent()
        s.manager.onPush(putThroughPush(base + testScheduler.currentTime))
        runCurrent()
        assertTrue(s.call!!.screened)
        assertEquals(2, s.call!!.ring)
        s.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 2"), s.backend.rings)
    }

    @Test
    fun aDeclineRefusedForItsRingFollowsWhereTheCallIs() = runTest {
        // Link is already on the put-through when this phone declines the first ring, and the put-through's
        // push and event never came: the refusal's read rings it here.
        val r = Rig(this)
        r.backend.declineResult = { throw ApiException(409, "invalid_call_state") }
        r.backend.callView = { ringView("call_inbound_screening_ring.json") }
        r.manager.onPush(ringPush())
        runCurrent()
        r.manager.decline()
        runCurrent()
        assertEquals(listOf("decline 1"), r.backend.rings)
        assertEquals(1, r.backend.log.count { it == "GET $callId" })
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        assertEquals(2, r.call!!.ring)
        assertTrue(r.call!!.ringing)
        // Its push, late: a repeat.
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        assertEquals(2, r.telecom.log.count { it == "incoming" })

        // The decline Link sends instead of the assistant: the same.
        val s = Rig(this)
        s.assistant = true
        s.backend.assistantResult = { throw ApiException(503, "assistant_unavailable") }
        s.backend.declineResult = { throw ApiException(409, "invalid_call_state") }
        s.backend.callView = { ringView("call_inbound_screening_ring.json") }
        s.manager.onPush(ringPush(base + testScheduler.currentTime))
        runCurrent()
        s.manager.sendToAssistant()
        runCurrent()
        assertEquals(listOf("assistant 1", "decline 1"), s.backend.rings)
        assertEquals(CallPhase.RINGING, s.call!!.phase)
        assertTrue(s.call!!.screened)
        assertEquals(2, s.call!!.ring)

        // Without a ring the refusal isn't about a ring: nothing is read.
        val o = Rig(this)
        o.backend.declineResult = { throw ApiException(409, "invalid_call_state") }
        o.backend.callView = { ringView("call_inbound_screening_ring.json") }
        o.manager.onPush(incomingPush(expiresInS = testScheduler.currentTime / 1000 + 60))
        runCurrent()
        o.manager.decline()
        runCurrent()
        assertTrue(o.backend.log.none { it.startsWith("GET") })
        assertEquals(CallPhase.ENDED, o.call!!.phase)
    }

    // ---- each action is for the ring it was raised for (contract 4.2, Rings) ----

    @Test
    fun aLateTelecomAnswerOfTheFirstRingNeverAnswersThePutThrough() = runTest {
        // Ring 1's Telecom call gets Answer (a headset, a watch); ring 2 starts before its callback runs.
        val r = Rig(this)
        r.backend.streamConnects = false
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(ringPush())
        runCurrent()
        val first = r.telecom.callbacks!!
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        assertEquals(2, r.call!!.ring)
        val second = r.telecom.callbacks!!
        assertFalse(first === second)
        first.onAnswer()
        runCurrent()
        // Nothing sent, the put-through rings on; only ring 1's own Telecom call is closed.
        assertTrue(r.backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        assertTrue("close ${TelecomPort.ANSWERED_ELSEWHERE}" in r.telecom.log)
        assertFalse(r.telecom.isOpen(first))
        assertTrue(r.telecom.isOpen(second))
        // The put-through's own Telecom call answers it.
        second.onAnswer()
        runCurrent()
        assertEquals(listOf("answer 2"), r.backend.rings)
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)

        // Ring 1 ended first and the put-through rang anew: the same.
        val s = Rig(this)
        s.backend.streamConnects = false
        val t = base + testScheduler.currentTime
        s.manager.onPush(ringPush(t))
        runCurrent()
        val old = s.telecom.callbacks!!
        s.manager.onPush(ringEndedPush(t + 1_000, "assistant", ring = 1))
        runCurrent()
        s.manager.onPush(putThroughPush(t + 2_000))
        runCurrent()
        old.onAnswer()
        runCurrent()
        assertTrue(s.backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, s.call!!.phase)
        assertEquals(2, s.call!!.ring)
        assertTrue(s.telecom.isOpen(s.telecom.callbacks!!))
    }

    @Test
    fun aLateTelecomRejectOfTheFirstRingNeverDeclinesThePutThrough() = runTest {
        // Link is in reach (the stream is up): a Decline would be sent.
        val r = Rig(this)
        r.manager.onPush(ringPush())
        runCurrent()
        val first = r.telecom.callbacks!!
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        val second = r.telecom.callbacks!!
        first.onDisconnect()
        runCurrent()
        assertTrue(r.backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        assertNull(r.call!!.end)
        assertTrue(r.telecom.isOpen(second))
        // The put-through's own Reject declines it, with its ring.
        second.onDisconnect()
        runCurrent()
        assertEquals(listOf("decline 2"), r.backend.rings)
        assertEquals(CallPhase.ENDED, r.call!!.phase)

        // Without ring numbers (a Link before rings) the turn still tells the rings apart.
        val s = Rig(this)
        s.manager.onPush(incomingPush(expiresInS = testScheduler.currentTime / 1000 + 60))
        runCurrent()
        val old = s.telecom.callbacks!!
        s.manager.onPush(screenedPush(base + testScheduler.currentTime))
        runCurrent()
        assertTrue(s.call!!.screened)
        old.onDisconnect()
        runCurrent()
        assertTrue(s.backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, s.call!!.phase)
    }

    @Test
    fun answerDeclineAndAssistantForTheFirstRingDoNothingOnceThePutThroughShows() = runTest {
        // The notification's Answer and Decline, the call screen's buttons and an Answer waiting for the
        // microphone question all carry the key of the ring they were raised for.
        // Link is in reach (the stream is up): a Decline would be sent.
        val r = Rig(this)
        r.assistant = true
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(ringPush())
        runCurrent()
        val first = r.call!!.key
        assertEquals(CallKey(callId, 1, r.call!!.turn), first)
        r.manager.onPush(putThroughPush(base + 2_000))
        runCurrent()
        val posts = r.host.shown.size
        r.manager.answer(first)
        r.manager.decline(first)
        r.manager.sendToAssistant(first)
        runCurrent()
        assertTrue(r.backend.rings.isEmpty())
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.ringing)
        assertNull(r.call!!.end)
        assertEquals(posts, r.host.shown.size)
        assertEquals(listOf("incoming", "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", "incoming"), r.telecom.log)
        // The put-through's own key answers it.
        r.manager.answer(r.call!!.key)
        runCurrent()
        assertEquals(listOf("answer 2"), r.backend.rings)

        // A key of an earlier call: nothing for the call that rings now.
        val s = Rig(this)
        s.manager.onPush(incomingPush(id = outId, expiresInS = testScheduler.currentTime / 1000 + 60))
        runCurrent()
        val earlier = s.call!!.key
        s.manager.decline(earlier)
        runCurrent()
        assertEquals(listOf("decline null"), s.backend.rings)
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        s.manager.onPush(incomingPush(expiresInS = testScheduler.currentTime / 1000 + 60))
        runCurrent()
        s.manager.answer(earlier)
        s.manager.decline(earlier)
        runCurrent()
        assertEquals(listOf("decline null"), s.backend.rings)
        assertEquals(CallPhase.RINGING, s.call!!.phase)
        assertEquals(callId, s.call!!.callId)
    }

    // ---- send to the assistant, the live view, pick up (contract 4.16) ----

    private fun assistantResponse(): AssistantResponse =
        LinkJson.decodeFromString(AssistantResponse.serializer(), RepoFiles.fixture("assistant_response.json"))

    private val liveId = "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"

    private fun liveCall(version: Long, state: String, device: String, reason: String? = null, transcribe: Boolean? = false): CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant.json"))
            .copy(version = version, state = state, device = device, endReason = reason, transcribe = transcribe)

    private fun liveTranscript(): LiveTranscript =
        LinkJson.decodeFromString(LiveTranscript.serializer(), RepoFiles.fixture("live_transcript_response.json"))

    private fun liveEvent(): LiveTranscriptEvent =
        LinkJson.decodeFromString(LiveTranscriptEvent.serializer(), RepoFiles.fixture("live_transcript_event.json"))

    private fun pickupResponse(): AnswerResponse =
        LinkJson.decodeFromString(AnswerResponse.serializer(), RepoFiles.fixture("pickup_response.json"))

    @Test
    fun theFirstRingOffersTheAssistantOnlyWhileLinkHasOne() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        assertFalse(r.call!!.canSendToAssistant)
        r.assistant = true
        r.manager.offersChanged()
        runCurrent()
        assertTrue(r.call!!.canSendToAssistant)
        assertTrue(r.host.shown.last().canSendToAssistant)
        // The put-through's ring is answered or declined: never sent to the assistant again.
        r.manager.onPush(screenedPush(base + 1_000))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertFalse(r.call!!.canSendToAssistant)
        r.manager.sendToAssistant()
        runCurrent()
        assertFalse("assistant" in r.backend.log)
    }

    @Test
    fun sendingToTheAssistantStopsTheRingWithTheContactsGivenName() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.givenNames = mapOf("+31201234567" to "  Anna  ")
        r.backend.assistantResult = { assistantResponse() }
        r.manager.onPush(incomingPush(), PushCaller("+31201234567", ContactMatch("Anna de Vries")))
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        assertEquals(listOf<String?>("Anna"), r.backend.firstNames)
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(CallRules.SENT_TO_ASSISTANT, r.call!!.end)
        assertFalse("decline" in r.backend.log)
        // Quiet: no missed call, and Core-Telecom hears someone else took it.
        assertTrue(r.host.missed.isEmpty())
        assertEquals("disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", r.telecom.log.last())
        // Its own end event later says the same.
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant")))
        runCurrent()
        assertEquals(CallRules.SENT_TO_ASSISTANT, r.call!!.end)
    }

    @Test
    fun anUnknownNumberIsSentWithoutAName() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.backend.assistantResult = { assistantResponse() }
        r.manager.onPush(incomingPush(), PushCaller("+31201234567"))
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        assertEquals(listOf<String?>(null), r.backend.firstNames)
        assertEquals(CallRules.SENT_TO_ASSISTANT, r.call!!.end)
    }

    @Test
    fun aRingEndedByTheAssistantWhileSendingSaysSentNotAnswered() = runTest {
        val r = Rig(this)
        r.assistant = true
        val reply = CompletableDeferred<AssistantResponse>()
        r.backend.assistantResult = { reply.await() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        // Quiet at once; Answer and Decline wait for Link's answer.
        assertFalse(r.call!!.ringing)
        assertTrue(r.call!!.sendingToAssistant)
        r.manager.answer()
        r.manager.decline()
        runCurrent()
        assertEquals(listOf("assistant"), r.backend.log.filter { it == "assistant" || it == "answer" || it == "decline" })
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        assertEquals(CallRules.SENT_TO_ASSISTANT, r.call!!.end)
        reply.complete(assistantResponse())
        runCurrent()
        assertEquals(CallRules.SENT_TO_ASSISTANT, r.call!!.end)
    }

    @Test
    fun whenTheAssistantCantTakeTheCallItIsDeclined() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.backend.assistantResult = { throw ApiException(503, "assistant_unavailable") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallRules.ASSISTANT_DECLINED, r.call!!.end)
        assertEquals(listOf("assistant", "decline"), r.backend.log.filter { it == "assistant" || it == "decline" })
        assertEquals("disconnect ${TelecomPort.REJECTED}", r.telecom.log.last())
        assertTrue(r.host.missed.isEmpty())
    }

    @Test
    fun anUnreachableLinkDeclinesInstead() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallRules.ASSISTANT_DECLINED, r.call!!.end)
        assertTrue("decline" in r.backend.log)
    }

    @Test
    fun aRingAnotherPhoneTookWhileSendingSaysSo() = runTest {
        val r = Rig(this)
        r.assistant = true
        r.backend.assistantResult = { throw ApiException(409, "call_answered_elsewhere") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        assertEquals(CallRules.ANSWERED_ELSEWHERE, r.call!!.end)
        assertFalse("decline" in r.backend.log)
    }

    @Test
    fun theLiveViewLoadsTheCallAndWhatWasSaidAndUpsertsEvents() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        r.manager.watchLive(liveId)
        runCurrent()
        val live = r.manager.live.value!!
        assertEquals(LiveStage.ASSISTANT, live.stage)
        assertEquals("+31612345678", live.number)
        assertEquals(listOf(0, 1), live.segments.map { it.index })
        assertFalse(live.segments[1].final)
        assertEquals(listOf(liveId), r.listener.liveShown)
        assertTrue(r.manager.liveShows(liveId))

        // An event: segment 1 grows and ends, segment 2 starts.
        r.backend.events.send(LinkEvent.LiveTranscript(liveEvent()))
        runCurrent()
        val after = r.manager.live.value!!.segments
        assertEquals(listOf(0, 1, 2), after.map { it.index })
        assertTrue(after[1].final)
        assertTrue(after[1].text.endsWith("het is dringend."))
        assertEquals(1, r.backend.log.count { it == "live $liveId" })

        // Another call's segments are not kept.
        r.backend.events.send(LinkEvent.LiveTranscript(LiveTranscriptEvent(callId, listOf(LiveSegment(3, "remote", 1, "x", false)))))
        runCurrent()
        assertEquals(3, r.manager.live.value!!.segments.size)
    }

    @Test
    fun aGapOrAHelloReadsTheLiveTranscriptAgain() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        r.manager.watchLive(liveId)
        runCurrent()
        assertEquals(1, r.backend.log.count { it == "live $liveId" })
        // Segment 5 without 2 to 4: an event was missed.
        r.backend.events.send(LinkEvent.LiveTranscript(LiveTranscriptEvent(liveId, listOf(LiveSegment(5, "assistant", 20_000, "Tot ziens.", true)))))
        runCurrent()
        assertEquals(2, r.backend.log.count { it == "live $liveId" })
        // After a reconnect: the hello lists the call, what was said is read again.
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T20:59:00Z", listOf(liveCall(3, "assistant", "assistant")))))
        runCurrent()
        assertEquals(3, r.backend.log.count { it == "live $liveId" })
    }

    @Test
    fun theLiveViewFollowsTheCallWhenItLeavesTheAssistant() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        r.manager.watchLive(liveId)
        runCurrent()
        r.backend.events.send(LinkEvent.Call(liveCall(4, "screening", "ringing").copy(assistant = CallAssistant("2026-12-10T20:58:25Z", AssistantScreening("Jan de Vries", "Over de offerte")))))
        runCurrent()
        assertEquals(LiveStage.SCREENING, r.manager.live.value!!.stage)
        assertEquals("Over de offerte", r.manager.live.value!!.screenedReason)
        r.backend.events.send(LinkEvent.Call(liveCall(5, "connected", "answered_elsewhere")))
        runCurrent()
        assertEquals(LiveStage.ELSEWHERE, r.manager.live.value!!.stage)
        assertEquals(listOf(liveId), r.listener.over)
        // An older version never moves it back.
        r.backend.events.send(LinkEvent.Call(liveCall(4, "assistant", "assistant")))
        runCurrent()
        assertEquals(LiveStage.ELSEWHERE, r.manager.live.value!!.stage)
        r.manager.stopWatchingLive(liveId)
        runCurrent()
        assertNull(r.manager.live.value)
        assertFalse(r.manager.liveShows(liveId))
    }

    @Test
    fun theLiveViewOfACallThatIsGoneSaysItEnded() = runTest {
        val r = Rig(this)
        r.backend.callView = { throw ApiException(404, "call_not_found") }
        r.manager.watchLive(liveId)
        runCurrent()
        assertEquals(LiveStage.ENDED, r.manager.live.value!!.stage)
        assertFalse(r.manager.live.value!!.canPickUp)
    }

    @Test
    fun pickingUpJoinsExactlyAsAfterAnswering() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        r.backend.pickupResult = { pickupResponse() }
        r.manager.watchLive(liveId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        assertTrue("pickup" in r.backend.log)
        assertEquals(liveId, r.call!!.callId)
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertEquals(listOf("incoming", "answered"), r.telecom.log)
        assertEquals(listOf(TelecomCaller("06 1234 5678", "+31612345678")), r.telecom.callers)
        assertTrue(r.host.mic)
        assertEquals(listOf("join attach7e6d5c4b3a2918070f1e2d3c4b5a6978 $liveId"), r.sip.log)
        assertEquals(LiveStage.HERE, r.manager.live.value!!.stage)
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
    }

    @Test
    fun aPickupThatDoesntConnectSaysTheAssistantHasTheCallAgain() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        r.backend.liveResult = { liveTranscript() }
        r.backend.pickupResult = { pickupResponse() }
        r.manager.watchLive(liveId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        r.backend.events.send(LinkEvent.Call(liveCall(5, "assistant", "assistant")))
        runCurrent()
        assertEquals(CallRules.BACK_TO_ASSISTANT, r.call!!.end)
        assertFalse("hangup $liveId" in r.backend.log)
        assertEquals(LiveStage.ASSISTANT, r.manager.live.value!!.stage)
    }

    @Test
    fun aRefusedPickupSaysWhy() = runTest {
        val cases = listOf(
            ApiException(409, "call_answered_elsewhere") to "Another phone took the call.",
            ApiException(409, "invalid_call_state") to "The call can't be picked up right now.",
            ApiException(409, "call_ended") to "The call has ended.",
        )
        for ((error, notice) in cases) {
            val r = Rig(this)
            r.backend.callView = { liveCall(3, "assistant", "assistant") }
            r.backend.liveResult = { liveTranscript() }
            r.backend.pickupResult = { throw error }
            r.manager.watchLive(liveId)
            runCurrent()
            r.manager.pickUp()
            runCurrent()
            val live = r.manager.live.value!!
            assertEquals(notice, live.notice)
            assertFalse(live.pickingUp)
            assertNull(r.call)
            assertTrue(r.sip.log.isEmpty())
            r.manager.stopWatchingLive(liveId)
            runCurrent()
        }
    }

    @Test
    fun noPickUpWhileThisPhoneHasACall() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("06 1234 5678")
        runCurrent()
        r.backend.callView = { id -> if (id == liveId) liveCall(3, "assistant", "assistant") else throw IOException("offline") }
        r.backend.liveResult = { liveTranscript() }
        r.manager.watchLive(liveId)
        runCurrent()
        r.manager.pickUp()
        runCurrent()
        assertFalse("pickup" in r.backend.log)
        assertEquals("Another call is using the line.", r.manager.live.value!!.notice)
    }

    // ---- transcribe one call (contract 4.14) ----

    @Test
    fun theTranscribeSwitchFollowsLinkAndChangesOneCall() = runTest {
        val r = Rig(this)
        r.backend.transcribeResult = { _, on -> TranscribeResponse(view(3, "ringing", "ringing").copy(transcribe = on)) }
        r.manager.onPush(incomingPush())
        runCurrent()
        assertNull("an older Link's view has no switch", r.call!!.transcribe)
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        assertEquals(false, r.call!!.transcribe)
        assertFalse(r.call!!.transcribeLocked)
        r.manager.setTranscribe(true)
        runCurrent()
        assertTrue("transcribe true" in r.backend.log)
        assertEquals(true, r.call!!.transcribe)
        // Another phone turns it off: both phones show it.
        r.backend.events.send(LinkEvent.Call(view(4, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        assertEquals(false, r.call!!.transcribe)
    }

    @Test
    fun aConnectedCallWithTranscribeOnShowsItLocked() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        r.manager.answer()
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals(true, r.call!!.transcribe)
        assertTrue(r.call!!.transcribeLocked)
        r.manager.setTranscribe(false)
        runCurrent()
        assertFalse(r.backend.log.any { it.startsWith("transcribe") })
    }

    @Test
    fun transcribeLockedKeepsItOnAndAFailureGoesBack() = runTest {
        val r = Rig(this)
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        r.backend.transcribeResult = { _, _ -> throw ApiException(409, "transcribe_locked") }
        r.manager.setTranscribe(false)
        runCurrent()
        assertEquals(true, r.call!!.transcribe)
        assertTrue(r.call!!.transcribeLocked)

        val s = Rig(this)
        s.manager.onPush(incomingPush())
        runCurrent()
        s.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        s.manager.setTranscribe(true)
        runCurrent()
        // Offline: the switch shows what Link said.
        assertEquals(false, s.call!!.transcribe)
    }

    @Test
    fun a404OrNoTranscriptsHidesTheSwitch() = runTest {
        val r = Rig(this)
        r.backend.transcribeResult = { _, _ -> throw ApiException(404, "not_found") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        r.manager.setTranscribe(true)
        runCurrent()
        assertNull(r.call!!.transcribe)
        r.backend.events.send(LinkEvent.Call(view(3, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        assertNull(r.call!!.transcribe)

        val s = Rig(this)
        s.transcripts = false
        s.manager.onPush(incomingPush())
        runCurrent()
        s.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        assertNull(s.call!!.transcribe)
    }

    @Test
    fun theDialersChoiceIsSentAfterPlacingOnlyWhenItDiffers() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.backend.transcribeResult = { _, on -> TranscribeResponse(placed().call.copy(version = 2, transcribe = on)) }
        assertNull(r.manager.place("06 1234 5678", transcribe = false))
        runCurrent()
        assertEquals(listOf("place 06 1234 5678", "transcribe false"), r.backend.log.filter { it.startsWith("place") || it.startsWith("transcribe") })
        assertEquals(false, r.call!!.transcribe)

        val s = Rig(this)
        s.backend.placeResult = { placed() }
        assertNull(s.manager.place("06 1234 5678", transcribe = true))
        runCurrent()
        assertFalse(s.backend.log.any { it.startsWith("transcribe") })
        assertEquals(true, s.call!!.transcribe)
    }

    // ---- review fixes: the choice before the call connects, stale hand-offs, older servers ----

    @Test
    fun answerWaitsForTheTranscribeChangeSoTheCallCantConnectFirst() = runTest {
        val r = Rig(this)
        val put = CompletableDeferred<TranscribeResponse>()
        r.backend.transcribeResult = { _, _ -> put.await() }
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        // Off on the ring screen, and Answer at once: the answer waits until Link has the choice.
        r.manager.setTranscribe(false)
        r.manager.answer()
        runCurrent()
        assertEquals(listOf("transcribe false"), r.backend.log.filter { it.startsWith("transcribe") || it == "answer" })
        assertTrue(r.sip.log.isEmpty())
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        put.complete(TranscribeResponse(view(2, "ringing", "ringing").copy(transcribe = false)))
        runCurrent()
        assertEquals(listOf("transcribe false", "answer"), r.backend.log.filter { it.startsWith("transcribe") || it == "answer" })
        assertEquals(listOf("join attach0f1e2d3c4b5a69788796a5b4c3d2e1f0 $callId"), r.sip.log)
        assertEquals(false, r.call!!.transcribe)
    }

    @Test
    fun theDialersChoiceReachesLinkBeforeTheJoin() = runTest {
        val r = Rig(this)
        val put = CompletableDeferred<TranscribeResponse>()
        r.backend.placeResult = { placed() }
        r.backend.transcribeResult = { _, _ -> put.await() }
        assertNull(r.manager.place("06 1234 5678", transcribe = false))
        runCurrent()
        assertTrue("transcribe false" in r.backend.log)
        assertTrue("no join while Link may still record the call", r.sip.log.isEmpty())
        put.complete(TranscribeResponse(placed().call.copy(version = 2, transcribe = false)))
        runCurrent()
        assertEquals(listOf("join attacha1b2c3d4e5f60718293a4b5c6d7e8f90 $outId"), r.sip.log)
        assertEquals(false, r.call!!.transcribe)
    }

    @Test
    fun aHangupWhileTheDialersChoiceIsOutNeverJoins() = runTest {
        val r = Rig(this)
        val put = CompletableDeferred<TranscribeResponse>()
        r.backend.placeResult = { placed() }
        r.backend.transcribeResult = { _, _ -> put.await() }
        r.manager.place("06 1234 5678", transcribe = false)
        runCurrent()
        r.manager.hangup()
        runCurrent()
        put.complete(TranscribeResponse(placed().call.copy(version = 2, transcribe = false)))
        runCurrent()
        assertTrue(r.sip.log.none { it.startsWith("join") })
        assertTrue("hangup $outId" in r.backend.log)
    }

    @Test
    fun aConnectedRecordedCallNeverShowsOffWhileATurnOffIsOut() = runTest {
        val r = Rig(this)
        val put = CompletableDeferred<TranscribeResponse>()
        r.backend.answerResult = { answerResponse() }
        r.backend.transcribeResult = { _, _ -> put.await() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        // Answering (Link has it on); turned off in the call, and the join is faster than the PUT.
        r.manager.setTranscribe(false)
        runCurrent()
        r.sip.state(SipLegState.CONNECTED)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals("Link records it: the switch shows on", true, r.call!!.transcribe)
        assertTrue(r.call!!.transcribeLocked)
        put.completeExceptionally(ApiException(409, "transcribe_locked"))
        runCurrent()
        assertEquals(true, r.call!!.transcribe)
        assertTrue(r.call!!.transcribeLocked)
    }

    @Test
    fun aLateAssistantAnswerDoesntEndTheScreenedRing() = runTest {
        val r = Rig(this)
        r.assistant = true
        val reply = CompletableDeferred<AssistantResponse>()
        r.backend.assistantResult = { reply.await() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        // The assistant had answered on its own and puts the caller through before Link answers this phone.
        r.manager.onPush(screenedPush(base + 1_000))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        reply.complete(AssistantResponse(assistantView(4, "screening", "ringing")))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertTrue(r.call!!.screened)
        // The screened ring rings and can be answered: its own Telecom call stays (only the first
        // ring's closed, when the screened ring started).
        assertTrue(r.call!!.ringing)
        assertFalse(r.call!!.sendingToAssistant)
        assertEquals(listOf("incoming", "disconnect ${TelecomPort.ANSWERED_ELSEWHERE}", "incoming"), r.telecom.log)
        assertTrue(r.telecom.isOpen(r.telecom.callbacks!!))
    }

    @Test
    fun aLateAssistantFailureNeverDeclinesTheScreenedRing() = runTest {
        val r = Rig(this)
        r.assistant = true
        val reply = CompletableDeferred<AssistantResponse>()
        r.backend.assistantResult = { reply.await() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.sendToAssistant()
        runCurrent()
        // The first ring ends (the assistant has it), then the put-through rings anew.
        r.manager.onPush(endedPush("assistant"))
        runCurrent()
        assertEquals(CallRules.SENT_TO_ASSISTANT, r.call!!.end)
        r.manager.onPush(screenedPush(base + 2_000))
        runCurrent()
        assertTrue(r.call!!.screened)
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        // The first POST /assistant fails late: nothing happens to the screened ring.
        reply.completeExceptionally(IOException("timeout"))
        runCurrent()
        assertEquals(CallPhase.RINGING, r.call!!.phase)
        assertFalse("decline" in r.backend.log)

        val s = Rig(this)
        s.assistant = true
        val ok = CompletableDeferred<AssistantResponse>()
        s.backend.assistantResult = { ok.await() }
        s.manager.onPush(incomingPush())
        runCurrent()
        s.manager.sendToAssistant()
        runCurrent()
        s.manager.onPush(endedPush("assistant"))
        runCurrent()
        s.manager.onPush(screenedPush(base + 2_000))
        runCurrent()
        // Its late success doesn't end the new ring either.
        ok.complete(assistantResponse())
        runCurrent()
        assertEquals(CallPhase.RINGING, s.call!!.phase)
        assertTrue(s.call!!.screened)
    }

    @Test
    fun anOlderLinkOffersNoPickUp() = runTest {
        val r = Rig(this)
        // An older Link: its views carry no transcribe, and the live transcript is 404.
        r.backend.callView = { liveCall(3, "assistant", "assistant", transcribe = null) }
        r.backend.liveResult = { throw ApiException(404, "not_found") }
        r.manager.watchLive(liveId)
        runCurrent()
        val live = r.manager.live.value!!
        assertEquals(LiveStage.ASSISTANT, live.stage)
        assertTrue(live.noLiveTranscript)
        assertFalse(live.canPickUp)
        r.manager.pickUp()
        runCurrent()
        assertFalse("pickup" in r.backend.log)
    }

    @Test
    fun aGapWhileTheLiveTranscriptIsReadReadsItOnceMore() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        val first = CompletableDeferred<LiveTranscript>()
        val all = LiveTranscript(liveId, (0..5).map { LiveSegment(it, if (it % 2 == 0) "assistant" else "remote", it * 1_000L, "line $it", true) })
        var reads = 0
        r.backend.liveResult = { reads++; if (reads == 1) first.await() else all }
        r.manager.watchLive(liveId)
        runCurrent()
        // While the first read is out, segment 5 arrives without 2 to 4.
        r.backend.events.send(LinkEvent.LiveTranscript(LiveTranscriptEvent(liveId, listOf(all.segments[5]))))
        runCurrent()
        // The first read was made before 2 to 5 were said.
        first.complete(LiveTranscript(liveId, all.segments.take(2)))
        runCurrent()
        assertEquals(listOf(0, 1, 2, 3, 4, 5), r.manager.live.value!!.segments.map { it.index })
        assertEquals(2, reads)
    }

    @Test
    fun aHelloWhileTheLiveTranscriptIsReadReadsItOnceMore() = runTest {
        val r = Rig(this)
        r.backend.callView = { liveCall(3, "assistant", "assistant") }
        val first = CompletableDeferred<LiveTranscript>()
        val all = LiveTranscript(liveId, (0..3).map { LiveSegment(it, "remote", it * 1_000L, "line $it", true) })
        var reads = 0
        r.backend.liveResult = { reads++; if (reads == 1) first.await() else all }
        r.manager.watchLive(liveId)
        runCurrent()
        // The stream reconnects while the first read is out: what was said meanwhile isn't in that read.
        r.backend.events.send(LinkEvent.Hello(HelloEvent("dev", "2026-12-10T20:59:00Z", listOf(liveCall(3, "assistant", "assistant")))))
        runCurrent()
        first.complete(LiveTranscript(liveId, all.segments.take(2)))
        runCurrent()
        assertEquals(listOf(0, 1, 2, 3), r.manager.live.value!!.segments.map { it.index })
        assertEquals(2, reads)
    }

    @Test
    fun aRefusedTranscribeChangeShowsWhatLinkHasAndSaysSo() = runTest {
        val r = Rig(this)
        r.backend.transcribeResult = { _, _ -> throw ApiException(500, "internal") }
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        r.manager.setTranscribe(false)
        runCurrent()
        // Never “off” while Link records it: Link's value, and the line under the switch says so.
        assertEquals(true, r.call!!.transcribe)
        assertTrue(r.call!!.transcribeFailed)
        assertEquals("Couldn't turn it off: Link records this call", TranscriptRules.callNotChanged(r.call!!.transcribe!!))
        // Answering goes on (with what Link has).
        r.manager.answer()
        runCurrent()
        assertTrue("answer" in r.backend.log)
        assertEquals(true, r.call!!.transcribe)
        // Another phone turns it off: the switch follows, and the refusal's words go.
        r.backend.events.send(LinkEvent.Call(view(3, "answering", "answered").copy(transcribe = false)))
        runCurrent()
        assertEquals(false, r.call!!.transcribe)
        assertFalse(r.call!!.transcribeFailed)

        // Out of reach while placing: the join goes on, the switch shows Link's value and says so.
        val s = Rig(this)
        s.backend.placeResult = { placed() }
        s.backend.transcribeResult = { _, _ -> throw IOException("offline") }
        s.manager.place("06 1234 5678", transcribe = false)
        runCurrent()
        assertEquals(1, s.sip.log.count { it.startsWith("join") })
        assertEquals(true, s.call!!.transcribe)
        assertTrue(s.call!!.transcribeFailed)
        // Tried again and taken: the words go.
        s.backend.transcribeResult = { _, on -> TranscribeResponse(placed().call.copy(version = 2, transcribe = on)) }
        s.manager.setTranscribe(false)
        runCurrent()
        assertEquals(false, s.call!!.transcribe)
        assertFalse(s.call!!.transcribeFailed)
    }

    @Test
    fun aTurnOffLinkRefusesOnceConnectedSaysItRecords() = runTest {
        val r = Rig(this)
        r.backend.transcribeResult = { _, _ -> throw ApiException(409, "transcribe_locked") }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        r.manager.setTranscribe(false)
        runCurrent()
        assertEquals(true, r.call!!.transcribe)
        assertTrue(r.call!!.transcribeLocked)
        assertTrue(r.call!!.transcribeFailed)
    }

    @Test
    fun aTranscribeChangeThatHangsHoldsTheJoinOnlySoLong() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.backend.transcribeResult = { _, _ -> awaitCancellation() }
        r.manager.place("06 1234 5678", transcribe = false)
        runCurrent()
        advanceTimeBy(CallManager.TRANSCRIBE_WAIT_MS - 1)
        runCurrent()
        assertTrue(r.sip.log.isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, r.sip.log.count { it.startsWith("join") })

        val s = Rig(this)
        s.backend.transcribeResult = { _, _ -> awaitCancellation() }
        s.backend.answerResult = { answerResponse() }
        s.manager.onPush(incomingPush())
        runCurrent()
        s.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        s.manager.setTranscribe(false)
        s.manager.answer()
        runCurrent()
        assertFalse("answer" in s.backend.log)
        advanceTimeBy(CallManager.TRANSCRIBE_WAIT_MS + 1)
        runCurrent()
        assertTrue("answer" in s.backend.log)
    }

    @Test
    fun aRingStoppedWhileTheTranscribeChangeIsOutIsntAnswered() = runTest {
        val r = Rig(this)
        val put = CompletableDeferred<TranscribeResponse>()
        r.backend.transcribeResult = { _, _ -> put.await() }
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        r.manager.setTranscribe(false)
        r.manager.answer()
        runCurrent()
        // The caller hangs up meanwhile.
        r.backend.events.send(LinkEvent.Call(view(2, "ended", "cleared", reason = "caller_cancelled").copy(transcribe = true)))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        put.completeExceptionally(ApiException(409, "call_ended"))
        runCurrent()
        assertFalse("answer" in r.backend.log)
        assertTrue(r.sip.log.isEmpty())
    }

    @Test
    fun theHandOffRoutesAreLearnedFromViewsSettingsAnd404s() = runTest {
        val r = Rig(this)
        assertNull(r.manager.handoff.value)
        // A newer Link's view always carries transcribe; an older one's never.
        r.manager.onPush(incomingPush())
        runCurrent()
        r.backend.events.send(LinkEvent.Call(view(1, "ringing", "ringing").copy(transcribe = true)))
        runCurrent()
        assertEquals(true, r.manager.handoff.value)
        r.backend.events.send(LinkEvent.Call(view(2, "ringing", "ringing")))
        runCurrent()
        assertEquals(false, r.manager.handoff.value)
        r.manager.handoffKnown(true)
        runCurrent()
        assertEquals(true, r.manager.handoff.value)

        // Signed out: not known for the next account's Link.
        r.manager.onSignedOut()
        runCurrent()
        assertNull(r.manager.handoff.value)
    }

    @Test
    fun aPickupThat404sHidesPickUpUntilAViewSaysOtherwise() = runTest {
        val r = Rig(this)
        r.backend.callView = { throw IOException("offline") }
        r.backend.liveResult = { throw IOException("offline") }
        r.backend.pickupResult = { throw ApiException(404, "not_found") }
        r.manager.setForeground(true)
        runCurrent()
        // Home's bar knows the call; the live view can't read it, so no view vouches for it.
        r.backend.events.send(LinkEvent.Call(assistantView(3, "assistant", "assistant").copy(transcribe = false)))
        runCurrent()
        r.manager.watchLive(callId)
        runCurrent()
        assertTrue(r.manager.live.value!!.canPickUp)
        // Pick up answers 404: an older Link. No Pick up from now on, and the keypad's chip goes too.
        r.manager.pickUp()
        runCurrent()
        assertFalse(r.manager.live.value!!.pickUpOffered)
        assertFalse(r.manager.live.value!!.canPickUp)
        assertEquals(false, r.manager.handoff.value)
        // A view with transcribe (Link was updated meanwhile): Pick up again.
        r.backend.events.send(LinkEvent.Call(assistantView(4, "assistant", "assistant").copy(transcribe = false)))
        runCurrent()
        assertTrue(r.manager.live.value!!.canPickUp)
        assertEquals(true, r.manager.handoff.value)
    }

    @Test
    fun aRememberedOlderLinkStartsTheLiveViewWithoutPickUp() = runTest {
        val r = Rig(this, handoff = false)
        r.backend.callView = { throw IOException("offline") }
        r.backend.liveResult = { throw IOException("offline") }
        r.manager.watchLive(liveId)
        runCurrent()
        assertFalse(r.manager.live.value!!.pickUpOffered)
        assertFalse(r.manager.live.value!!.canPickUp)
        // A 404 from Pick up for a call whose view carries transcribe: the call is gone, not Link old.
        val s = Rig(this, handoff = true)
        s.backend.callView = { liveCall(3, "assistant", "assistant") }
        s.backend.liveResult = { liveTranscript() }
        s.backend.pickupResult = { throw ApiException(404, "not_found") }
        s.manager.watchLive(liveId)
        runCurrent()
        s.manager.pickUp()
        runCurrent()
        assertEquals(true, s.manager.handoff.value)
        assertTrue(s.manager.live.value!!.pickUpOffered)
    }

    private fun TestScope.advanceUntilIdleBounded() {
        // The event stream never goes idle by design; step time in bounded chunks instead.
        repeat(20) { advanceTimeBy(500); runCurrent() }
    }
    // ---- call quality: the Pixel's audio and the leg's report ----

    private fun audioPending(): CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_audio_pending.json"))

    @Test
    fun joinAlreadyAnnouncesTheWaitWhenSipBeatsTheConnectedEvent() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse().let { it.copy(call = it.call.copy(audioPending = true)) } }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        runCurrent()
        assertTrue(r.call!!.awaitingAudio)
        assertEquals(CallPhase.ANSWERING, r.host.shown.last().shownPhase)
        r.backend.events.send(LinkEvent.Call(audioPending().copy(audioPending = null)))
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.shownPhase)
    }

    @Test
    fun anAnsweredCallSaysConnectingUntilThePixelsAudioComesThoughSipConnected() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        // Link says connected, waiting for the Pixel's audio, before this phone's leg is up.
        r.backend.events.send(LinkEvent.Call(audioPending()))
        runCurrent()
        assertEquals(CallPhase.ANSWERING, r.call!!.phase)
        assertTrue(r.call!!.audioPending)

        // The leg connects (streams running): the call is connected for Telecom, the controls and
        // the timer's start, and the screens still say connecting.
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        runCurrent()
        val connectedAt = base + testScheduler.currentTime
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertEquals(connectedAt, r.call!!.connectedAtMs)
        assertTrue(r.call!!.awaitingAudio)
        assertEquals(CallPhase.ANSWERING, r.call!!.shownPhase)
        assertEquals("active", r.telecom.log.last())
        assertTrue(r.host.shown.last().awaitingAudio)
        // Mute, the keypad and the volume keys work meanwhile.
        r.manager.setMuted(true)
        r.manager.sendDtmf('1')
        runCurrent()
        assertTrue(r.call!!.muted)
        assertEquals("1", r.call!!.dtmf)
        assertNotNull(r.manager.activeAudio)

        // The audio is there: a newer view without the field.
        advanceTimeBy(1_400)
        r.backend.events.send(LinkEvent.Call(audioPending().copy(version = 4, audioPending = null)))
        runCurrent()
        assertFalse(r.call!!.audioPending)
        assertEquals(CallPhase.CONNECTED, r.call!!.shownPhase)
        assertFalse(r.host.shown.last().awaitingAudio)
        // The timer runs from the leg's connect, as before.
        assertEquals(connectedAt, r.call!!.connectedAtMs)

        // An older view, from a poll or a hello, never brings the wait back.
        r.backend.events.send(LinkEvent.Call(audioPending()))
        runCurrent()
        assertFalse(r.call!!.audioPending)
        // An explicit false is no wait either.
        r.backend.events.send(LinkEvent.Call(audioPending().copy(version = 5, audioPending = false)))
        runCurrent()
        assertFalse(r.call!!.awaitingAudio)
    }

    @Test
    fun aPlacedCallSaysCallingUntilThePixelsAudioComesAndStillEndsAsAlways() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        val outputs = listOf(AudioRoute("e", RouteType.EARPIECE, "Phone"), AudioRoute("s", RouteType.SPEAKER, "Speaker"))
        r.sip.flow.value = r.sip.flow.value!!.copy(state = SipLegState.CONNECTED, codec = "opus", routes = outputs, route = outputs[0])
        runCurrent()
        // Without a wait the call shows connected at once.
        assertEquals(CallPhase.CONNECTED, r.call!!.shownPhase)
        val pending = view(3, "connected", "originator", id = outId, direction = "outbound", number = "+31612345678").copy(audioPending = true)
        r.backend.events.send(LinkEvent.Call(pending))
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        assertTrue(r.call!!.awaitingAudio)
        assertEquals(CallPhase.CALLING, r.call!!.shownPhase)
        r.manager.selectRoute("s")
        runCurrent()
        assertEquals("route s", r.sip.log.last())

        // The other side hangs up before the audio came: the end is as always, with the duration.
        advanceTimeBy(5_000)
        r.backend.events.send(LinkEvent.Call(view(4, "ended", "originator", reason = "completed", id = outId, direction = "outbound")))
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals(CallPhase.ENDED, r.call!!.shownPhase)
        assertEquals("Call ended", r.call!!.end!!.title)
        assertEquals("00:05", r.call!!.end!!.detail)
        assertEquals("hangup", r.sip.log.last())
    }

    @Test
    fun aLegThatFailsWhileWaitingForTheAudioEndsAsAlways() = runTest {
        val r = Rig(this)
        r.backend.answerResult = { answerResponse() }
        r.manager.onPush(incomingPush())
        runCurrent()
        r.manager.answer()
        runCurrent()
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        r.backend.events.send(LinkEvent.Call(audioPending()))
        runCurrent()
        assertTrue(r.call!!.awaitingAudio)
        r.backend.callView = { view(5, "ended", "answered", reason = "completed") }
        r.sip.state(SipLegState.FAILED)
        runCurrent()
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        assertEquals("Call ended", r.call!!.end!!.title)
        assertEquals("disconnect ${TelecomPort.REMOTE}", r.telecom.log.last())
    }

    private val legQuality = CallQualityReport("opus", "network", 3, 1, 25, 18, 100, 42, 5, 2, 1, 1)

    @Test
    fun aConnectedLegsQualityGoesToLinkOnceAndNothingWaitsForIt() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        runCurrent()
        // Link takes its time: the call ends meanwhile, and the next one is placed and connects.
        val held = CompletableDeferred<Unit>()
        r.backend.qualityResult = { held.await() }
        r.backend.callView = { view(5, "ended", "originator", reason = "completed", id = outId, direction = "outbound") }
        r.manager.hangup()
        r.sip.reportFlow.emit(LegReport(outId, legQuality))
        runCurrent()
        assertEquals(listOf(outId to legQuality), r.backend.qualities)
        assertEquals(CallPhase.ENDED, r.call!!.phase)
        advanceTimeBy(CallManager.END_SHOWN_MS + 1)
        assertNull(r.call)
        r.manager.place("0612345678")
        runCurrent()
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        runCurrent()
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)
        // Never retried, even when it never answers: dropped after its time.
        advanceTimeBy(CallManager.QUALITY_TIMEOUT_MS + 1)
        assertEquals(1, r.backend.qualities.size)
        assertFalse(held.isCompleted)
    }

    @Test
    fun aRefusedOrLostQualityReportIsDroppedAndChangesNothing() = runTest {
        val r = Rig(this)
        r.backend.placeResult = { placed() }
        r.manager.place("0612345678")
        runCurrent()
        r.sip.state(SipLegState.CONNECTED, codec = "opus")
        runCurrent()
        val before = r.call
        // Out of reach, refused, an older server, even a 401: no retry, no sign-out, the call goes on.
        for (failure in listOf(IOException("offline"), ApiException(422, "invalid_request"), ApiException(404, "not_found"), ApiException(401, "unauthorized"))) {
            r.backend.qualityResult = { throw failure }
            r.sip.reportFlow.emit(LegReport(outId, legQuality))
            runCurrent()
        }
        advanceTimeBy(60_000)
        assertEquals(4, r.backend.qualities.size)
        assertEquals(0, r.listener.unauthorized)
        assertEquals(before!!.copy(serverReachable = r.call!!.serverReachable), r.call)
        assertEquals(CallPhase.CONNECTED, r.call!!.phase)

        // Signed out: nothing is sent.
        r.enrolled = false
        r.sip.reportFlow.emit(LegReport(outId, legQuality))
        runCurrent()
        assertEquals(4, r.backend.qualities.size)
    }
}
