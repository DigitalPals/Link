import XCTest
@testable import LinkKit

/// Calls as the hand-off to the assistant shapes them (contract 4.14 and 4.16): views of a call
/// the assistant has, and what Link answers.
/// Lets spawned work run without waiting for work a test holds (`settle` would).
@MainActor func yields() async {
    for _ in 0..<200 { await Task.yield() }
}

enum HandoffViews {
    static func ringing(_ version: Int64, transcribe: Bool?) -> CallView {
        var v = Views.inbound(version)
        v.transcribe = transcribe
        return v
    }

    static func withAssistant(_ version: Int64, id: String = Views.id, transcribe: Bool? = false) -> CallView {
        var v = Views.inbound(version, state: "assistant", device: "assistant", id: id)
        v.ringExpiresAt = nil
        v.assistant = CallAssistant(answeredAt: Views.created)
        v.transcribe = transcribe
        return v
    }

    static func pickedUp(_ version: Int64, device: String = "answered", transcribe: Bool? = false) -> CallView {
        var v = withAssistant(version, transcribe: transcribe)
        v.state = "answering"
        v.device = device
        return v
    }

    static let pickupJoin = JoinInstructions(extension: "attach7e6d5c4b3a2918070f1e2d3c4b5a6978", expiresAt: "2026-12-10T21:04:21Z")

    static func pickup(_ version: Int64 = 4) -> AnswerResponse {
        AnswerResponse(call: pickedUp(version), join: pickupJoin)
    }

    static func screening(_ version: Int64, name: String? = "Jan de Vries", reason: String? = "Offerte") -> CallView {
        var v = Views.inbound(version, state: "screening")
        v.assistant = CallAssistant(answeredAt: Views.created, screening: AssistantScreening(callerName: name, reason: reason))
        return v
    }

    @MainActor static func screenedPush(_ r: EngineRig) {
        r.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(20), sentAt: r.clock.now, screened: true))) {
            r.completions += 1
        }
    }
}

/// Decline sends the ring to the assistant (contract 4.16, iPhone: Settings › Assistant).
@MainActor
final class DeclineToAssistantTests: XCTestCase {
    private func sending(name: String? = nil) -> (EngineRig, NameAsks) {
        let r = EngineRig()
        let asks = NameAsks()
        r.engine.declineSendsToAssistant = { true }
        r.engine.givenNameFor = { number in
            asks.numbers.append(number)
            return name
        }
        return (r, asks)
    }

    final class NameAsks { var numbers: [String] = [] }

    func testDeclineSendsTheRingToTheAssistantWithTheFirstName() async throws {
        let (r, asks) = sending(name: "  Jan ")
        let answer = try LinkJSON.decode(AssistantResponse.self, from: try Repo.fixture("assistant_response.json"))
        r.backend.onAssistant = { _, _ in answer }
        await r.ringing()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallEnd(ReceptionistRules.sent, ReceptionistRules.answeredLine))
        XCTAssertEqual(asks.numbers, ["+31201234567"])
        XCTAssertEqual(r.backend.names, ["Jan"], "trimmed")
        XCTAssertEqual(r.backend.count("decline"), 0)
        XCTAssertTrue(r.system.ended.isEmpty, "CallKit ended it itself, at once")
        XCTAssertEqual(r.listener.seen.last?.views.map(\.device), ["assistant"], "the model hears of it")
        XCTAssertFalse(r.logs.all.joined().contains("Jan"), "never the name")
        XCTAssertTrue(r.logs.all.contains("sent call=\(Views.id) to the assistant name=true"))
        await r.advance(CallEngine.endShown)
        XCTAssertNil(r.engine.call)
    }

    func testNoFirstNameForANumberThatIsntAContact() async {
        let (r, _) = sending(name: nil)
        r.backend.onAssistant = { id, _ in AssistantResponse(call: HandoffViews.withAssistant(2, id: id)) }
        await r.ringing()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.backend.names, [nil])
        XCTAssertEqual(r.backend.count("decline"), 0)
    }

    /// No assistant (`503 assistant_unavailable`), another refusal or no answer: declined.
    func testARefusalDeclinesAsBefore() async {
        for failure: Error in [
            APIError(httpStatus: 503, code: "assistant_unavailable"), APIError(httpStatus: 409, code: "invalid_call_state"),
            TransportError.unreachable("down"),
        ] {
            let (r, _) = sending(name: "Jan")
            r.backend.onAssistant = { _, _ in throw failure }
            await r.ringing()
            r.engine.end()
            await r.settle()
            XCTAssertEqual(r.backend.log.filter { $0 == "assistant" || $0 == "decline" }, ["assistant", "decline"], "\(failure)")
            XCTAssertEqual(r.engine.call?.end?.title, "Declined", "the ended screen says so")
            XCTAssertTrue(r.system.ended.isEmpty)
        }
    }

    func testWithTheSettingOffDeclineDeclines() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { false }
        await r.ringing()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Declined")
        XCTAssertEqual(r.backend.count("decline"), 1)
        XCTAssertEqual(r.backend.count("assistant"), 0)
    }

    /// The assistant already had the call before it put it through: Decline on the screened
    /// ring is a decline.
    func testTheScreenedRingsDeclineStaysADecline() async {
        let (r, _) = sending(name: "Jan")
        HandoffViews.screenedPush(r)
        await r.settle()
        await r.emit(HandoffViews.screening(3))
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Declined")
        XCTAssertEqual(r.backend.count("decline"), 1)
        XCTAssertEqual(r.backend.count("assistant"), 0)
    }

    func testOfflineDeclineOnlySilences() async {
        let (r, _) = sending(name: "Jan")
        r.backend.streamConnects = false
        r.push()
        await r.settle()
        await r.advance(CallEngine.firstPoll)
        XCTAssertEqual(r.engine.call?.serverReachable, false)
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Silenced")
        XCTAssertEqual(r.backend.count("assistant"), 0)
    }
}

/// Picking a call up from the assistant (contract 4.16): CallKit starts it as an outgoing call,
/// Link hands it over and it joins like an answered call.
@MainActor
final class PickupTests: XCTestCase {
    func testPickUpStartsACallKitCallAndJoins() async throws {
        let r = EngineRig()
        r.backend.onPickup = { _ in HandoffViews.pickup() }
        XCTAssertNil(r.engine.pickUp(HandoffViews.withAssistant(3)))
        XCTAssertEqual(r.engine.call?.phase, .answering)
        XCTAssertEqual(r.engine.call?.pickup, true)
        XCTAssertEqual(r.engine.call?.number, "+31201234567")
        await r.settle()
        let started = try XCTUnwrap(r.system.started.first)
        XCTAssertNotEqual(started.id, r.uuid, "a new CallKit call: CallKit may know the first ring's")
        XCTAssertNotEqual(started.id, ScreenedRing.uuid(r.uuid))
        XCTAssertEqual(started.handle, "+31201234567")
        XCTAssertEqual(r.system.startResults, [true])
        XCTAssertEqual(r.system.connecting, [started.id])
        XCTAssertEqual(r.backend.count("pickup"), 1)
        XCTAssertEqual(r.backend.count("answer"), 0)
        XCTAssertEqual(r.sip.joins.map(\.ext), [HandoffViews.pickupJoin.extension])
        XCTAssertEqual(r.sip.joins.first?.callId, Views.id)

        r.sip.state(.connected, codec: "opus")
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .connected)
        XCTAssertEqual(r.system.connected, [started.id])
        XCTAssertEqual(r.listener.connects, 1, "the stream follows the call")

        // Connected, it is a call like any: hanging up ends it for the caller.
        r.engine.end()
        await r.settle()
        r.sip.state(.ended)
        await r.settle()
        XCTAssertEqual(r.backend.count("hangup"), 1)
        XCTAssertEqual(r.engine.call?.end?.title, "Call ended")
    }

    func testAWithheldCallerIsPickedUpWithoutANumber() async {
        let r = EngineRig()
        var v = HandoffViews.withAssistant(3)
        v.remote = RemoteParty(number: nil, presentation: "restricted")
        r.backend.onPickup = { _ in HandoffViews.pickup() }
        r.engine.pickUp(v)
        await r.settle()
        XCTAssertEqual(r.system.started.first?.caller, "Withheld number")
        XCTAssertNil(r.system.started.first?.handle)
    }

    func testARefusedPickUpEndsTheCallKitCall() async {
        let cases: [(APIError, CallEnd)] = [
            (APIError(httpStatus: 409, code: "call_answered_elsewhere"), CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.pickedUpElsewhere)),
            (APIError(httpStatus: 409, code: "call_ended"), CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.ended)),
            (APIError(httpStatus: 409, code: "invalid_call_state"), CallEnd(ReceptionistRules.couldntPickUp, "The assistant doesn't have the call now")),
            (APIError(httpStatus: 503, code: "service_unavailable"), CallEnd(ReceptionistRules.couldntPickUp, "The line isn't available right now")),
        ]
        for (error, end) in cases {
            let r = EngineRig()
            r.backend.onPickup = { _ in throw error }
            r.engine.pickUp(HandoffViews.withAssistant(3))
            await r.settle()
            XCTAssertEqual(r.engine.call?.end, end, error.code)
            XCTAssertEqual(r.system.ended.map(\.reason), [.failed], error.code)
            XCTAssertTrue(r.sip.joins.isEmpty)
            XCTAssertEqual(r.backend.count("hangup"), 0)
        }
    }

    func testNoAnswerTriesOnceMoreThenGivesUp() async {
        let r = EngineRig()
        r.backend.onPickup = { _ in throw TransportError.unreachable("down") }
        r.engine.pickUp(HandoffViews.withAssistant(3))
        await r.settle()
        XCTAssertEqual(r.backend.count("pickup"), 2)
        XCTAssertEqual(r.engine.call?.end, CallEnd(ReceptionistRules.couldntPickUp, "The Link server is out of reach"))
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])
    }

    /// The join leg didn't come up: Link gives the call back to the assistant, which carries on.
    /// This phone never hangs up on the caller.
    func testAFailedJoinGivesTheCallBackQuietly() async {
        let r = EngineRig()
        r.backend.onPickup = { _ in HandoffViews.pickup() }
        r.engine.pickUp(HandoffViews.withAssistant(3))
        await r.settle()
        XCTAssertEqual(r.sip.joins.count, 1)
        await r.emit(HandoffViews.withAssistant(5))
        XCTAssertEqual(r.engine.call?.end, CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.carriesOn))
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])
        XCTAssertEqual(r.sip.hangups, 1, "the join leg goes")
        XCTAssertEqual(r.backend.count("hangup"), 0)

        // The leg fails on its own the same way.
        let leg = EngineRig()
        leg.backend.onPickup = { _ in HandoffViews.pickup() }
        leg.backend.onCall = { _ in HandoffViews.withAssistant(5) }
        leg.engine.pickUp(HandoffViews.withAssistant(3))
        await leg.settle()
        leg.sip.state(.failed)
        await leg.settle()
        XCTAssertEqual(leg.engine.call?.end, CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.carriesOn))
        XCTAssertEqual(leg.backend.count("hangup"), 0)
    }

    func testAnotherPhonePickingUpFirstEndsItHere() async {
        let r = EngineRig()
        r.backend.onPickup = { _ in HandoffViews.pickup() }
        r.engine.pickUp(HandoffViews.withAssistant(3))
        await r.settle()
        await r.emit(HandoffViews.pickedUp(5, device: "answered_elsewhere"))
        XCTAssertEqual(r.engine.call?.end, CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.pickedUpElsewhere))
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
    }

    /// Ended here before it connected (on the way to Link, or joining): the caller stays with
    /// the assistant.
    func testEndingAPickUpBeforeItConnectsLeavesTheCallWithTheAssistant() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onPickup = { _ in
            await gate.wait()
            return HandoffViews.pickup()
        }
        r.engine.pickUp(HandoffViews.withAssistant(3))
        await yields()
        XCTAssertEqual(r.backend.count("pickup"), 1, "on its way")
        r.engine.end()
        await yields()
        XCTAssertEqual(r.engine.call?.end, CallEnd("Call ended", ReceptionistRules.carriesOn))
        gate.release()
        await r.settle()
        XCTAssertTrue(r.sip.joins.isEmpty, "no join leg: Link gives the call back")
        XCTAssertEqual(r.backend.count("hangup"), 0)

        let joining = EngineRig()
        joining.backend.onPickup = { _ in HandoffViews.pickup() }
        joining.engine.pickUp(HandoffViews.withAssistant(3))
        await joining.settle()
        joining.engine.end()
        await joining.settle()
        XCTAssertEqual(joining.sip.hangups, 1)
        joining.sip.state(.ended)
        await joining.settle()
        XCTAssertEqual(joining.engine.call?.end, CallEnd("Call ended", ReceptionistRules.carriesOn))
        XCTAssertEqual(joining.backend.count("hangup"), 0)
    }

    func testNoPickUpDuringAnotherCall() async {
        let r = EngineRig()
        await r.connected()
        XCTAssertEqual(r.engine.pickUp(HandoffViews.withAssistant(3, id: Views.other)), "Another call is using the line.")
        await r.settle()
        XCTAssertEqual(r.backend.count("pickup"), 0)
        XCTAssertEqual(r.engine.call?.phase, .connected)
    }

    func testNotEnrolledCantPickUp() {
        let r = EngineRig()
        r.enrolled = false
        XCTAssertNotNil(r.engine.pickUp(HandoffViews.withAssistant(3)))
        XCTAssertNil(r.engine.call)
    }
}

/// The screened ring on CallKit's screen: who, then the reason given to the assistant.
@MainActor
final class ScreenedCallerTests: XCTestCase {
    func testTheScreenedRingShowsTheReason() async {
        let r = EngineRig()
        HandoffViews.screenedPush(r)
        await r.settle()
        await r.emit(HandoffViews.screening(3))
        XCTAssertEqual(r.system.updates.last?.caller, "Jan de Vries · Offerte")
        XCTAssertEqual(r.system.updates.last?.handle, "+31201234567")
        XCTAssertEqual(r.system.unreportedUpdates, 0)
        XCTAssertEqual(r.engine.call?.callerTitle, "020 123 4567", "the app's own screen shows them apart")
    }

    func testAContactsNameGoesFirst() async {
        let r = EngineRig()
        r.engine.contactFor = { _ in ContactMatch(name: "Jan Jansen") }
        HandoffViews.screenedPush(r)
        await r.settle()
        await r.emit(HandoffViews.screening(3))
        XCTAssertEqual(r.system.updates.last?.caller, "Jan Jansen · Offerte")
    }

    func testWithoutAReasonTheCallerAlone() async {
        let r = EngineRig()
        HandoffViews.screenedPush(r)
        await r.settle()
        await r.emit(HandoffViews.screening(3, name: "Jan de Vries", reason: nil))
        XCTAssertEqual(r.engine.call?.systemTitle, "020 123 4567")
    }

    func testAFirstRingNeverShowsAReason() {
        let ui = CallUi(callId: Views.id, direction: .inbound, phase: .ringing, number: "+31201234567", numberLoaded: true, screenedReason: "Offerte")
        XCTAssertEqual(ui.systemTitle, ui.callerTitle)
    }
}

/// The in-call screen's Transcribe switch (contract 4.14, "Transcribing one call").
@MainActor
final class TranscribeSwitchTests: XCTestCase {
    func testOnAndOffBeforeTheCallConnectsThenLocked() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: false))
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .off)
        XCTAssertNil(TranscribeRules.state(r.engine.call!, shown: false), "only while Link has transcripts")

        r.backend.onTranscribe = { _, on in TranscribeResponse(call: HandoffViews.ringing(3, transcribe: on)) }
        r.engine.setTranscribe(true)
        XCTAssertEqual(r.engine.call?.transcribe, true, "shown at once")
        await r.settle()
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .on)
        r.backend.onTranscribe = { _, on in TranscribeResponse(call: HandoffViews.ringing(4, transcribe: on)) }
        r.engine.setTranscribe(false)
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, false, "off again before the call connects")
        r.backend.onTranscribe = { _, on in TranscribeResponse(call: HandoffViews.ringing(5, transcribe: on)) }
        r.engine.setTranscribe(true)
        await r.settle()
        XCTAssertEqual(r.backend.log.filter { $0.hasPrefix("transcribe") }, ["transcribe true", "transcribe false", "transcribe true"])

        var answering = Views.answer()
        answering.call.version = 6
        answering.call.transcribe = true
        r.backend.onAnswer = { [answering] _ in answering }
        r.engine.answer()
        await r.settle()
        r.sip.state(.connected, codec: "opus")
        await r.settle()
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .locked)
        r.engine.setTranscribe(false)
        await r.settle()
        XCTAssertEqual(r.backend.count("transcribe"), 3, "on stays on once connected")
        XCTAssertEqual(r.engine.call?.transcribe, true)
    }

    func testOnAtAnyTimeWhileConnected() async {
        let r = EngineRig()
        await r.connected()
        r.engine.setTranscribe(true)
        await r.settle()
        XCTAssertEqual(r.backend.count("transcribe"), 0, "an older Link: no transcribe in the view, no switch")
        var connected = Views.inbound(3, state: "connected", device: "answered")
        connected.transcribe = false
        await r.emit(connected)
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .off)
        connected.version = 4
        connected.transcribe = true
        r.backend.onTranscribe = { [connected] _, _ in TranscribeResponse(call: connected) }
        r.engine.setTranscribe(true)
        await r.settle()
        XCTAssertEqual(r.backend.log.filter { $0.hasPrefix("transcribe") }, ["transcribe true"])
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .locked)
    }

    /// A call event while the change is on its way doesn't flip the switch back.
    func testAViewWhileTheChangeIsOnItsWayKeepsIt() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: false))
        let gate = Gate()
        r.backend.onTranscribe = { _, on in
            await gate.wait()
            return TranscribeResponse(call: HandoffViews.ringing(4, transcribe: on))
        }
        r.engine.setTranscribe(true)
        await yields()
        r.backend.emit(.call(HandoffViews.ringing(3, transcribe: false)))
        await yields()
        XCTAssertEqual(r.listener.seen.last?.views.first?.version, 3, "the view came")
        XCTAssertEqual(r.engine.call?.transcribe, true)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, true)
    }

    func testAnOlderLinkHidesTheSwitch() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: false))
        r.backend.onTranscribe = { _, _ in throw APIError(httpStatus: 404, code: "not_found") }
        r.engine.setTranscribe(true)
        await r.settle()
        XCTAssertNil(r.engine.call?.transcribe)
        await r.emit(HandoffViews.ringing(3, transcribe: false))
        XCTAssertNil(r.engine.call?.transcribe, "stays hidden for this call")
    }

    func testLockedOnTheServerStaysOn() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: true))
        r.backend.onTranscribe = { _, _ in throw APIError(httpStatus: 409, code: "transcribe_locked") }
        r.engine.setTranscribe(false)
        XCTAssertEqual(r.engine.call?.transcribe, false)
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, true)
    }

    func testNoAnswerPutsItBack() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: false))
        r.backend.onTranscribe = { _, _ in throw TransportError.unreachable("down") }
        r.engine.setTranscribe(true)
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, false)
    }

    /// The dialer's choice goes with the call once Link made it, only when it differs.
    func testTheDialersChoiceGoesWithTheCall() async {
        let r = EngineRig()
        var placed = Views.placed()
        placed.call.transcribe = false
        r.backend.onPlace = { [placed] _, _ in placed }
        var on = Views.outbound(2)
        on.transcribe = true
        r.backend.onTranscribe = { [on] _, _ in TranscribeResponse(call: on) }
        XCTAssertNil(r.engine.place("0201234567", transcribe: true))
        await r.settle()
        XCTAssertEqual(r.backend.log.filter { $0.hasPrefix("transcribe") }, ["transcribe true"])
        XCTAssertEqual(r.engine.call?.transcribe, true)
        XCTAssertEqual(r.sip.joins.count, 1, "the call goes on meanwhile")

        let same = EngineRig()
        same.backend.onPlace = { [placed] _, _ in placed }
        same.engine.place("0201234567", transcribe: false)
        await same.settle()
        XCTAssertEqual(same.backend.count("transcribe"), 0)
        XCTAssertEqual(same.engine.call?.transcribe, false)
    }
}

/// The rules of the hand-off: pure.
final class AssistantLiveRulesTests: XCTestCase {
    func testFirstName() {
        XCTAssertEqual(ReceptionistRules.firstName("  Jan "), "Jan")
        XCTAssertEqual(ReceptionistRules.firstName("Anne-Marie"), "Anne-Marie")
        XCTAssertEqual(ReceptionistRules.firstName("Zoë"), "Zoë")
        XCTAssertNil(ReceptionistRules.firstName(nil))
        XCTAssertNil(ReceptionistRules.firstName(""))
        XCTAssertNil(ReceptionistRules.firstName("   "))
        XCTAssertNil(ReceptionistRules.firstName("Ja\nn"), "one line")
        XCTAssertNil(ReceptionistRules.firstName("Jan\u{FFFD}"))
        XCTAssertEqual(ReceptionistRules.firstName(String(repeating: "a", count: 40))?.count, 40)
        XCTAssertNil(ReceptionistRules.firstName(String(repeating: "a", count: 41)), "Link refuses longer")
    }

    func testScreenedCaller() {
        XCTAssertEqual(ReceptionistRules.screenedCaller(who: "Jan", reason: "over de factuur"), "Jan · over de factuur")
        XCTAssertEqual(ReceptionistRules.screenedCaller(who: "Jan", reason: nil), "Jan")
        XCTAssertEqual(ReceptionistRules.screenedCaller(who: "Jan", reason: "  "), "Jan")
        XCTAssertEqual(ReceptionistRules.screenedCaller(who: "Jan", reason: "de\nfactuur"), "Jan · de factuur")
        let long = ReceptionistRules.screenedCaller(who: "Jan", reason: "Het gaat over de offerte voor de verbouwing van de keuken")
        XCTAssertEqual(long, "Jan · Het gaat over de offerte voor de…", "cut at a word")
        XCTAssertLessThanOrEqual(long.count, ReceptionistRules.screenedCallerMax)
        let word = ReceptionistRules.screenedCaller(who: "Jan", reason: String(repeating: "x", count: 60))
        XCTAssertEqual(word.count, ReceptionistRules.screenedCallerMax)
        XCTAssertTrue(word.hasSuffix("…"))
        let name = String(repeating: "N", count: 35)
        XCTAssertEqual(ReceptionistRules.screenedCaller(who: name, reason: "Offerte"), name, "no room for the reason")
    }

    private func seg(_ i: Int, _ text: String, final: Bool, speaker: String = "remote") -> LiveSegment {
        LiveSegment(index: i, speaker: speaker, startMs: Int64(i) * 1000, text: text, final: final)
    }

    func testMergeByIndex() throws {
        let read = try LinkJSON.decode(LiveTranscript.self, from: try Repo.fixture("live_transcript_response.json"))
        let event = try LinkJSON.decode(LiveTranscriptEvent.self, from: try Repo.fixture("live_transcript_event.json"))
        var m = LiveTranscriptRules.merge([], read.segments)
        XCTAssertFalse(m.gap)
        XCTAssertEqual(m.segments.map(\.index), [0, 1])
        m = LiveTranscriptRules.merge(m.segments, event.segments)
        XCTAssertFalse(m.gap)
        XCTAssertEqual(m.segments.map(\.index), [0, 1, 2])
        XCTAssertEqual(m.segments.map(\.final), [true, true, false])
        XCTAssertEqual(m.segments[1], event.segments[0], "the finished turn")
        // An older read answered late: nothing goes back.
        let late = LiveTranscriptRules.merge(m.segments, read.segments)
        XCTAssertEqual(late.segments, m.segments)
        // An open turn keeps its longest text; a final one never changes.
        XCTAssertEqual(LiveTranscriptRules.merge([seg(0, "Hallo met", final: false)], [seg(0, "Hallo", final: false)]).segments[0].text, "Hallo met")
        XCTAssertEqual(LiveTranscriptRules.merge([seg(0, "Hallo.", final: true)], [seg(0, "Hallo met Jan", final: false)]).segments[0].text, "Hallo.")
        XCTAssertEqual(LiveTranscriptRules.merge([seg(0, "Hallo met", final: false)], [seg(0, "Hallo.", final: true)]).segments[0].text, "Hallo.")
        // A missed event leaves a gap: read the whole again.
        XCTAssertTrue(LiveTranscriptRules.merge(m.segments, [seg(4, "…", final: false)]).gap)
        XCTAssertTrue(LiveTranscriptRules.merge([], [seg(1, "x", final: false)]).gap)
    }

    func testTurns() {
        let turns = LiveTranscriptRules.turns([seg(0, "Goedenavond", final: true, speaker: "assistant"), seg(1, "Hallo", final: false)], remoteName: "Jan de Vries")
        XCTAssertEqual(turns.map(\.name), ["Assistant", "Jan de Vries"])
        XCTAssertEqual(turns.map(\.who), [.assistant, .remote])
        XCTAssertEqual(turns.map(\.time), ["0:00", "0:01"])
        XCTAssertEqual(turns.map(\.final), [true, false])
        XCTAssertFalse(String(describing: turns).contains("Hallo"), "never the text")
        XCTAssertFalse(String(describing: seg(0, "Hallo", final: true)).contains("Hallo"))
    }

    func testPhase() {
        XCTAssertEqual(LiveTranscriptRules.phase(of: nil), .loading)
        XCTAssertEqual(LiveTranscriptRules.phase(of: HandoffViews.withAssistant(3)), .assistant)
        XCTAssertEqual(LiveTranscriptRules.phase(of: HandoffViews.screening(4)), .screening)
        var sent = Views.inbound(2, device: "assistant")
        XCTAssertEqual(LiveTranscriptRules.phase(of: sent), .connecting)
        sent.device = "ringing"
        XCTAssertEqual(LiveTranscriptRules.phase(of: sent), .loading)
        XCTAssertEqual(LiveTranscriptRules.phase(of: HandoffViews.pickedUp(5)), .pickedUpHere)
        XCTAssertEqual(LiveTranscriptRules.phase(of: HandoffViews.pickedUp(5, device: "answered_elsewhere")), .pickedUpElsewhere)
        XCTAssertEqual(LiveTranscriptRules.phase(of: Views.inbound(6, state: "ended", device: "assistant", reason: "assistant")), .ended)
        XCTAssertEqual(LiveTranscriptRules.status(.assistant), ReceptionistRules.answering)
        XCTAssertNil(LiveTranscriptRules.status(.loading))
    }

    func testPickupRefusal() {
        XCTAssertEqual(ReceptionistRules.pickupRefusal("not_found", httpStatus: 404), CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.ended))
        XCTAssertEqual(ReceptionistRules.pickupRefusal("device_disabled", httpStatus: 403).detail, "This phone is paused on the server")
        XCTAssertEqual(ReceptionistRules.pickupRefusal("x", httpStatus: 500), CallEnd(ReceptionistRules.couldntPickUp))
    }

    func testTranscribeSwitch() {
        var ui = CallUi(callId: Views.id, direction: .outbound, phase: .calling, transcribe: true)
        XCTAssertEqual(TranscribeRules.state(ui, shown: true), .on)
        XCTAssertTrue(TranscribeRules.allowed(false, ui))
        ui.phase = .connected
        XCTAssertEqual(TranscribeRules.state(ui, shown: true), .locked)
        XCTAssertFalse(TranscribeRules.allowed(false, ui))
        ui.transcribe = false
        XCTAssertEqual(TranscribeRules.state(ui, shown: true), .off)
        XCTAssertTrue(TranscribeRules.allowed(true, ui))
        ui.transcribe = nil
        XCTAssertNil(TranscribeRules.state(ui, shown: true))
        XCTAssertFalse(TranscribeRules.allowed(true, ui))
        ui.transcribe = true
        ui.phase = .ended
        XCTAssertNil(TranscribeRules.state(ui, shown: true), "not after the call")
    }
}

/// The live view of the call the assistant has, and the model around it.
@MainActor
final class AssistantLiveModelTests: XCTestCase {
    static let callId = "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"
    static let callPath = "GET /v1/calls/\(callId)"
    static let livePath = "GET /v1/calls/\(callId)/live-transcript"

    private func view() throws -> CallView {
        try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json"))
    }

    /// The live transcript first: a call's path is the start of it.
    private func answerReads(_ r: ModelRig, live: String = "live_transcript_response.json", call: String = "call_inbound_assistant.json") {
        r.transport.answer(Self.livePath, fixture: live)
        r.transport.answer(Self.callPath, fixture: call)
    }

    private func reads(_ r: ModelRig) -> Int { r.paths().filter { $0 == Self.livePath }.count }

    private func advance(_ r: ModelRig, _ seconds: TimeInterval) async {
        let end = r.clock.now.addingTimeInterval(seconds)
        await r.settle()
        while r.clock.fireNext(until: end) { await r.settle() }
        r.clock.now = end
        await r.settle()
    }

    func testOpeningReadsTheCallAndWhatIsSaid() async throws {
        let r = ModelRig(enrolled: true)
        let live = r.model.live
        XCTAssertEqual(live.phase, .loading)
        answerReads(r)
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        XCTAssertEqual(Set(r.paths()), [Self.callPath, Self.livePath])
        XCTAssertEqual(live.phase, .assistant)
        XCTAssertEqual(live.segments.map(\.index), [0, 1])

        // Events put segments in place; no read.
        let event = try LinkJSON.decode(LiveTranscriptEvent.self, from: try Repo.fixture("live_transcript_event.json"))
        r.model.liveTranscriptChanged(event)
        XCTAssertEqual(live.segments.map(\.index), [0, 1, 2])
        XCTAssertTrue(live.segments[1].final)
        await r.settle()
        XCTAssertEqual(reads(r), 1)
        // Another call's event changes nothing.
        r.model.liveTranscriptChanged(LiveTranscriptEvent(callId: Views.id, segments: [LiveSegment(index: 3, speaker: "remote", startMs: 1, text: "x", final: false)]))
        XCTAssertEqual(live.segments.count, 3)

        // A missed event: the whole again.
        answerReads(r)
        r.model.liveTranscriptChanged(LiveTranscriptEvent(callId: Self.callId, segments: [LiveSegment(index: 5, speaker: "remote", startMs: 20000, text: "Ja", final: false)]))
        await r.settle()
        XCTAssertEqual(reads(r), 2)
        // The stream reconnected: what it missed.
        answerReads(r)
        live.streamConnected()
        await r.settle()
        XCTAssertEqual(reads(r), 3)

        let logs = r.logs.all.joined(separator: "\n")
        XCTAssertFalse(logs.contains("Goedenavond"), "never what is said")
        XCTAssertFalse(logs.contains("Jan de Vries"))
        XCTAssertFalse(logs.contains("0612345678") || logs.contains("612345678"), "never the number")

        // Missing from hello: over.
        r.model.callsSeen([], all: true)
        XCTAssertEqual(live.phase, .ended)
        // Closing forgets what was said.
        r.model.live.close(Self.callId)
        XCTAssertTrue(live.segments.isEmpty)
        XCTAssertNil(live.callId)
    }

    func testWhatThePhoneKnowsShowsAtOnce() async throws {
        let r = ModelRig(enrolled: true)
        r.model.callsSeen([try view()], all: false)
        r.transport.hold(Self.callPath, until: Gate())
        r.transport.hold(Self.livePath, until: Gate())
        r.model.openAssistantCall(Self.callId)
        XCTAssertEqual(r.model.live.phase, .assistant, "from the stream, before Link answers")
        XCTAssertEqual(r.model.live.view?.version, 3)
    }

    /// Views move forward; the stream's views of the call update it.
    func testTheViewFollowsTheCall() async throws {
        let r = ModelRig(enrolled: true)
        answerReads(r)
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        var v = try view()
        v.version = 4
        v.state = "screening"
        v.device = "ringing"
        r.model.callsSeen([v], all: false)
        XCTAssertEqual(r.model.live.phase, .screening)
        r.model.callsSeen([try view()], all: false)
        XCTAssertEqual(r.model.live.phase, .screening, "an older view")
        v.version = 5
        v.state = "answering"
        v.device = "answered_elsewhere"
        r.model.callsSeen([v], all: false)
        XCTAssertEqual(r.model.live.phase, .pickedUpElsewhere)
    }

    func testAnOlderLinkOrAnEndedCall() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer(Self.livePath, status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        r.transport.answer(Self.callPath, fixture: "call_inbound_assistant.json")
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        XCTAssertTrue(r.model.live.transcriptMissing, "no live transcript on this Link")
        XCTAssertEqual(r.model.live.phase, .assistant)

        let gone = ModelRig(enrolled: true)
        gone.transport.answer(Self.livePath, status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        gone.transport.answer(Self.callPath, status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        gone.model.openAssistantCall(Self.callId)
        await gone.settle()
        XCTAssertEqual(gone.model.live.phase, .ended)
        XCTAssertFalse(gone.model.live.transcriptMissing)

        let off = ModelRig(enrolled: true)
        off.transport.fail(Self.livePath, TransportError.unreachable("down"))
        off.transport.fail(Self.callPath, TransportError.unreachable("down"))
        off.model.openAssistantCall(Self.callId)
        await off.settle()
        XCTAssertEqual(off.model.live.phase, .unreachable)
    }

    /// Nothing heard of the call for a while (the stream may be down): read again; never once
    /// it is over or the view is closed.
    func testQuietReads() async {
        let r = ModelRig(enrolled: true)
        answerReads(r)
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        answerReads(r)
        await advance(r, AssistantLiveModel.quietRead)
        XCTAssertEqual(reads(r), 2)
        r.model.live.close(Self.callId)
        await advance(r, AssistantLiveModel.quietRead * 3)
        XCTAssertEqual(reads(r), 2)
    }

    func testPickUpFromTheView() async throws {
        let r = ModelRig(enrolled: true)
        answerReads(r)
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        r.transport.answer("POST /v1/calls/\(Self.callId)/pickup", fixture: "pickup_response.json")
        r.model.pickUp()
        await r.settle()
        XCTAssertNil(r.model.live.pickupError)
        XCTAssertTrue(r.paths().contains("POST /v1/calls/\(Self.callId)/pickup"))
        XCTAssertEqual(r.system.started.count, 1)
        XCTAssertEqual(r.sip.joins.map(\.ext), ["attach7e6d5c4b3a2918070f1e2d3c4b5a6978"])
        XCTAssertEqual(r.model.engine.call?.pickup, true)
        XCTAssertEqual(r.model.live.phase, .pickedUpHere)
    }

    func testNoPickUpOnceTheAssistantHasntTheCall() async throws {
        let r = ModelRig(enrolled: true)
        answerReads(r, call: "call_inbound_assistant.json")
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        var v = try view()
        v.version = 4
        v.state = "screening"
        v.device = "ringing"
        r.model.callsSeen([v], all: false)
        r.model.pickUp()
        await r.settle()
        XCTAssertTrue(r.system.started.isEmpty)
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("POST") })
    }

    /// `assistant.answered`: a tap opens the call's view; not shown over that view, or for a
    /// call this phone saw end.
    func testTheAnsweredAlertOpensTheView() async throws {
        let r = ModelRig(enrolled: true)
        let shown = await r.model.alertArrived(.assistantAnswered(callId: Self.callId))
        XCTAssertEqual(shown, .show)
        await r.model.alertOpened(.assistantAnswered(callId: Self.callId))
        XCTAssertEqual(r.model.route, .assistantCall(callId: Self.callId))

        answerReads(r)
        r.model.openAssistantCall(Self.callId)
        let overItsView = await r.model.alertArrived(.assistantAnswered(callId: Self.callId))
        XCTAssertEqual(overItsView, .hide)
        r.model.live.close(Self.callId)

        r.model.callsSeen([try view()], all: false)
        var ended = try view()
        ended.version = 9
        ended.state = "ended"
        ended.endReason = "assistant"
        r.transport.answer("GET /v1/history", fixture: "history_response_assistant.json")
        r.model.callsSeen([ended], all: false)
        let afterItEnded = await r.model.alertArrived(.assistantAnswered(callId: Self.callId))
        XCTAssertEqual(afterItEnded, .hide)
    }

    func testSignOutForgetsTheView() async {
        let r = ModelRig(enrolled: true)
        answerReads(r)
        r.model.openAssistantCall(Self.callId)
        await r.settle()
        XCTAssertFalse(r.model.live.segments.isEmpty)
        r.model.signOutHere()
        XCTAssertNil(r.model.live.callId)
        XCTAssertTrue(r.model.live.segments.isEmpty)
    }
}

/// Settings › Assistant › Decline sends to the assistant, and the keypad's Transcribe switch.
@MainActor
final class HandoffSettingsTests: XCTestCase {
    func testDeclineSettingOnByDefaultWhileLinkCanRunTheAssistant() async {
        let r = ModelRig(enrolled: true)
        XCTAssertTrue(r.model.declineToAssistant)
        XCTAssertFalse(r.model.assistantAvailable, "not known yet")
        XCTAssertFalse(r.model.engine.declineSendsToAssistant())

        r.transport.answer("GET /v1/settings", fixture: "settings_response.json")
        await r.model.settings.reload()
        XCTAssertTrue(r.model.assistantAvailable)
        XCTAssertTrue(r.local.assistantAvailable, "kept for a call a push launches Link for")
        XCTAssertTrue(r.model.engine.declineSendsToAssistant())

        r.model.setDeclineToAssistant(false)
        XCTAssertTrue(r.local.declineToAssistantOff)
        XCTAssertFalse(r.model.engine.declineSendsToAssistant())
        XCTAssertTrue(r.logs.all.contains("decline sends to the assistant off"))
        r.model.setDeclineToAssistant(true)
        XCTAssertFalse(r.local.declineToAssistantOff)

        // A later launch, before the settings are read: as kept.
        let again = ModelRig(enrolled: true)
        again.local.assistantAvailable = true
        XCTAssertTrue(again.model.engine.declineSendsToAssistant())
        again.local.declineToAssistantOff = true
        again.model.reloadLocalState()
        XCTAssertFalse(again.model.engine.declineSendsToAssistant())

        // An older Link: no assistant.
        r.transport.answer("GET /v1/settings", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertFalse(r.model.assistantAvailable)
        XCTAssertFalse(r.local.assistantAvailable)
    }

    func testTheFirstNameComesFromTheContacts() async {
        let r = ModelRig(enrolled: true)
        r.contacts.book = [ContactCard(id: "1", name: "Jan de Vries", givenName: "Jan", phones: [ContactPhone("+31612345678")])]
        let unindexed = await r.model.givenName(for: "+31612345678")
        XCTAssertEqual(unindexed, "Jan")
        XCTAssertEqual(r.contacts.givenNames, ["+31612345678"], "the address book itself before the index is built")
        r.contacts.build()
        let indexed = await r.model.givenName(for: "+31612345678")
        XCTAssertEqual(indexed, "Jan")
        XCTAssertEqual(r.contacts.givenNames.count, 1)
        let none = await r.model.givenName(for: "+31687654321")
        XCTAssertNil(none)
    }

    func testTheKeypadsTranscribeChoice() async {
        let r = ModelRig(enrolled: true)
        XCTAssertNil(r.model.keypadTranscribeShown, "hidden until Link says it has transcripts")
        r.transport.answer("GET /v1/settings", fixture: "settings_response.json")
        await r.model.settings.reload()
        let def = r.model.settings.transcripts?.enabled
        XCTAssertNotNil(def)
        XCTAssertEqual(r.model.keypadTranscribeShown, def)
        r.model.setKeypadTranscribe(!(def ?? false))
        XCTAssertEqual(r.model.keypadTranscribeShown, !(def ?? false))
        XCTAssertEqual(r.model.keypadTranscribe, !(def ?? false))
        r.model.setKeypadTranscribe(def ?? false)
        XCTAssertNil(r.model.keypadTranscribe, "back to Link's setting")
        r.model.setKeypadTranscribe(!(def ?? false))
        r.transport.answer("POST /v1/calls", status: 503, body: #"{"error":{"code":"service_unavailable","message":"x"}}"#)
        r.model.call("0201234567", fromKeypad: true)
        XCTAssertNil(r.model.keypadTranscribe, "used by that call")
    }
}
