import XCTest
@testable import LinkKit

/// Each ring keeps the number Link gave it, in its push or view (contract 4.2, "Rings"), and
/// Answer, Decline and the send to the assistant name the ring the person acted on, never a
/// newer one. Without a number every request is as before rings.
@MainActor
final class RingNumberTests: XCTestCase {
    /// The first ring's view, ring 1.
    nonisolated static func ringing(_ version: Int64) -> CallView {
        var v = Views.inbound(version)
        v.ring = 1
        return v
    }

    /// The put-through's view, ring 2.
    nonisolated static func screening(_ version: Int64) -> CallView {
        var v = ReplyTurnTests.screening(version)
        v.ring = 2
        return v
    }

    // MARK: - The requests name the ring

    func testAnswerAndDeclineNameTheRing() async {
        let answered = EngineRig()
        answered.push(ring: 1)
        await answered.settle()
        answered.backend.onAnswer = { id in Views.answer(id) }
        answered.engine.answer()
        await answered.settle()
        XCTAssertEqual(answered.backend.rings, ["answer 1"])
        XCTAssertEqual(answered.sip.joins.count, 1)

        let declined = EngineRig()
        declined.push(ring: 1)
        await declined.settle()
        declined.engine.end()
        await declined.settle()
        XCTAssertEqual(declined.backend.rings, ["decline 1"])
    }

    /// A ring rung from the stream's view keeps the view's number.
    func testARingFromTheStreamKeepsTheViewsRing() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        await r.emit(Self.ringing(1))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["decline 1"])
    }

    /// A Link before rings sends none: nothing is named, and the bodies stay `{}`.
    func testWithoutARingNothingIsNamed() async {
        let r = EngineRig()
        r.push()
        await r.settle()
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["answer -"])

        let sent = EngineRig()
        sent.engine.declineSendsToAssistant = { true }
        sent.backend.onAssistant = { _, _ in throw APIError(httpStatus: 409, code: "invalid_call_state") }
        sent.push()
        await sent.settle()
        sent.engine.end()
        await sent.settle()
        XCTAssertEqual(sent.backend.rings, ["assistant -", "decline -"], "a refusal without a ring declines, as before")
    }

    /// Decline sends ring 1 to the assistant; a refusal then declines ring 1.
    func testTheHandOffAndItsDeclineNameTheRing() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        r.backend.onAssistant = { _, _ in throw APIError(httpStatus: 503, code: "assistant_unavailable") }
        r.push(ring: 1)
        await r.settle()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["assistant 1", "decline 1"])
    }

    /// Link refuses the hand-off of ring 1 as that ring is over (`409 invalid_call_state`): the
    /// reply is dropped and nothing is declined, with or without the ring.
    func testAHandOffForARingThatIsOverDeclinesNothing() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        r.backend.onAssistant = { _, _ in throw APIError(httpStatus: 409, code: "invalid_call_state") }
        r.push(ring: 1)
        await r.settle()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["assistant 1"])
        XCTAssertTrue(r.logs.all.contains("assistant call=\(Views.id) ring 1 is over; not declining"))
    }

    // MARK: - Each ring its own number

    /// The put-through rings with ring 2, by push or by view: its Answer names 2. A late Answer
    /// on the first ring's CallKit call names nothing, as it acts on nothing.
    func testThePutThroughNamesItsOwnRing() async {
        for byPush in [true, false] {
            let r = EngineRig()
            r.push(ring: 1)
            await r.settle()
            if byPush {
                r.push(expiresIn: 20, screened: true, ring: 2)
            } else {
                r.backend.emit(.call(Self.screening(3)))
            }
            await r.settle()
            XCTAssertEqual(r.engine.call?.screened, true, "byPush: \(byPush)")
            r.backend.onAnswer = { id in Views.answer(id) }
            let late = await r.engine.performAnswer(r.uuid)
            XCTAssertFalse(late)
            r.engine.answer()
            await r.settle()
            XCTAssertEqual(r.backend.rings, ["answer 2"], "byPush: \(byPush)")
            XCTAssertEqual(r.sip.joins.count, 1)
        }
    }

    /// The first ring answered; the put-through's view (ring 2) comes before Link took the
    /// Answer, which named ring 1, so Link refuses it (`409 invalid_call_state`). The refusal is
    /// dropped, the Answer is never sent again (with or without the ring), and the put-through
    /// rings on and is answered as ring 2.
    func testAStaleRingsRefusalIsDroppedAndNeverSentAgain() async {
        let r = EngineRig()
        r.push(ring: 1)
        await r.settle()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "invalid_call_state")
        }
        r.engine.answer()
        await yields()
        XCTAssertEqual(r.engine.call?.phase, .answering)
        r.backend.emit(.call(Self.screening(3)))
        await yields()
        XCTAssertEqual(r.engine.call?.screened, true)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["answer 1"])
        XCTAssertEqual(r.backend.count("call"), 0, "no read for a ring that is over here")
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)

        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["answer 1", "answer 2"])
        XCTAssertEqual(r.sip.joins.count, 1)
    }

    /// An Answer that didn't reach Link is tried again for the same ring, never without it.
    func testARetryNamesTheSameRing() async {
        let r = EngineRig()
        r.push(ring: 1)
        await r.settle()
        let tries = LogLines()
        r.backend.onAnswer = { id in
            tries.add("try")
            if tries.all.count == 1 { throw TransportError.unreachable("down") }
            return Views.answer(id)
        }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["answer 1", "answer 1"])
        XCTAssertEqual(r.sip.joins.count, 1)
    }

    // MARK: - A late push or view of an older ring

    private var screenedUUID: UUID { ScreenedRing.uuid(UUID(uuidString: Views.id)!) }

    /// The first ring's push comes late, while the put-through (ring 2) rings: it is reported under
    /// its own CallKit id before the handler returns, and ended at once. The put-through carries on.
    func testALateFirstRingPushDuringThePutThroughIsEndedAtOnce() async {
        let r = EngineRig()
        r.push(expiresIn: 20, screened: true, ring: 2)
        await r.settle()
        XCTAssertEqual(r.engine.call?.screened, true)
        r.push(ring: 1)
        XCTAssertEqual(r.completions, 2)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID, r.uuid])
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertTrue(r.backend.rings.isEmpty)
        XCTAssertTrue(r.logs.all.contains("push call=\(Views.id) ring 1 is older than ring 2; not rung"))

        await r.emit(Self.screening(3))
        XCTAssertEqual(r.system.updates.last?.id, screenedUUID, "CallKit still hears of the put-through")
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["answer 2"])
        XCTAssertEqual(r.sip.joins.count, 1)
    }

    /// The first ring's push comes after the put-through went from the screen: it never rings.
    func testALateFirstRingPushAfterThePutThroughNeverRings() async {
        let r = EngineRig()
        r.push(expiresIn: 20, screened: true, ring: 2)
        await r.settle()
        await r.advance(20 + CallEngine.endShown)
        XCTAssertNil(r.engine.call, "back to the assistant, gone from the screen")
        r.push(ring: 1)
        await r.settle()
        XCTAssertEqual(r.completions, 2)
        XCTAssertNil(r.engine.call)
        XCTAssertEqual(r.system.ended.map(\.id), [screenedUUID, r.uuid])
        XCTAssertTrue(r.notices.missed.isEmpty)
    }

    /// The first ring's view comes after the put-through's push (its own push was lost): it is
    /// older than ring 2, so it never rings, whatever its version.
    func testALateViewOfTheFirstRingNeverRings() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.push(expiresIn: 20, screened: true, ring: 2)
        await r.settle()
        r.engine.end()
        await r.settle()
        await r.advance(CallEngine.endShown)
        XCTAssertNil(r.engine.call)
        XCTAssertEqual(r.backend.rings, ["decline 2"])
        await r.emit(Self.ringing(1))
        XCTAssertNil(r.engine.call)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID])
    }

    /// Without rings (a Link before them), a late first push during the put-through goes by
    /// `screened`, as before: reported again under the put-through's CallKit id, nothing ended.
    func testWithoutRingsALateFirstPushIsAsBefore() async {
        let r = EngineRig()
        HandoffViews.screenedPush(r)
        await r.settle()
        r.push()
        await r.settle()
        XCTAssertEqual(r.completions, 2)
        XCTAssertEqual(r.system.reported.map(\.id), [screenedUUID, screenedUUID])
        XCTAssertTrue(r.system.ended.isEmpty)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }

    // MARK: - An end is for the whole call

    /// After a restart Link ends every ringing call at the version it had saved plus one, with
    /// the ring it had saved: maybe the first ring, at a version this phone saw already for the
    /// put-through. That end still ends the put-through, ringing or answered: an ended call is
    /// over, whatever ring it names. An end older by version than the newest view came late, and
    /// changes nothing.
    func testAnEndedViewEndsThePutThroughWhateverItsRing() async {
        func ended(_ version: Int64) -> CallView {
            var v = Views.inbound(version, state: "ended", device: "cleared", reason: "service_restart")
            v.ring = 1
            return v
        }
        for seen in ["push", "view", "answer"] {
            let r = EngineRig()
            r.push(expiresIn: 20, screened: true, ring: 2)
            await r.settle()
            let version: Int64
            switch seen {
            case "view":
                await r.emit(Self.screening(3))
                await r.emit(ended(2))
                XCTAssertEqual(r.engine.call?.phase, .ringing, "older by version: late")
                version = 3
            case "answer":
                r.backend.onAnswer = { id in Views.answer(id) }
                r.engine.answer()
                await r.settle()
                XCTAssertEqual(r.backend.rings, ["answer 2"])
                version = 2
            default:
                version = 2
            }
            await r.emit(ended(version))
            XCTAssertEqual(r.engine.call?.phase, .ended, "seen: \(seen)")
            XCTAssertEqual(r.system.ended.map(\.id), [screenedUUID], "seen: \(seen)")
            XCTAssertEqual(r.system.ended.map(\.reason), [.remoteEnded], "seen: \(seen)")
        }
    }

    // MARK: - A refusal for a ring that is over reads the call

    /// Without the stream, Decline names ring 1 while Link is on ring 2 already (the put-through's
    /// push was lost). Link refuses it (`409 invalid_call_state`), so the call is read once and the
    /// put-through rings here. The same for the send to the assistant, and for the Decline after
    /// a failed send. A read that shows no ring for this phone rings nothing.
    func testARefusalForARingThatIsOverReadsTheCall() async {
        let stale = APIError(httpStatus: 409, code: "invalid_call_state")
        for path in ["decline", "assistant", "fallback"] {
            for putThrough in [true, false] {
                let r = EngineRig()
                r.engine.declineSendsToAssistant = { path != "decline" }
                r.push(ring: 1)
                await r.settle()
                r.backend.streamConnects = false
                r.backend.dropStream()
                await r.settle()
                r.backend.onDecline = { _ in throw stale }
                r.backend.onAssistant = { _, _ in throw path == "assistant" ? stale : APIError(httpStatus: 503, code: "assistant_unavailable") }
                var with = HandoffViews.withAssistant(4)
                with.ring = 1
                r.backend.onCall = { [with] _ in putThrough ? Self.screening(4) : with }
                r.engine.end()
                await r.settle()
                let label = "\(path), put through: \(putThrough)"
                XCTAssertEqual(r.backend.rings, ["decline": ["decline 1"], "assistant": ["assistant 1"], "fallback": ["assistant 1", "decline 1"]][path], label)
                XCTAssertEqual(r.backend.count("call"), 1, label)
                if putThrough {
                    XCTAssertEqual(r.engine.call?.phase, .ringing, label)
                    XCTAssertEqual(r.engine.call?.screened, true, label)
                    XCTAssertEqual(r.system.reported.last?.id, screenedUUID, label)
                } else {
                    XCTAssertEqual(r.engine.call?.phase, .ended, label)
                    XCTAssertEqual(r.system.reported.map(\.id), [r.uuid], label)
                }
            }
        }
    }

    // MARK: - The number from either source of the same ring

    /// The first ring rang for a push without a number, then its view has one (or the reverse:
    /// a view without a number, then the push with one): Decline names it.
    func testTheRingTakesItsNumberFromEitherSource() async {
        let pushFirst = EngineRig()
        pushFirst.push()
        await pushFirst.settle()
        await pushFirst.emit(Self.ringing(2))
        pushFirst.engine.end()
        await pushFirst.settle()
        XCTAssertEqual(pushFirst.backend.rings, ["decline 1"])

        let viewFirst = EngineRig()
        viewFirst.engine.setForeground(true)
        await viewFirst.settle()
        await viewFirst.emit(Views.inbound(1))
        XCTAssertEqual(viewFirst.engine.call?.phase, .ringing)
        viewFirst.push(ring: 1)
        await viewFirst.settle()
        XCTAssertEqual(viewFirst.system.reported.map(\.id), [viewFirst.uuid, viewFirst.uuid], "the same ring, reported again")
        viewFirst.engine.end()
        await viewFirst.settle()
        XCTAssertEqual(viewFirst.backend.rings, ["decline 1"])

        // The put-through from a push without a number: its view's 2.
        let screened = EngineRig()
        HandoffViews.screenedPush(screened)
        await screened.settle()
        await screened.emit(Self.screening(4))
        screened.backend.onAnswer = { id in Views.answer(id) }
        screened.engine.answer()
        await screened.settle()
        XCTAssertEqual(screened.backend.rings, ["answer 2"])
    }

    /// Never another ring's number: the put-through without a number keeps none when the first
    /// ring's push (ring 1) comes late.
    func testTheRingNeverTakesAnotherRingsNumber() async {
        let r = EngineRig()
        HandoffViews.screenedPush(r)
        await r.settle()
        r.push(ring: 1)
        await r.settle()
        XCTAssertEqual(r.engine.call?.screened, true)
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.backend.rings, ["decline -"])
    }
}
