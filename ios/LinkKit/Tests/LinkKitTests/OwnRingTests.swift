import XCTest
@testable import LinkKit

/// One call can ring this phone twice: the first ring, then the put-through when the assistant
/// puts the caller through. What belongs to one ring (a view older than the newest, the hand-off's
/// fallback Decline, CallKit's answer to a report) never acts on the other. One test per finding
/// of the third review.
@MainActor
final class OwnRingTests: XCTestCase {
    private var screenedUUID: UUID { ScreenedRing.uuid(UUID(uuidString: Views.id)!) }

    /// Moves virtual time on without waiting for requests a test holds (`advance` would).
    private func tick(_ r: EngineRig, _ seconds: TimeInterval) async {
        let end = r.clock.now.addingTimeInterval(seconds)
        await yields()
        while r.clock.fireNext(until: end) { await yields() }
        r.clock.now = end
        await yields()
    }

    // MARK: - Finding 1: an older view never gives way or rings

    /// Picking up the call from a view of version 5, then a screening view of version 4 comes in
    /// late (the put-through that is already over): the pick-up goes on. Nothing ends it, and
    /// nothing rings.
    func testAnOlderScreeningViewNeverEndsAPickUp() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        let gate = Gate()
        r.backend.onPickup = { _ in
            await gate.wait()
            return HandoffViews.pickup(6)
        }
        XCTAssertNil(r.engine.pickUp(ReplyTurnTests.back(5)))
        for _ in 0..<20 where r.system.started.isEmpty { await yields() }
        let pickup = r.system.started[0].id

        r.backend.emit(.call(ReplyTurnTests.screening(4)))
        await yields()
        XCTAssertEqual(r.engine.call?.pickup, true)
        XCTAssertEqual(r.engine.call?.phase, .answering)
        XCTAssertTrue(r.system.ended.isEmpty, "the pick-up's CallKit call stays")
        XCTAssertTrue(r.system.reported.isEmpty, "no put-through rings")

        gate.release()
        await r.settle()
        XCTAssertEqual(r.sip.joins.count, 1, "the pick-up goes on")
        XCTAssertEqual(r.engine.call?.pickup, true)
        XCTAssertEqual(r.system.ended.map(\.id), [], "\(pickup) never ended")
    }

    /// The stream said the call is back with the assistant (version 5); a screening view of
    /// version 4 comes in after it. That ring is over: nothing rings.
    func testAnOlderScreeningViewNeverRings() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        await r.emit(ReplyTurnTests.back(5))
        await r.emit(ReplyTurnTests.screening(4))
        XCTAssertNil(r.engine.call)
        XCTAssertTrue(r.system.reported.isEmpty)

        // A newer one still rings.
        await r.emit(ReplyTurnTests.screening(6))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID])
    }

    // MARK: - Finding 2: the hand-off's fallback Decline

    /// Decline sent the first ring to the assistant, and the send hangs. The assistant answered by
    /// itself and put the caller through; this phone hears of it by push only. The put-through
    /// is declined here, or no one takes it, and goes from the screen. Then the send fails: the
    /// first ring is long over, so nothing more is declined.
    func testAFailedHandOffNeverDeclinesAfterItsRingIsOver() async {
        for declined in [true, false] {
            let r = EngineRig()
            r.engine.declineSendsToAssistant = { true }
            let gate = Gate()
            r.backend.onAssistant = { _, _ in
                await gate.wait()
                throw TransportError.unreachable("timed out")
            }
            r.push()
            await yields()
            r.engine.end()
            await yields()
            XCTAssertEqual(r.backend.count("assistant"), 1)
            XCTAssertEqual(r.engine.call?.end?.title, ReceptionistRules.sent)

            HandoffViews.screenedPush(r)
            await yields()
            XCTAssertEqual(r.engine.call?.screened, true)
            XCTAssertEqual(r.engine.call?.phase, .ringing)
            if declined {
                r.engine.end()
                await yields()
                XCTAssertEqual(r.engine.call?.end?.title, "Declined")
                XCTAssertEqual(r.backend.count("decline"), 1, "the put-through's Decline is a decline")
            } else {
                await tick(r, 20)
                XCTAssertEqual(r.engine.call?.end, CallRules.assistantBack)
            }
            await tick(r, CallEngine.endShown)
            XCTAssertNil(r.engine.call, "the put-through went from the screen")

            gate.release()
            await r.settle()
            XCTAssertEqual(r.backend.count("decline"), declined ? 1 : 0, "declined: \(declined)")
            XCTAssertTrue(r.logs.all.contains("assistant call=\(Views.id) moved on meanwhile; not declining"))
        }
    }

    /// Another call rang while the hand-off of the first was on its way: the first call's ring
    /// is still its last here, so its failure declines it, once, and the new ring rings on.
    func testAFailedHandOffStillDeclinesItsRingOnceWhenAnotherCallRang() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        let declines = LogLines()
        r.backend.onDecline = { id in
            declines.add(id)
            return DeclineResponse(call: Views.inbound(9, device: "declined", id: id))
        }
        let gate = Gate()
        r.backend.onAssistant = { _, _ in
            await gate.wait()
            throw APIError(httpStatus: 503, code: "assistant_unavailable")
        }
        r.push()
        await yields()
        r.engine.end()
        await yields()
        await tick(r, CallEngine.endShown)
        r.push(Views.other)
        await yields()
        XCTAssertEqual(r.engine.call?.callId, Views.other)

        gate.release()
        await r.settle()
        XCTAssertEqual(declines.all, [Views.id])
        XCTAssertEqual(r.engine.call?.callId, Views.other)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }

    // MARK: - Finding 3: CallKit's late answer to the first report

    /// CallKit refuses the first ring's report late, after the put-through already rings under
    /// its own CallKit id. The refusal is about the first ring only: the put-through rings on,
    /// CallKit still hears of it, and it can be answered. The stream's ring too.
    func testALateRefusalOfTheFirstReportLeavesThePutThroughRinging() async {
        for byPush in [true, false] {
            let r = EngineRig()
            r.system.holding = [r.uuid]
            if byPush {
                r.push()
                XCTAssertEqual(r.completions, 0, "PushKit's completion waits for CallKit's answer")
                HandoffViews.screenedPush(r)
                XCTAssertEqual(r.completions, 1)
            } else {
                r.engine.setForeground(true)
                await r.settle()
                r.backend.emit(.call(Views.inbound(1)))
                await yields()
                XCTAssertEqual(r.engine.call?.phase, .ringing)
                r.backend.emit(.call(ReplyTurnTests.screening(3)))
            }
            await yields()
            XCTAssertEqual(r.engine.call?.screened, true)
            XCTAssertEqual(r.system.ended.map(\.id), [r.uuid], "the first ring gave way")

            r.system.answerReport(r.uuid, .refused)
            await yields()
            if byPush { XCTAssertEqual(r.completions, 2, "PushKit's completion for the first push") }
            XCTAssertEqual(r.engine.call?.phase, .ringing, "byPush: \(byPush)")
            XCTAssertEqual(r.engine.call?.screened, true)
            XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])

            await r.emit(HandoffViews.screening(4, name: "Jan Jansen"))
            XCTAssertEqual(r.system.updates.last?.id, screenedUUID, "CallKit still hears of the put-through")
            XCTAssertEqual(r.system.updates.last?.caller, "Jan Jansen · Offerte")
            r.backend.onAnswer = { id in Views.answer(id) }
            r.engine.answer()
            await r.settle()
            XCTAssertEqual(r.backend.count("answer"), 1)
            XCTAssertEqual(r.sip.joins.count, 1)
        }
    }

    /// CallKit refuses the ring on screen (a Focus): as before, this phone stops following it
    /// without declining, so the other phone keeps ringing.
    func testARefusalOfTheRingOnScreenStillEndsIt() async {
        let r = EngineRig()
        r.system.holding = [r.uuid]
        r.push()
        r.system.answerReport(r.uuid, .refused)
        await r.settle()
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.engine.call?.end?.detail, "Not shown by iOS")
        XCTAssertEqual(r.backend.count("decline"), 0)
        XCTAssertTrue(r.system.ended.isEmpty, "CallKit never had it")
    }

    // MARK: - CallKit's late answer for a push held back

    /// A put-through's push held back for the newest view (the screening was over) is reported to
    /// be ended at once. Before CallKit answers that report, a newer view rings the put-through
    /// under the same CallKit id, and CallKit finds that call already there. CallKit's late answer
    /// to the push never ends the ring: the ring keeps the CallKit call, gets its caller line, and
    /// can be answered.
    func testAHeldBackPushsLateAnswerNeverEndsTheRingThatUsesItsCallKitId() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        await r.emit(ReplyTurnTests.back(5))
        r.system.holding = [screenedUUID]
        HandoffViews.screenedPush(r)
        await yields()
        XCTAssertEqual(r.completions, 0, "PushKit's completion waits for CallKit's answer")
        XCTAssertNil(r.engine.call, "held back")

        await r.emit(ReplyTurnTests.screening(7))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID, screenedUUID])
        let lines = r.system.updates.count

        r.system.answerReport(screenedUUID, .shown)
        r.system.answerReport(screenedUUID, .alreadyExists)
        await r.settle()
        XCTAssertEqual(r.completions, 1)
        XCTAssertTrue(r.system.ended.isEmpty, "the ring keeps its CallKit call")
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.updates.count, lines + 1)
        XCTAssertEqual(r.system.updates.last?.id, screenedUUID)
        XCTAssertEqual(r.system.updates.last?.caller, "Jan de Vries · Offerte")
        XCTAssertEqual(r.system.updatesAfterEnd, 0)
        XCTAssertEqual(r.sip.warmUps.count, 1)

        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.count("answer"), 1)
        XCTAssertEqual(r.sip.joins.count, 1)
    }

    /// The same push's report refused late (a Focus), after the newer view rang: the refusal is
    /// about the push only. The ring isn't marked over, so CallKit still hears of it.
    func testAHeldBackPushsLateRefusalLeavesTheRingAlone() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        await r.emit(ReplyTurnTests.back(5))
        r.system.holding = [screenedUUID]
        HandoffViews.screenedPush(r)
        await yields()
        await r.emit(ReplyTurnTests.screening(7))
        r.system.answerReport(screenedUUID, .refused)
        r.system.answerReport(screenedUUID, .shown)
        await r.settle()
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertTrue(r.system.ended.isEmpty)
        await r.emit(HandoffViews.screening(8, name: "Jan Jansen"))
        XCTAssertEqual(r.system.updates.last?.caller, "Jan Jansen · Offerte", "not marked over")
    }
}
