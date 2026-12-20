import XCTest
@testable import LinkKit

/// The keypad's Transcribe choice reaches Link before the call joins, so a call answered at once
/// is never recorded against it (contract 4.3, 4.14).
@MainActor
final class DialerTranscribeTests: XCTestCase {
    /// Link's default for the call: on.
    private func placing(_ r: EngineRig) {
        var placed = Views.placed()
        placed.call.transcribe = true
        r.backend.onPlace = { [placed] _, _ in placed }
        r.backend.onCall = { [placed] _ in placed.call }
    }

    private func held(_ r: EngineRig) -> Gate {
        let gate = Gate()
        r.backend.onTranscribe = { id, on in
            await gate.wait()
            var v = Views.outbound(2, id: id)
            v.transcribe = on
            return TranscribeResponse(call: v)
        }
        return gate
    }

    func testTheChoiceReachesLinkBeforeTheCallJoins() async {
        let r = EngineRig()
        placing(r)
        let gate = held(r)
        XCTAssertNil(r.engine.place("0201234567", transcribe: false))
        await yields()
        XCTAssertEqual(r.backend.log.filter { $0.hasPrefix("transcribe") }, ["transcribe false"])
        XCTAssertTrue(r.system.started.isEmpty, "CallKit doesn't start it yet")
        XCTAssertTrue(r.sip.joins.isEmpty, "no join leg: Link can't connect the call, so can't record it")
        XCTAssertEqual(r.engine.call?.phase, .calling)
        XCTAssertEqual(r.engine.call?.transcribe, false, "shown as chosen meanwhile")
        gate.release()
        await r.settle()
        XCTAssertEqual(r.system.started.count, 1)
        XCTAssertEqual(r.sip.joins.count, 1)
        XCTAssertEqual(r.engine.call?.transcribe, false)
        XCTAssertNil(r.engine.call?.transcribeError)
    }

    /// Refused, or no answer: the call goes on, the switch shows what Link has (never off while
    /// Link has it on) and says the change wasn't made.
    func testARefusalShowsWhatLinkHasAndSaysSo() async {
        for failure: Error in [APIError(httpStatus: 503, code: "service_unavailable"), TransportError.unreachable("down")] {
            let r = EngineRig()
            placing(r)
            r.backend.onTranscribe = { _, _ in throw failure }
            r.engine.place("0201234567", transcribe: false)
            await r.settle()
            XCTAssertEqual(r.engine.call?.transcribe, true, "\(failure)")
            XCTAssertEqual(r.engine.call?.transcribeError, "Couldn't turn Transcribe off", "\(failure)")
            XCTAssertEqual(r.sip.joins.count, 1, "the call goes on")
        }
    }

    func testNoAnswerInTimeLetsTheCallGoOn() async {
        let r = EngineRig()
        placing(r)
        let gate = held(r)
        r.engine.place("0201234567", transcribe: false)
        await yields()
        XCTAssertTrue(r.sip.joins.isEmpty)
        let end = r.clock.now.addingTimeInterval(CallEngine.transcribeWait)
        while r.clock.fireNext(until: end) { await yields() }
        XCTAssertEqual(r.sip.joins.count, 1, "the join instructions don't last much longer")
        XCTAssertEqual(r.engine.call?.transcribe, true, "what Link has")
        XCTAssertEqual(r.engine.call?.transcribeError, "Couldn't turn Transcribe off")
        XCTAssertTrue(r.logs.all.contains("transcribe call=\(Views.other) no answer before the join"))
        // Link takes it late: the switch follows.
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, false)
        XCTAssertNil(r.engine.call?.transcribeError)
    }

    func testHangingUpMeanwhileNeverJoins() async {
        let r = EngineRig()
        placing(r)
        let gate = held(r)
        r.engine.place("0201234567", transcribe: false)
        await yields()
        r.engine.end()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .ended)
        gate.release()
        await r.settle()
        XCTAssertTrue(r.sip.joins.isEmpty)
        XCTAssertTrue(r.system.started.isEmpty)
        XCTAssertEqual(r.backend.count("hangup"), 1)
    }

    func testNotFoundHidesTheSwitchQuietly() async {
        let r = EngineRig()
        placing(r)
        r.backend.onTranscribe = { _, _ in throw APIError(httpStatus: 404, code: "not_found") }
        r.engine.place("0201234567", transcribe: false)
        await r.settle()
        XCTAssertNil(r.engine.call?.transcribe)
        XCTAssertNil(r.engine.call?.transcribeError)
        XCTAssertEqual(r.sip.joins.count, 1)
    }
}

/// The switch shows what Link has: the newest view this phone accepted, and on and locked as soon
/// as Link records the call.
@MainActor
final class TranscribeStateTests: XCTestCase {
    /// Another phone turned it off after this phone's change: Link's newer view wins.
    func testAnotherPhonesNewerChangeWins() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: false))
        let gate = Gate()
        r.backend.onTranscribe = { _, on in
            await gate.wait()
            return TranscribeResponse(call: HandoffViews.ringing(3, transcribe: on))
        }
        r.engine.setTranscribe(true)
        await yields()
        r.backend.emit(.call(HandoffViews.ringing(4, transcribe: false)))
        await yields()
        XCTAssertEqual(r.engine.call?.transcribe, true, "this phone's change still on its way")
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, false, "Link's newest")
        XCTAssertNil(r.engine.call?.transcribeError)
    }

    func testLockedOnLinkLocksAtOnce() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: true))
        r.backend.onTranscribe = { _, _ in throw APIError(httpStatus: 409, code: "transcribe_locked") }
        r.engine.setTranscribe(false)
        await r.settle()
        XCTAssertEqual(r.engine.call?.transcribe, true)
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .locked, "before this phone's leg connects")
        XCTAssertEqual(r.engine.call?.transcribeError, TranscribeRules.couldntChange(to: false))
        r.engine.setTranscribe(false)
        await r.settle()
        XCTAssertEqual(r.backend.count("transcribe"), 1, "no second try")
    }

    /// Link connected the call with Transcribe on while this phone still answers: on and locked,
    /// whatever change is on its way.
    func testAConnectedViewWithTranscribeOnLocksIt() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(HandoffViews.ringing(2, transcribe: true))
        let answered = Gate()
        r.backend.onAnswer = { id in
            await answered.wait()
            return Views.answer(id)
        }
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering)
        let gate = Gate()
        r.backend.onTranscribe = { _, _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "transcribe_locked")
        }
        r.engine.setTranscribe(false)
        await yields()
        XCTAssertEqual(r.engine.call?.transcribe, false, "shown at once")
        var connected = Views.inbound(3, state: "connected", device: "answered")
        connected.transcribe = true
        r.backend.emit(.call(connected))
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering, "not connected here yet")
        XCTAssertEqual(r.engine.call?.transcribe, true)
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .locked)
        gate.release()
        answered.release()
        await r.settle()
        XCTAssertEqual(TranscribeRules.state(r.engine.call!, shown: true), .locked)
        XCTAssertEqual(r.engine.call?.transcribeError, TranscribeRules.couldntChange(to: false))
    }
}

/// Answers that come back for a call that has moved on change only that call.
@MainActor
final class LateAnswerTests: XCTestCase {
    /// The assistant answered by itself while Decline's hand-off was on its way, and put the
    /// caller through: a late failure of the hand-off never declines the put-through.
    func testALateHandOffFailureNeverDeclinesThePutThrough() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        let gate = Gate()
        r.backend.onAssistant = { _, _ in
            await gate.wait()
            throw TransportError.unreachable("timed out")
        }
        await r.ringing()
        r.engine.end()
        await yields()
        XCTAssertEqual(r.backend.count("assistant"), 1)
        HandoffViews.screenedPush(r)
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.count("decline"), 0, "the put-through rings on")
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertTrue(r.logs.all.contains("assistant call=\(Views.id) moved on meanwhile; not declining"))

        // Link open, its view says the assistant has the call: the hand-off was made, its
        // answer lost.
        let seen = EngineRig()
        seen.engine.setForeground(true)
        seen.engine.declineSendsToAssistant = { true }
        let lost = Gate()
        seen.backend.onAssistant = { _, _ in
            await lost.wait()
            throw TransportError.unreachable("timed out")
        }
        await seen.ringing()
        seen.engine.end()
        await yields()
        seen.backend.emit(.call(HandoffViews.withAssistant(2)))
        await yields()
        lost.release()
        await seen.settle()
        XCTAssertEqual(seen.backend.count("decline"), 0)
    }

    /// Hung up while Link answered, then another call rang: the late refusal ends neither.
    func testALateAnswerRefusalNeverEndsTheNextCall() async {
        let r = EngineRig()
        await r.ringing()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "call_ended")
        }
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering)
        r.engine.end()
        await yields()
        r.push(Views.other)
        await yields()
        XCTAssertEqual(r.engine.call?.callId, Views.other)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.callId, Views.other)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertFalse(r.system.ended.contains { $0.id == UUID(uuidString: Views.other) })
    }

    func testALatePickUpRefusalNeverEndsTheNextCall() async {
        for failure: Error in [APIError(httpStatus: 409, code: "invalid_call_state"), TransportError.unreachable("down")] {
            let r = EngineRig()
            let gate = Gate()
            r.backend.onPickup = { _ in
                await gate.wait()
                throw failure
            }
            r.engine.pickUp(HandoffViews.withAssistant(3))
            await yields()
            r.engine.end()
            await yields()
            XCTAssertEqual(r.engine.call?.phase, .ended)
            r.push(Views.other)
            await yields()
            XCTAssertEqual(r.engine.call?.callId, Views.other)
            gate.release()
            await r.settle()
            XCTAssertEqual(r.engine.call?.callId, Views.other, "\(failure)")
            XCTAssertEqual(r.engine.call?.phase, .ringing, "\(failure)")
            XCTAssertEqual(r.backend.count("pickup"), 1, "no second try for a pick-up ended here")
            XCTAssertFalse(r.system.ended.contains { $0.id == UUID(uuidString: Views.other) })
        }
    }
}

/// The assistant put the caller through while this phone's pick-up was on its way: the
/// put-through rings here under its own CallKit id, and the pick-up's refusal changes nothing.
@MainActor
final class PickupGivesWayTests: XCTestCase {
    private func pickingUp(_ r: EngineRig) -> Gate {
        let gate = Gate()
        r.backend.onPickup = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "invalid_call_state")
        }
        r.engine.pickUp(HandoffViews.withAssistant(3))
        return gate
    }

    func testThePutThroughsPushRings() async throws {
        let r = EngineRig()
        let gate = pickingUp(r)
        await yields()
        let pickup = try XCTUnwrap(r.system.started.first?.id)
        HandoffViews.screenedPush(r)
        await yields()
        XCTAssertEqual(r.system.ended.map(\.id), [pickup], "the pick-up's CallKit call goes")
        XCTAssertEqual(r.system.ended.map(\.reason), [.remoteEnded])
        XCTAssertEqual(r.system.reported.last?.id, ScreenedRing.uuid(r.uuid))
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertEqual(r.engine.call?.pickup, false)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing, "Link's refusal is about the pick-up")
        XCTAssertEqual(r.system.ended.count, 1)
        XCTAssertTrue(r.sip.joins.isEmpty)

        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.count("answer"), 1)
        XCTAssertEqual(r.sip.joins.count, 1)
    }

    /// The put-through seen on the stream before its push (the app is open): it rings; its push
    /// is the same ring.
    func testThePutThroughsViewRings() async {
        let r = EngineRig()
        let gate = pickingUp(r)
        await yields()
        r.backend.emit(.call(HandoffViews.screening(5)))
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertEqual(r.engine.call?.screenedReason, "Offerte")
        XCTAssertEqual(r.system.reported.last?.id, ScreenedRing.uuid(r.uuid))
        HandoffViews.screenedPush(r)
        await yields()
        XCTAssertEqual(r.system.reported.last?.id, ScreenedRing.uuid(r.uuid))
        XCTAssertEqual(r.system.ended.count, 1)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }
}

/// A mute asked for before the join leg exists holds once it does.
@MainActor
final class EarlyMuteTests: XCTestCase {
    func testAMuteDuringAPickUpHolds() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onPickup = { _ in
            await gate.wait()
            return HandoffViews.pickup()
        }
        r.engine.pickUp(HandoffViews.withAssistant(3))
        await yields()
        r.engine.setMuted(true)
        await yields()
        XCTAssertEqual(r.engine.call?.muted, true)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.sip.joins.count, 1)
        XCTAssertEqual(r.sip.leg?.muted, true, "the leg starts muted")
        XCTAssertEqual(r.engine.call?.muted, true)
        r.sip.state(.connected, codec: "opus")
        await r.settle()
        XCTAssertEqual(r.engine.call?.muted, true)
    }

    func testAMuteWhileAnsweringHolds() async {
        let r = EngineRig()
        await r.ringing()
        let gate = Gate()
        r.backend.onAnswer = { id in
            await gate.wait()
            return Views.answer(id)
        }
        r.engine.answer()
        await yields()
        r.engine.setMuted(true)
        await yields()
        gate.release()
        await r.settle()
        XCTAssertEqual(r.sip.leg?.muted, true)
        XCTAssertEqual(r.engine.call?.muted, true)
    }

    func testNoMuteNoChange() async {
        let r = EngineRig()
        await r.connected()
        XCTAssertTrue(r.sip.muted.isEmpty)
        XCTAssertEqual(r.engine.call?.muted, false)
    }
}

/// The keypad's choice and Pick up only where Link has the hand-off; long-press voicemail takes the
/// keypad's choice.
@MainActor
final class HandoffSupportTests: XCTestCase {
    static let placedId = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"

    /// The settings fixture; without `available` (and the later `voice`) for an older Link.
    private func settings(available: Bool) throws -> String {
        let data = try Repo.fixture("settings_response.json")
        if available { return String(decoding: data, as: UTF8.self) }
        var doc = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        var receptionist = try XCTUnwrap(doc["receptionist"] as? [String: Any])
        receptionist["available"] = nil
        receptionist["voice"] = nil
        doc["receptionist"] = receptionist
        return String(decoding: try JSONSerialization.data(withJSONObject: doc), as: UTF8.self)
    }

    func testVoicemailTakesTheKeypadsChoice() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/settings", body: try settings(available: true))
        await r.model.settings.reload()
        r.model.setKeypadTranscribe(false)
        XCTAssertEqual(r.model.keypadTranscribe, false)
        r.transport.answer("POST /v1/calls", fixture: "place_call_response.json")
        r.transport.answer(
            "PUT /v1/calls/\(Self.placedId)/transcribe",
            body: #"{"call":{"call_id":"5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d","version":2,"direction":"outbound","state":"pending","device":"originator","remote":{"number":"1233","presentation":"allowed"},"created_at":"2026-12-10T21:10:00Z","transcribe":false}}"#
        )
        r.model.callVoicemail()
        XCTAssertNil(r.model.keypadTranscribe, "used by that call")
        await r.settle()
        let paths = r.paths()
        let place = try XCTUnwrap(paths.firstIndex(of: "POST /v1/calls"))
        let put = try XCTUnwrap(paths.firstIndex(of: "PUT /v1/calls/\(Self.placedId)/transcribe"))
        XCTAssertLessThan(place, put)
        XCTAssertEqual(try r.body(place)["to"] as? String, "1233")
        XCTAssertEqual(try r.body(put)["enabled"] as? Bool, false)
        XCTAssertEqual(r.model.engine.call?.transcribe, false)
    }

    /// An older Link has transcripts but not the hand-off (no `receptionist.available`): it
    /// answers `PUT …/transcribe` with `404`, so the keypad has no switch.
    func testAnOlderLinkHasNoKeypadSwitch() async throws {
        let older = ModelRig(enrolled: true)
        older.transport.answer("GET /v1/settings", body: try settings(available: false))
        await older.model.settings.reload()
        XCTAssertEqual(older.model.settings.transcripts?.enabled, true)
        XCTAssertNotNil(older.model.settings.settings?.receptionist)
        XCTAssertFalse(older.model.handoff)
        XCTAssertNil(older.model.keypadTranscribeShown)

        let current = ModelRig(enrolled: true)
        current.transport.answer("GET /v1/settings", body: try settings(available: true))
        await current.model.settings.reload()
        XCTAssertTrue(current.model.handoff)
        XCTAssertEqual(current.model.keypadTranscribeShown, true)
    }

    /// An older Link's view of the call has no `transcribe`: no Pick up (it would answer `404`).
    func testNoPickUpOnAnOlderLink() async throws {
        let id = AssistantLiveModelTests.callId
        var v = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json"))
        v.transcribe = nil
        let r = ModelRig(enrolled: true)
        r.transport.answer(AssistantLiveModelTests.livePath, status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        r.transport.answer(AssistantLiveModelTests.callPath, body: String(decoding: try LinkJSON.encode(v), as: UTF8.self))
        r.model.openAssistantCall(id)
        await r.settle()
        XCTAssertEqual(r.model.live.phase, .assistant)
        XCTAssertFalse(r.model.pickUpOffered)
        XCTAssertFalse(r.model.canPickUp)
        r.model.pickUp()
        await r.settle()
        XCTAssertTrue(r.system.started.isEmpty)
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("POST") })

        // A Link with the hand-off whose live transcript isn't there yet (`404`): Pick up stays.
        let current = ModelRig(enrolled: true)
        current.transport.answer(AssistantLiveModelTests.livePath, status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        current.transport.answer(AssistantLiveModelTests.callPath, fixture: "call_inbound_assistant.json")
        current.model.openAssistantCall(id)
        await current.settle()
        XCTAssertTrue(current.model.pickUpOffered)
        XCTAssertTrue(current.model.canPickUp)
    }
}
