import XCTest
@testable import LinkKit

/// The rule for every reply (`CallEngine.turn`): a request notes the ring, pick-up or call it was
/// sent for, and its reply acts only while that is still the call on screen; the views replies
/// bring are passed on and kept in version order. Each put-through rings as its own CallKit call.
/// One test per finding of the second review.
@MainActor
final class ReplyTurnTests: XCTestCase {
    /// The call with the assistant, before it put the caller through.
    nonisolated static func assistant(_ version: Int64) -> CallView {
        var v = Views.inbound(version, state: "assistant", device: "assistant")
        v.ringExpiresAt = nil
        v.assistant = CallAssistant(answeredAt: Views.created)
        return v
    }

    /// The put-through: the screened ring, as this phone sees it.
    nonisolated static func screening(_ version: Int64, device: String = "ringing") -> CallView {
        var v = Views.inbound(version, state: "screening", device: device)
        v.assistant = CallAssistant(answeredAt: Views.created, screening: AssistantScreening(callerName: "Jan de Vries", reason: "Offerte"))
        return v
    }

    /// Back with the assistant after the put-through (the screening stays on the view).
    nonisolated static func back(_ version: Int64) -> CallView {
        var v = assistant(version)
        v.assistant = CallAssistant(answeredAt: Views.created, screening: AssistantScreening(callerName: "Jan de Vries", reason: "Offerte"))
        return v
    }

    private func screenedPush(_ r: EngineRig, expiresIn: TimeInterval = 20) {
        r.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(expiresIn), sentAt: r.clock.now, screened: true))) {
            r.completions += 1
        }
    }

    /// Moves virtual time on without waiting for requests a test holds (`advance` would).
    private func tick(_ r: EngineRig, _ seconds: TimeInterval) async {
        let end = r.clock.now.addingTimeInterval(seconds)
        await yields()
        while r.clock.fireNext(until: end) { await yields() }
        r.clock.now = end
        await yields()
    }

    @MainActor final class Results { var all: [Bool] = [] }

    private var screenedUUID: UUID { ScreenedRing.uuid(UUID(uuidString: Views.id)!) }

    // MARK: - Finding 2: a put-through while Answer is on its way

    /// The put-through's push arrives while the first ring's Answer is on its way: the first ring
    /// ends quietly and the put-through rings as its own CallKit call. The first Answer's refusal
    /// (`409`) then changes nothing: no "Couldn't connect the call".
    func testAPutThroughWhileAnAnswerIsOnItsWayRingsAsItsOwnCall() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "invalid_call_state")
        }
        await r.ringing()
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering)

        screenedPush(r)
        await yields()
        XCTAssertEqual(r.completions, 2)
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)

        gate.release()
        await r.settle()
        XCTAssertEqual(r.system.answerResults, [false], "CallKit's Answer for the first ring fails")
        XCTAssertEqual(r.engine.call?.phase, .ringing, "the put-through rings on")
        XCTAssertNil(r.engine.call?.end)
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.backend.count("call"), 0, "no read for a ring that is over")
        XCTAssertTrue(r.notices.missed.isEmpty)
    }

    /// The same with the takeover's view first: the first ring ends quietly at the view, the
    /// put-through's push rings, and the late refusal leaves it ringing.
    func testAPutThroughAfterTheTakeoverViewRingsWhileTheAnswerIsOnItsWay() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "invalid_call_state")
        }
        await r.ringing()
        r.engine.answer()
        await yields()
        r.backend.emit(.call(Self.assistant(2)))
        await yields()
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered)
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])

        screenedPush(r)
        await yields()
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, screenedUUID])
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)

        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertTrue(r.notices.missed.isEmpty)
    }

    // MARK: - Finding 4: a successful Answer of an earlier turn

    /// The screened ring's Answer is on its way when the person ends it; Link gives the call back
    /// to the assistant and this phone picks it up. The old Answer's success then joins nothing
    /// and hangs nothing up: the pick-up is the call now.
    func testAnOldAnswerNeverJoinsAPickUpOfTheSameCall() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        screenedPush(r)
        await r.settle()
        await r.emit(Self.screening(3))
        let gate = Gate()
        r.backend.onAnswer = { id in
            await gate.wait()
            return Views.answer(id)
        }
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering)
        r.engine.end()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .ended)
        let hangups = r.backend.count("hangup")

        r.backend.emit(.call(Self.back(5)))
        await tick(r, CallEngine.endShown)
        XCTAssertNil(r.engine.call)
        r.backend.onPickup = { id in Views.answer(id) }
        XCTAssertNil(r.engine.pickUp(Self.back(5)))
        for _ in 0..<20 where r.sip.joins.isEmpty { await yields() }
        XCTAssertEqual(r.sip.joins.count, 1, "the pick-up joins")

        gate.release()
        await r.settle()
        XCTAssertEqual(r.system.answerResults, [false])
        XCTAssertEqual(r.sip.joins.count, 1, "the old answer joins nothing")
        XCTAssertEqual(r.backend.count("hangup"), hangups, "nor hangs up the pick-up")
        XCTAssertEqual(r.engine.call?.pickup, true)
        XCTAssertEqual(r.engine.call?.phase, .answering)
    }

    // MARK: - Finding 5: a late Transcribe reply

    /// The first ring's Transcribe change is answered after the put-through's push, with Link's
    /// view of the call from before the put-through. It never ends the put-through's ring; the
    /// model still hears of it, and the put-through's own views apply.
    func testALateTranscribeReplyOfTheFirstRingLeavesThePutThroughRinging() async {
        let r = EngineRig()
        await r.ringing()
        var off = Views.inbound(2)
        off.transcribe = false
        await r.emit(off)
        let gate = Gate()
        r.backend.onTranscribe = { _, _ in
            await gate.wait()
            var v = Self.assistant(3)
            v.transcribe = true
            return TranscribeResponse(call: v)
        }
        r.engine.setTranscribe(true)
        await yields()
        XCTAssertEqual(r.backend.count("transcribe"), 1)

        screenedPush(r)
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)

        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing, "the first ring's reply doesn't end the put-through")
        XCTAssertFalse(r.system.ended.contains { $0.id == screenedUUID })
        XCTAssertEqual(r.listener.seen.last?.views.map(\.version), [3], "the model still hears of it")
        XCTAssertNil(r.engine.call?.transcribeError)

        await r.emit(Self.screening(4))
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries")
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }

    // MARK: - Finding 6: a push for a ring that is over

    /// The put-through's push arrives after the screening finished (the call is back with the
    /// assistant): reported, as PushKit demands, and ended at once, as answered elsewhere.
    func testAPutThroughPushAfterTheScreeningEndedNeverRings() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Self.back(5)])))
        await r.settle()
        screenedPush(r)
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.id), [screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertNil(r.engine.call)
        await r.advance(30)
        XCTAssertTrue(r.notices.missed.isEmpty)
    }

    /// A late put-through push while this phone picks up the call back with the assistant: the
    /// pick-up goes on, and CallKit's report for the push changes nothing.
    func testAStalePutThroughPushNeverDisplacesAPickUp() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Self.back(5)])))
        await r.settle()
        let gate = Gate()
        r.backend.onPickup = { id in
            await gate.wait()
            return Views.answer(id)
        }
        XCTAssertNil(r.engine.pickUp(Self.back(5)))
        for _ in 0..<20 where r.system.started.isEmpty { await yields() }
        let pickup = r.system.started[0].id

        screenedPush(r)
        await yields()
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.pickup, true)
        XCTAssertEqual(r.engine.call?.phase, .answering)
        XCTAssertTrue(r.system.ended.isEmpty)
        XCTAssertEqual(r.system.reported.map(\.id), [pickup], "the push reports the call CallKit has")

        gate.release()
        await r.settle()
        XCTAssertEqual(r.sip.joins.count, 1, "the pick-up goes on")
        XCTAssertTrue(r.system.ended.isEmpty)
    }

    /// Another phone connected the call already: a late push, first ring or put-through, is
    /// ended at once.
    func testAPushAfterAnotherPhoneConnectedNeverRings() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        var connected = Views.inbound(4, state: "connected", device: "answered_elsewhere")
        connected.assistant = Self.screening(3).assistant
        await r.emit(connected)
        r.push()
        screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.completions, 2)
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid, screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere, .answeredElsewhere])
        XCTAssertNil(r.engine.call)
    }

    // MARK: - Finding 8: a refusal is read as it says

    /// The put-through is answered before its view arrives, and another phone answered it first:
    /// the refusal says so ("Answered on another phone"), whatever the first ring's view said.
    func testARefusalOfThePutThroughsAnswerIsReadAsItSays() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Self.assistant(2))
        screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.engine.call?.screened, true)
        r.backend.onAnswer = { _ in throw APIError(httpStatus: 409, code: "call_answered_elsewhere") }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallRules.answeredElsewhere)
        XCTAssertEqual(r.system.ended.last?.id, screenedUUID)
        XCTAssertEqual(r.system.ended.last?.reason, .answeredElsewhere)
    }

    // MARK: - Finding 9: CallKit's Answer within its deadline

    /// A slow answer: CallKit's action is fulfilled at its deadline while the answer is on its
    /// way, once; the answer's refusal afterwards ends the call, in CallKit too.
    func testCallKitsAnswerIsFulfilledAtItsDeadlineWhileTheAnswerIsOnItsWay() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "call_ended")
        }
        await r.ringing()
        let results = Results()
        r.engine.answerAction(r.uuid, deadline: r.clock.now.addingTimeInterval(8)) { results.all.append($0) }
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering)
        await tick(r, 7.9)
        XCTAssertEqual(results.all, [])
        await tick(r, 0.1)
        XCTAssertEqual(results.all, [true], "fulfilled while the answer is on its way")

        gate.release()
        await r.settle()
        XCTAssertEqual(results.all, [true], "resolved once")
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid], "CallKit hears the call ended")
        XCTAssertEqual(r.system.ended.last?.reason, .remoteEnded)
    }

    /// A quick answer resolves CallKit's action at once, and the deadline changes nothing after.
    func testCallKitsAnswerIsResolvedOnceByAQuickAnswer() async {
        let r = EngineRig()
        r.backend.onAnswer = { id in Views.answer(id) }
        await r.ringing()
        let results = Results()
        r.engine.answerAction(r.uuid, deadline: r.clock.now.addingTimeInterval(8)) { results.all.append($0) }
        await r.settle()
        XCTAssertEqual(results.all, [true])
        XCTAssertEqual(r.sip.joins.count, 1)
        await r.advance(10)
        XCTAssertEqual(results.all, [true])
    }

    /// The call ended meanwhile (Link sent it to the assistant): the deadline fails the action.
    func testCallKitsAnswerFailsAtItsDeadlineWhenTheCallIsOver() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "invalid_call_state")
        }
        await r.ringing()
        let results = Results()
        r.engine.answerAction(r.uuid, deadline: r.clock.now.addingTimeInterval(8)) { results.all.append($0) }
        await yields()
        r.backend.emit(.call(Self.assistant(2)))
        await yields()
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered)
        await tick(r, 8)
        XCTAssertEqual(results.all, [false], "nothing to answer any more")
        gate.release()
        await r.settle()
        XCTAssertEqual(results.all, [false])
    }

    // MARK: - Finding 10: no retry once Link took the call

    /// The answer fails on the network after the takeover's view ended the call: no second try,
    /// and no "Couldn't answer".
    func testANetworkFailureAfterTheTakeoverEndsNothingAgain() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw TransportError.unreachable("down")
        }
        await r.ringing()
        r.engine.answer()
        await yields()
        r.backend.emit(.call(Self.assistant(2)))
        await yields()
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered)

        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.count("answer"), 1, "no second try")
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered, "not Couldn't answer")
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertEqual(r.system.answerResults, [false])
    }

    // MARK: - Finding 11: a late failed send after the ended screen went away

    /// Decline sent the ring to the assistant; the ended screen went away, then the stream said
    /// the assistant has the call, then the send failed. Nothing is declined.
    func testALateFailedSendDeclinesNothingOnceTheAssistantHasTheCall() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        r.engine.setForeground(true)
        let gate = Gate()
        r.backend.onAssistant = { _, _ in
            await gate.wait()
            throw APIError(httpStatus: 503, code: "assistant_unavailable")
        }
        await r.ringing()
        r.engine.end()
        await yields()
        XCTAssertEqual(r.engine.call?.end?.title, ReceptionistRules.sent)
        await tick(r, CallEngine.endShown)
        XCTAssertNil(r.engine.call, "the ended screen went away")
        r.backend.emit(.call(Self.assistant(2)))
        await yields()

        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.count("assistant"), 1)
        XCTAssertEqual(r.backend.count("decline"), 0)
    }

    // MARK: - The put-through is its own CallKit call (findings 3 and 7 of the first review)

    /// The stream's put-through of the ring still showing: that ring ends quietly and the
    /// put-through rings under its own CallKit id. A late End or Answer for the first ring, and
    /// the put-through's push after, change nothing about it.
    func testTheStreamsPutThroughOfTheRingShowingIsItsOwnCall() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.ringing()
        await r.emit(Self.screening(3))
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries")
        XCTAssertEqual(r.system.unreportedUpdates, 0)
        XCTAssertTrue(r.notices.missed.isEmpty)

        r.system.endAction(r.uuid)
        let answered = await r.engine.performAnswer(r.uuid)
        await r.settle()
        XCTAssertFalse(answered)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.backend.count("decline") + r.backend.count("answer"), 0)

        screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.updatesAfterEnd, 0)
    }

    /// A pick-up ended before CallKit took its start (the person ended it, or the put-through
    /// took its place): CallKit lost the end it was told before it knew the call, so it is told
    /// again once the start comes, and the start reports no connecting.
    func testAPickUpEndedBeforeCallKitStartedItEndsThereToo() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.system.startGate = Gate()
        XCTAssertNil(r.engine.pickUp(Self.back(5)))
        for _ in 0..<20 where r.system.started.isEmpty { await yields() }
        let pickup = r.system.started[0].id
        r.engine.end()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.system.lostEnds, 1, "CallKit didn't know the call yet")
        r.system.startGate?.release()
        await r.settle()
        XCTAssertEqual(r.system.ended.map(\.id), [pickup], "told again once CallKit has it")
        XCTAssertFalse(r.system.connecting.contains(pickup))
        XCTAssertFalse(r.system.updates.contains { $0.id == pickup }, "no caller line for a call that is over")
        XCTAssertEqual(r.backend.count("pickup"), 0)

        // The put-through takes the pick-up's place while CallKit starts it.
        let p = EngineRig()
        p.engine.setForeground(true)
        await p.settle()
        p.system.startGate = Gate()
        XCTAssertNil(p.engine.pickUp(Self.assistant(2)))
        for _ in 0..<20 where p.system.started.isEmpty { await yields() }
        let lost = p.system.started[0].id
        screenedPush(p)
        await yields()
        XCTAssertEqual(p.engine.call?.screened, true)
        XCTAssertEqual(p.system.lostEnds, 1)
        p.system.startGate?.release()
        await p.settle()
        XCTAssertEqual(p.system.ended.map(\.id), [lost])
        XCTAssertFalse(p.system.connecting.contains(lost))
        XCTAssertEqual(p.engine.call?.phase, .ringing, "the put-through rings on")
        XCTAssertEqual(p.backend.count("pickup"), 0)
    }

    // MARK: - Final check: the ring follows the newest view

    /// Finding 2 (reviewer's probe): another phone picks the call up from the assistant, this
    /// phone goes offline, that pick-up fails and the assistant puts the caller through. The
    /// put-through's push is newer than anything this phone saw (a pick-up can give the call
    /// back): it rings, and the reconnect's view keeps it ringing.
    func testNoLostRingAfterAFailedPickUpElsewhere() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        await r.emit(Self.assistant(2))
        var remote = Views.inbound(3, state: "answering", device: "answered_elsewhere")
        remote.assistant = CallAssistant(answeredAt: Views.created)
        await r.emit(remote)
        r.backend.streamConnects = false
        r.backend.dropStream()
        await r.settle()
        r.backend.onCall = { _ in Self.screening(5) }
        screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertTrue(r.system.ended.isEmpty)
        r.backend.streamConnects = true
        // The stream's next try (its back-off doubled with the ring's own try).
        await r.advance(2.1)
        XCTAssertEqual(r.backend.count("call"), 0)
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Self.screening(5)])))
        await r.settle()
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.phase, .ringing, "the reconnect confirmed this ring")
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries")
    }

    /// A push held back for the newest view (the screening was over) is never held back for
    /// good: a newer view saying this phone rings for it rings it; an older one doesn't.
    func testAPushHeldBackRingsWhenANewerViewSaysSo() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Self.back(5)])))
        await r.settle()
        screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.system.ended.map(\.id), [screenedUUID])
        XCTAssertNil(r.engine.call)

        await r.emit(Self.screening(4))
        XCTAssertNil(r.engine.call, "an older view than the one that held it back")
        await r.emit(Self.screening(7))
        XCTAssertEqual(r.engine.call?.phase, .ringing, "a newer one rings it")
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID, screenedUUID])
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries")
        await r.emit(Self.back(8))
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantBack, "and a newer view saying it's over ends it")
        XCTAssertEqual(r.system.ended.map(\.id), [screenedUUID, screenedUUID])
    }

    /// Without the stream, a push held back reads the call once: the newest view decides.
    func testWithoutTheStreamAHeldBackPushReadsTheCall() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Self.back(5)])))
        await r.settle()
        r.backend.streamConnects = false
        r.backend.dropStream()
        await r.settle()
        r.backend.onCall = { _ in Self.screening(7) }
        screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.backend.count("call"), 1)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID, screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.id), [screenedUUID])
    }

    /// Finding 3 (reviewer's probe): the first ring's Answer fails on the network after the
    /// put-through rings. The put-through stays online, so CallKit's Decline reaches Link.
    func testAnOldAnswersNetworkFailureLeavesTheNewRingOnline() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw TransportError.unreachable("down")
        }
        await r.ringing()
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.backend.count("answer"), 1)
        screenedPush(r)
        r.backend.emit(.call(Self.screening(4)))
        await yields()
        XCTAssertEqual(r.engine.call?.serverReachable, true)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertEqual(r.engine.call?.serverReachable, true, "the newer ring is online")
        XCTAssertFalse(r.listener.reachability.contains(false))
        XCTAssertEqual(r.backend.count("answer"), 1)
        r.system.endAction(screenedUUID)
        await r.settle()
        XCTAssertEqual(r.backend.count("decline"), 1, "CallKit's Decline reaches Link")
    }

    /// The same for a pick-up that gave way to the put-through.
    func testAnOldPickUpsNetworkFailureLeavesThePutThroughOnline() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        let gate = Gate()
        r.backend.onPickup = { _ in
            await gate.wait()
            throw TransportError.unreachable("down")
        }
        XCTAssertNil(r.engine.pickUp(Self.assistant(2)))
        for _ in 0..<20 where r.backend.count("pickup") == 0 { await yields() }
        screenedPush(r)
        await yields()
        XCTAssertEqual(r.engine.call?.screened, true)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.count("pickup"), 1, "no second try")
        XCTAssertEqual(r.engine.call?.serverReachable, true)
        XCTAssertFalse(r.listener.reachability.contains(false))
        r.system.endAction(screenedUUID)
        await r.settle()
        XCTAssertEqual(r.backend.count("decline"), 1)
    }

    /// Finding 5 (reviewer's probe): a slow poll is on its way when the stream comes back with
    /// a list that hasn't the ringing call (the caller hung up). The read the list asks for goes
    /// anyway, and the slow poll's older "ringing" never brings the ring back.
    func testAReconnectReadsTheCallWhateverPollIsOnItsWay() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.streamConnects = false
        r.backend.onCall = { _ in
            await gate.wait()
            return Views.inbound(1)
        }
        r.push()
        await r.settle()
        await tick(r, 3.1)
        XCTAssertEqual(r.backend.count("call"), 1)
        r.backend.streamConnects = true
        r.engine.retryStream()
        await yields()
        r.backend.onCall = { _ in Views.inbound(2, state: "ended", device: "cleared", reason: "caller_cancelled") }
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [])))
        await yields()
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallRules.missed(.callerCancelled), "the slow poll's ringing changes nothing")
        await r.advance(8)
        XCTAssertEqual(r.listener.seen.first?.all, true, "the hello came before the slow poll")
        XCTAssertEqual(r.backend.count("call"), 2, "the call missing from the hello is read")
        XCTAssertEqual(r.engine.call?.isLive ?? false, false, "the caller has gone")
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
    }

    /// Finding 6 (reviewer's probe): Transcribe off is on its way when Answer is pressed. The
    /// answer waits for it, so the call never connects with the switch showing what Link
    /// hasn't: here Link refuses (it records already), and the switch shows on.
    func testAnAnswerWaitsForTranscribeOnItsWay() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onTranscribe = { _, _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "transcribe_locked")
        }
        r.backend.onAnswer = { id in
            var answering = Views.inbound(3, state: "answering", device: "answered")
            answering.transcribe = true
            return AnswerResponse(call: answering, join: Views.answer(id).join)
        }
        await r.ringing()
        var before = Views.inbound(2)
        before.transcribe = true
        await r.emit(before)
        r.engine.setTranscribe(false)
        await yields()
        XCTAssertEqual(r.backend.count("transcribe"), 1)
        XCTAssertEqual(r.engine.call?.transcribe, false)
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.backend.count("answer"), 0, "Off goes first")
        XCTAssertTrue(r.sip.joins.isEmpty)
        XCTAssertEqual(r.engine.call?.phase, .answering)
        XCTAssertEqual(r.engine.call?.transcribe, false)

        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.count("answer"), 1)
        XCTAssertEqual(r.sip.joins.count, 1)
        XCTAssertEqual(r.engine.call?.transcribe, true, "what Link has")
        XCTAssertEqual(r.engine.call?.transcribeLocked, true)
        r.sip.state(.connected)
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .connected)
        XCTAssertEqual(r.engine.call?.transcribe, true)
    }

    /// Link not answering the Transcribe change lets the answer go on after `transcribeWait`; the
    /// switch then shows what Link has, and says the change didn't happen.
    func testAnAnswerWaitsForTranscribeOnlySoLong() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onTranscribe = { _, on in
            await gate.wait()
            var v = Views.inbound(4, state: "answering", device: "answered")
            v.transcribe = on
            return TranscribeResponse(call: v)
        }
        r.backend.onAnswer = { id in
            var a = Views.answer(id)
            a.call.version = 3
            a.call.transcribe = true
            return a
        }
        await r.ringing()
        var before = Views.inbound(2)
        before.transcribe = true
        await r.emit(before)
        r.engine.setTranscribe(false)
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.backend.count("answer"), 0)
        await tick(r, CallEngine.transcribeWait)
        XCTAssertEqual(r.backend.count("answer"), 1, "Link not answering lets the call go on")
        XCTAssertEqual(r.sip.joins.count, 1)
        XCTAssertEqual(r.engine.call?.transcribe, true, "the switch shows what Link has")
        XCTAssertEqual(r.engine.call?.transcribeError, TranscribeRules.couldntChange(to: false))
        gate.release()
        await r.settle()
    }
}
