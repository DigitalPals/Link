import Foundation
import XCTest
@testable import LinkKit

/// One engine with fake SIP, CallKit, clock and call service.
@MainActor
final class EngineRig {
    let clock = FakeClock()
    let sip = FakeSip()
    let system = FakeSystem()
    let notices = FakeNotices()
    let backend = FakeBackend()
    let listener = FakeListener()
    let logs = LogLines()
    /// Unenrolled (or the Keychain locked): the engine has no backend.
    final class Flag { var on = true }
    let enrolledFlag = Flag()
    var enrolled: Bool {
        get { enrolledFlag.on }
        set { enrolledFlag.on = newValue }
    }
    var completions = 0
    let engine: CallEngine

    init() {
        let backend = self.backend, flag = enrolledFlag, logs = self.logs
        engine = CallEngine(
            backend: { flag.on ? backend : nil },
            sip: sip, system: system, notices: notices, clock: clock, log: { logs.add($0) }
        )
        engine.listener = listener
        system.engine = engine
    }

    var uuid: UUID { UUID(uuidString: Views.id)! }

    /// A VoIP push; `ring` and `screened` as a server with rings sends them (contract 4.2).
    func push(_ id: String = Views.id, expiresIn: TimeInterval = 60, screened: Bool = false, ring: Int? = nil) {
        let p = VoIPPush(callId: id, expiresAt: clock.now.addingTimeInterval(expiresIn), sentAt: clock.now, screened: screened, ring: ring)
        engine.receivePush(.ok(p)) { [unowned self] in
            self.completions += 1
        }
    }

    func settle() async {
        for _ in 0..<3 {
            for _ in 0..<50 { await Task.yield() }
            await engine.settle()
        }
    }

    /// Moves virtual time on, firing timers in order and letting each one's work finish.
    func advance(_ seconds: TimeInterval) async {
        let end = clock.now.addingTimeInterval(seconds)
        await settle()
        while clock.fireNext(until: end) { await settle() }
        clock.now = end
        await settle()
    }

    func emit(_ v: CallView) async {
        backend.emit(.call(v))
        await settle()
    }

    /// Ringing for a push, the caller known from the stream's hello.
    func ringing() async {
        push()
        await settle()
        backend.emit(.hello(HelloEvent(deviceId: backend.deviceId, serverTime: Views.created, activeCalls: [Views.inbound(1)])))
        await settle()
    }

    /// An answered, connected incoming call.
    func connected(codec: String = "G722") async {
        await ringing()
        backend.onAnswer = { id in Views.answer(id) }
        engine.answer()
        await settle()
        sip.state(.connected, codec: codec, routes: [AudioRoute(id: "earpiece", type: .earpiece, name: "iPhone"), AudioRoute(id: "speaker", type: .speaker, name: "Speaker")])
        await settle()
    }
}

@MainActor
final class CallEngineTests: XCTestCase {
    // MARK: Incoming

    func testPushIsReportedToCallKitBeforeTheHandlerReturns() async {
        let r = EngineRig()
        var outcomes: [ReportOutcome] = []
        r.engine.onRingTiming = { push, _, outcome, ms in
            XCTAssertTrue(push)
            XCTAssertGreaterThanOrEqual(ms, 0)
            outcomes.append(outcome)
        }
        r.push()
        // No await between the push and these checks: PushKit requires the report right away.
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.reported.first?.caller, "Link")
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(outcomes, [.shown])
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertTrue(r.system.ended.isEmpty)
    }

    func testRingReportsKeepRefusalAndPutThroughSeparate() async {
        let r = EngineRig()
        r.system.outcome = .doNotDisturb
        r.push(ring: 1)
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.engine.call?.phase, .ended)
        await r.settle()
        r.system.outcome = .shown
        r.push(screened: true, ring: 2)
        await r.settle()
        let reports = r.backend.ringReports
        XCTAssertTrue(reports.allSatisfy { $0.0 == Views.id && $0.1.source == "push" })
        XCTAssertEqual(reports.filter { $0.1.ring == 1 }.map { $0.1.event }.sorted(), ["callkit_dnd", "received"])
        XCTAssertEqual(reports.filter { $0.1.ring == 2 }.map { $0.1.event }.sorted(), ["callkit_shown", "received"])
    }

    func testViewBeforePushRecordsBothSources() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        var view = Views.inbound(1)
        view.ring = 1
        await r.emit(view)
        r.push(ring: 1)
        await r.settle()
        let reports = r.backend.ringReports.map { $0.1 }
        XCTAssertEqual(reports.filter { $0.event == "received" }.map { $0.source }.sorted(), ["push", "view"])
        XCTAssertTrue(reports.contains { $0.source == "view" && $0.event == "callkit_shown" })
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }

    func testExpiredRingReportsNoPresentation() async {
        let r = EngineRig()
        r.push(expiresIn: -10, ring: 1)
        await r.settle()
        XCTAssertEqual(r.backend.ringReports.map { $0.1.event }.sorted(), ["expired", "received"])
        XCTAssertNil(r.engine.call)
    }

    func testPushRingsOnceAndLearnsTheNumberFromHello() async {
        let r = EngineRig()
        await r.ringing()
        XCTAssertEqual(r.backend.opened, 1, "the stream opens as soon as the call is reported")
        XCTAssertEqual(r.engine.call?.number, "+31201234567")
        XCTAssertEqual(r.engine.call?.callerTitle, "020 123 4567")
        XCTAssertEqual(r.system.updates.last?.caller, "020 123 4567")
        XCTAssertEqual(r.system.updates.last?.handle, "+31201234567")
        // A repeat of the push for the call on screen is reported again (CallKit answers
        // callUUIDAlreadyExists) and changes nothing.
        r.push()
        await r.settle()
        XCTAssertEqual(r.system.reported.count, 2)
        XCTAssertEqual(r.completions, 2)
        XCTAssertTrue(r.system.ended.isEmpty)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }

    func testWithheldCaller() async {
        let r = EngineRig()
        r.push()
        await r.settle()
        await r.emit(Views.inbound(1, number: nil, presentation: "restricted"))
        XCTAssertEqual(r.engine.call?.callerTitle, "Withheld number")
        XCTAssertEqual(r.system.updates.last?.caller, "Withheld number")
        XCTAssertNil(r.system.updates.last?.handle)
    }

    /// Unavailable isn't withheld: "Unknown number", told to CallKit once.
    func testUnavailableCaller() async {
        let r = EngineRig()
        r.push()
        await r.settle()
        await r.emit(Views.inbound(1, number: nil, presentation: "unavailable"))
        XCTAssertEqual(r.engine.call?.callerTitle, "Unknown number")
        XCTAssertEqual(r.engine.call?.withheld, false)
        XCTAssertEqual(r.system.updates.map(\.caller), ["Unknown number"])
        XCTAssertNil(r.system.updates.last?.handle)
        await r.emit(Views.inbound(2, number: nil, presentation: "unavailable"))
        XCTAssertEqual(r.system.updates.count, 1, "the label didn't change")
    }

    func testAnswerJoinsOverSipAndConnects() async {
        let r = EngineRig()
        await r.ringing()
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.system.answerResults, [true])
        XCTAssertEqual(r.engine.call?.phase, .answering)
        XCTAssertEqual(r.sip.joins.count, 1)
        XCTAssertEqual(r.sip.joins.first?.ext, "attach0f1e2d3c4b5a69788796a5b4c3d2e1f0")
        XCTAssertEqual(r.sip.joins.first?.callId, Views.id)
        XCTAssertEqual(r.sip.joins.first?.deadline, r.clock.now.addingTimeInterval(CallEngine.joinInbound))
        XCTAssertEqual(r.sip.joins.first?.config.host, "10.42.0.40")

        r.sip.state(.connected, codec: "G722")
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .connected)
        XCTAssertEqual(r.engine.call?.codec, "HD voice · G.722")
        XCTAssertEqual(r.engine.call?.connectedAt, r.clock.now)
        XCTAssertTrue(r.system.connected.isEmpty, "only outgoing calls report connected")
        // The ring deadline no longer applies once answered.
        await r.advance(120)
        XCTAssertEqual(r.engine.call?.phase, .connected)
    }

    func testAnsweredElsewhereOnAnswer() async {
        let r = EngineRig()
        await r.ringing()
        r.backend.onAnswer = { _ in throw APIError(httpStatus: 409, code: "call_answered_elsewhere") }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.system.answerResults, [false], "CallKit's answer action fails")
        XCTAssertEqual(r.engine.call?.end?.title, "Answered on another phone")
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertTrue(r.notices.missed.isEmpty)
        XCTAssertTrue(r.sip.joins.isEmpty)
    }

    func testAnsweredElsewhereFromTheStream() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Views.inbound(2, state: "answering", device: "answered_elsewhere"))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.engine.call?.end?.title, "Answered on another phone")
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertTrue(r.notices.missed.isEmpty)
        await r.advance(CallEngine.endShown)
        XCTAssertNil(r.engine.call)
        XCTAssertEqual(r.listener.finished, 1)
        XCTAssertEqual(r.sip.resets, 1)
    }

    func testCallerHangingUpStopsRingingAndPostsMissed() async {
        let r = EngineRig()
        await r.ringing()
        // An older view arriving late changes nothing.
        await r.emit(Views.inbound(1))
        await r.emit(Views.inbound(3, state: "ended", device: "cleared", reason: "caller_cancelled"))
        XCTAssertEqual(r.engine.call?.end, CallEnd("Missed call", "the caller hung up", missed: true))
        XCTAssertEqual(r.system.ended.map(\.reason), [.remoteEnded])
        XCTAssertEqual(r.notices.missed.map(\.number), ["+31201234567"])
    }

    func testDeclinedOnTheOtherPhone() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Views.inbound(2, state: "ended", device: "cleared", reason: "declined"))
        XCTAssertEqual(r.system.ended.map(\.reason), [.remoteEnded])
        let r2 = EngineRig()
        await r2.ringing()
        await r2.emit(Views.inbound(2, device: "declined"))
        XCTAssertEqual(r2.system.ended.map(\.reason), [.declinedElsewhere])
    }

    func testRingDeadlineEndsAsMissed() async {
        let r = EngineRig()
        await r.ringing()
        await r.advance(59)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        await r.advance(1)
        XCTAssertEqual(r.engine.call?.end, CallRules.ringTimeout)
        XCTAssertEqual(r.system.ended.map(\.reason), [.unanswered])
        XCTAssertEqual(r.notices.missed.count, 1)
    }

    func testStaleRepeatedUnenrolledAndUnusablePushesAreReportedAndEnded() async {
        // Expired before it arrived.
        let expired = EngineRig()
        expired.push(expiresIn: 0)
        XCTAssertEqual(expired.system.reported.count, 1)
        XCTAssertEqual(expired.system.ended.map(\.reason), [.unanswered])
        XCTAssertNil(expired.engine.call)

        // Not enrolled (or the Keychain is still locked after a restart).
        let unenrolled = EngineRig()
        unenrolled.enrolled = false
        unenrolled.push()
        XCTAssertEqual(unenrolled.system.ended.map(\.reason), [.failed])
        XCTAssertNil(unenrolled.engine.call)

        // Unusable payload: reported under its call id, ended at once.
        let unusable = EngineRig()
        var done = false
        unusable.engine.receivePush(.unusable(uuid: unusable.uuid)) { done = true }
        XCTAssertTrue(done)
        XCTAssertEqual(unusable.system.reported.map(\.id), [unusable.uuid])
        XCTAssertEqual(unusable.system.ended.map(\.reason), [.failed])

        // A push for a call that already rang and ended here.
        let repeated = EngineRig()
        await repeated.ringing()
        await repeated.emit(Views.inbound(3, state: "ended", device: "cleared", reason: "caller_cancelled"))
        await repeated.advance(CallEngine.endShown)
        XCTAssertNil(repeated.engine.call)
        repeated.push()
        XCTAssertEqual(repeated.system.reported.count, 2)
        XCTAssertEqual(repeated.system.ended.map(\.reason), [.remoteEnded, .remoteEnded])
        XCTAssertNil(repeated.engine.call)
        XCTAssertEqual(repeated.completions, 2)
    }

    func testDedupeSurvivesARestart() async {
        // The app relaunched: the engine starts from the saved snapshot.
        let r2 = EngineRig()
        var restored = PushDedupe()
        restored.restore([PushDedupe.key(callId: Views.id): r2.clock.now.addingTimeInterval(-30)], now: r2.clock.now)
        let engine = CallEngine(backend: { r2.backend }, sip: r2.sip, system: r2.system, notices: r2.notices, clock: r2.clock, dedupe: restored)
        engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r2.clock.now.addingTimeInterval(60), sentAt: nil))) {}
        XCTAssertEqual(r2.system.ended.map(\.reason), [.remoteEnded])
        XCTAssertNil(engine.call)
    }

    func testDedupeIsSaved() async {
        let clock = FakeClock()
        var saved: [String: Date] = [:]
        let sip = FakeSip(), system = FakeSystem(), backend = FakeBackend()
        let engine = CallEngine(backend: { backend }, sip: sip, system: system, notices: FakeNotices(), clock: clock, saveDedupe: { saved = $0 })
        engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: clock.now.addingTimeInterval(60), sentAt: nil))) {}
        XCTAssertEqual(Array(saved.keys), [PushDedupe.key(callId: Views.id)])
    }

    func testCallKitRefusingTheCallStopsFollowingItQuietly() async {
        let r = EngineRig()
        r.system.outcome = .refused
        var outcomes: [ReportOutcome] = []
        r.engine.onRingTiming = { _, _, result, _ in outcomes.append(result) }
        r.push()
        await r.settle()
        XCTAssertEqual(outcomes, [.refused])
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertTrue(r.system.ended.isEmpty)
        XCTAssertEqual(r.backend.count("decline"), 0, "the other phone keeps ringing")
        XCTAssertTrue(r.notices.missed.isEmpty)
        XCTAssertTrue(r.sip.warmUps.isEmpty, "nothing rings, so SIP isn't readied")
    }

    func testSipWarmsUpOnceCallKitShowsTheCall() async {
        let r = EngineRig()
        await r.ringing()
        XCTAssertEqual(r.sip.warmUps.count, 1, "readied while the call rings")
        XCTAssertEqual(r.sip.warmUps.first?.host, "10.42.0.40")
        XCTAssertTrue(r.sip.joins.isEmpty, "warming up joins nothing")
        // The caller hangs up: the warm stack goes with the call.
        await r.emit(Views.inbound(2, state: "ended", device: "cleared", reason: "caller_cancelled"))
        XCTAssertEqual(r.sip.resets, 0)
        await r.advance(CallEngine.endShown)
        XCTAssertEqual(r.sip.resets, 1)
        XCTAssertEqual(r.sip.warmUps.count, 1)
    }

    func testSipWarmsUpWhenPlacing() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onPlace = { _, _ in
            await gate.wait()
            return Views.placed()
        }
        XCTAssertNil(r.engine.place("020 123 4567"))
        XCTAssertTrue(r.sip.warmUps.isEmpty, "the tap returns before SIP warms up")
        while r.backend.count("place") == 0 || r.sip.warmUps.isEmpty { await Task.yield() }
        XCTAssertEqual(r.sip.warmUps.count, 1, "readied while the call service answers")
        XCTAssertTrue(r.sip.joins.isEmpty)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.sip.joins.count, 1)
        XCTAssertEqual(r.sip.warmUps.count, 1)
    }

    func testSipStaysColdWithoutABackend() async {
        let r = EngineRig()
        r.enrolled = false
        XCTAssertNotNil(r.engine.place("020 123 4567"))
        r.push()
        await r.settle()
        XCTAssertTrue(r.sip.warmUps.isEmpty)
    }

    func testPollsWhileTheStreamIsDown() async {
        let r = EngineRig()
        r.backend.streamConnects = false
        r.backend.onCall = { _ in Views.inbound(1) }
        r.push()
        await r.settle()
        XCTAssertNil(r.engine.call?.number)
        await r.advance(CallEngine.firstPoll)
        XCTAssertEqual(r.engine.call?.number, "+31201234567")
        r.backend.onCall = { _ in Views.inbound(2, state: "answering", device: "answered_elsewhere") }
        await r.advance(CallEngine.pollEvery)
        XCTAssertEqual(r.engine.call?.end?.title, "Answered on another phone")
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertGreaterThan(r.backend.opened, 1, "the stream is retried with backoff")
    }

    func testStreamReconnectsAndHelloResynchronises() async {
        let r = EngineRig()
        await r.ringing()
        r.backend.onCall = { _ in Views.inbound(4, state: "ended", device: "cleared", reason: "caller_cancelled") }
        r.backend.dropStream()
        await r.settle()
        await r.advance(1)
        XCTAssertEqual(r.backend.opened, 2)
        // The new stream's hello no longer lists the call: the engine asks for it.
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [])))
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Missed call")
    }

    func testDeclineOnlineAndSilenceOffline() async {
        let r = EngineRig()
        await r.ringing()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Declined")
        XCTAssertEqual(r.backend.count("decline"), 1)
        XCTAssertTrue(r.system.ended.isEmpty, "CallKit ended it itself")

        let off = EngineRig()
        off.backend.streamConnects = false
        off.push()
        await off.settle()
        await off.advance(CallEngine.firstPoll)
        XCTAssertEqual(off.engine.call?.serverReachable, false)
        off.engine.end()
        await off.settle()
        XCTAssertEqual(off.engine.call?.end?.title, "Silenced")
        XCTAssertEqual(off.backend.count("decline"), 0, "offline silence must not tell the server to decline")
    }

    func testAnswerOutOfReachEndsAfterTwoTries() async {
        let r = EngineRig()
        await r.ringing()
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.count("answer"), 2)
        XCTAssertEqual(r.system.answerResults, [false])
        XCTAssertEqual(r.engine.call?.end, CallEnd("Couldn't answer", "The Link server is out of reach"))
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])
    }

    func testUnauthorizedSignsOut() async {
        let r = EngineRig()
        await r.ringing()
        r.backend.onAnswer = { _ in throw APIError(httpStatus: 401, code: "unauthorized") }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.listener.unauthorizedCount, 1)
        XCTAssertEqual(r.engine.call?.end?.title, "This phone was signed out")

        let s = EngineRig()
        s.backend.streamConnects = false
        s.backend.streamError = APIError(httpStatus: 401, code: "unauthorized")
        s.push()
        await s.settle()
        XCTAssertEqual(s.listener.unauthorizedCount, 1)
        XCTAssertEqual(s.engine.call?.phase, .ended)
    }

    func testTheAppsButtonsWorkWhenCallKitRefusesTheTransaction() async {
        let r = EngineRig()
        await r.ringing()
        r.system.accepts = false
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.sip.joins.count, 1)
        r.sip.state(.connected)
        await r.settle()
        r.engine.setMuted(true)
        await r.settle()
        XCTAssertEqual(r.engine.call?.muted, true)
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.sip.hangups, 1)
    }

    func testARingingEventWithoutPushRingsWhileTheAppIsOpen() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        XCTAssertEqual(r.backend.opened, 1)
        await r.emit(Views.inbound(1))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.reported.first?.caller, "020 123 4567")
        XCTAssertEqual(r.system.reported.first?.handle, "+31201234567")
        XCTAssertTrue(r.system.updates.isEmpty, "reported with its caller: nothing to update")
        XCTAssertEqual(r.engine.call?.numberLoaded, true)
        // Its push arriving later is a repeat for the call on screen.
        r.push()
        await r.settle()
        XCTAssertEqual(r.system.reported.count, 2)
        XCTAssertTrue(r.system.ended.isEmpty)
        // Going to the background keeps the stream while the call rings.
        r.engine.setForeground(false)
        await r.settle()
        await r.emit(Views.inbound(2, state: "ended", device: "cleared", reason: "caller_cancelled"))
        XCTAssertEqual(r.engine.call?.phase, .ended)
    }

    /// The stream's call before its push: reported with the caller the view gives (withheld
    /// too), and the contact's name looked up after the report, never an update before it.
    func testARingingEventIsReportedWithItsCaller() async {
        let withheld = EngineRig()
        withheld.engine.setForeground(true)
        await withheld.settle()
        await withheld.emit(Views.inbound(1, number: nil, presentation: "restricted"))
        XCTAssertEqual(withheld.system.reported.first?.caller, "Withheld number")
        XCTAssertNil(withheld.system.reported.first?.handle)
        XCTAssertTrue(withheld.system.updates.isEmpty)

        let unavailable = EngineRig()
        unavailable.engine.setForeground(true)
        await unavailable.settle()
        await unavailable.emit(Views.inbound(1, number: nil, presentation: "unavailable"))
        XCTAssertEqual(unavailable.system.reported.first?.caller, "Unknown number")
        XCTAssertEqual(unavailable.engine.call?.withheld, false)
        XCTAssertTrue(unavailable.system.updates.isEmpty)

        let r = EngineRig()
        var lookups: [String] = []
        r.engine.contactLookup = { number in
            lookups.append(number)
            return ContactMatch(name: "Huisarts De Linde", label: "Work")
        }
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.call(Views.inbound(1)))
        await r.settle()
        XCTAssertEqual(r.system.reported.first?.caller, "020 123 4567")
        XCTAssertEqual(lookups, ["+31201234567"])
        XCTAssertEqual(r.system.updates.map(\.caller), ["Huisarts De Linde"])
        XCTAssertEqual(r.system.unreportedUpdates, 0)
    }

    func testDeviceEventsReachTheListener() async throws {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        let device = try LinkJSON.decode(DeviceView.self, from: try Repo.fixture("device_view.json"))
        r.backend.emit(.device(device))
        await r.settle()
        XCTAssertEqual(r.listener.devices, [device])
    }

    // MARK: Outgoing

    func testLocalRefusalsNeverReachTheServer() async {
        let r = EngineRig()
        XCTAssertEqual(r.engine.place("112"), NumberRefusal.emergency.message)
        XCTAssertEqual(r.engine.place("0900 1234567"), NumberRefusal.premium.message)
        XCTAssertEqual(r.engine.place("+49 30 123456"), NumberRefusal.international.message)
        await r.settle()
        XCTAssertEqual(r.backend.count("place"), 0)
        XCTAssertNil(r.engine.call)
        r.enrolled = false
        XCTAssertEqual(r.engine.place("020 123 4567"), "This phone isn't enrolled.")
    }

    func testPlacesJoinsAndConnects() async {
        let r = EngineRig()
        r.backend.onPlace = { _, _ in Views.placed() }
        XCTAssertNil(r.engine.place("020 123 4567"))
        XCTAssertEqual(r.engine.call?.phase, .calling)
        XCTAssertEqual(r.engine.call?.number, "+31201234567")
        await r.settle()
        XCTAssertEqual(r.backend.log.first, "place 020 123 4567", "sent as dialled")
        XCTAssertNotNil(UUID(uuidString: r.backend.keys.first ?? ""))
        XCTAssertEqual(r.backend.keys.first, r.backend.keys.first?.lowercased())
        let uuid = UUID(uuidString: Views.other)!
        XCTAssertEqual(r.engine.call?.callId, Views.other)
        XCTAssertEqual(r.system.started.map(\.id), [uuid])
        XCTAssertEqual(r.system.started.first?.caller, "020 123 4567")
        XCTAssertEqual(r.system.started.first?.handle, "+31201234567")
        XCTAssertEqual(r.system.connecting, [uuid])
        XCTAssertEqual(r.sip.joins.first?.ext, "attach99887766554433221100ffeeddccbbaa")
        XCTAssertEqual(r.sip.joins.first?.deadline, r.clock.now.addingTimeInterval(CallEngine.joinOutbound))
        r.sip.state(.ringing)
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .calling)
        r.sip.state(.connected, codec: "PCMA")
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .connected)
        XCTAssertEqual(r.engine.call?.codec, "G.711")
        XCTAssertEqual(r.system.connected, [uuid])
    }

    func testNetworkRetriesReuseTheIdempotencyKey() async {
        let r = EngineRig()
        r.engine.place("020 123 4567")
        await r.settle()
        await r.advance(1)
        await r.advance(2)
        XCTAssertEqual(r.backend.keys.count, 3)
        XCTAssertEqual(Set(r.backend.keys).count, 1)
        XCTAssertEqual(r.engine.call?.end, CallEnd("Couldn't place the call", "The Link server is out of reach"))
        XCTAssertTrue(r.system.started.isEmpty)
        // A new tap is a new call: a new key.
        await r.advance(CallEngine.endShown)
        r.backend.onPlace = { _, _ in Views.placed() }
        r.engine.place("020 123 4567")
        await r.settle()
        XCTAssertEqual(Set(r.backend.keys).count, 2)
    }

    func testPlaceErrorsReadLikeTheDesign() async {
        let cases: [(APIError, String)] = [
            (APIError(httpStatus: 422, code: "number_premium_blocked"), NumberRefusal.premium.message),
            (APIError(httpStatus: 409, code: "line_busy"), "Another call is using the line."),
            (APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 42), "Too many calls in a short time. Try again in 42 s."),
            (APIError(httpStatus: 503, code: "line_unavailable"), "The line isn't available right now."),
            (APIError(httpStatus: 403, code: "device_disabled"), "This phone is paused on the server."),
            (APIError(httpStatus: 500, code: "internal"), "Couldn't place the call"),
        ]
        for (error, text) in cases {
            let r = EngineRig()
            r.backend.onPlace = { _, _ in throw error }
            r.engine.place("020 123 4567")
            await r.settle()
            XCTAssertEqual(r.engine.call?.end?.title, text, error.code)
            XCTAssertTrue(r.system.started.isEmpty)
        }
    }

    func testHangupBeforeThePlaceAnswerEndsTheCallOnTheServer() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onPlace = { _, _ in await gate.wait(); return Views.placed() }
        r.engine.place("020 123 4567")
        await Task.yield()
        r.engine.end()
        XCTAssertEqual(r.engine.call?.end?.title, "Call ended")
        gate.release()
        await r.settle()
        XCTAssertEqual(r.backend.count("hangup \(Views.other)"), 1)
        XCTAssertTrue(r.system.started.isEmpty)
        XCTAssertTrue(r.sip.joins.isEmpty)
    }

    func testCallKitNotStartingTheCallHangsItUp() async {
        let r = EngineRig()
        r.system.accepts = false
        r.backend.onPlace = { _, _ in Views.placed() }
        r.engine.place("020 123 4567")
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallEnd("Couldn't place the call", "iOS didn't start it"))
        XCTAssertEqual(r.backend.count("hangup \(Views.other)"), 1)
        XCTAssertTrue(r.sip.joins.isEmpty)
    }

    // MARK: In call

    func testHangupSendsByeAndShowsTheDuration() async {
        let r = EngineRig()
        await r.connected()
        await r.advance(192)
        r.backend.onCall = { id in Views.inbound(5, state: "ended", device: "answered", reason: "completed", id: id) }
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.sip.hangups, 1)
        XCTAssertEqual(r.engine.call?.phase, .connected, "until the leg ends")
        r.sip.state(.ended)
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallEnd("Call ended", "03:12"))
        XCTAssertTrue(r.system.ended.isEmpty, "CallKit ended it itself")
    }

    func testHangupGuardEndsTheCallWhenTheLegHangs() async {
        let r = EngineRig()
        await r.connected()
        r.engine.end()
        await r.settle()
        await r.advance(CallEngine.hangupGuard)
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.backend.count("hangup \(Views.id)"), 1)
    }

    func testTheOtherSideHangingUp() async {
        let r = EngineRig()
        await r.connected()
        await r.advance(65)
        r.backend.onCall = { id in Views.inbound(5, state: "ended", device: "answered", reason: "completed", id: id) }
        r.sip.state(.ended)
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallEnd("Call ended", "01:05"))
        XCTAssertEqual(r.system.ended.map(\.reason), [.remoteEnded])
        XCTAssertTrue(r.notices.missed.isEmpty)
    }

    func testServerEndingTheCallHangsUpTheLeg() async {
        let r = EngineRig()
        await r.connected()
        await r.emit(Views.inbound(5, state: "ended", device: "answered", reason: "service_restart"))
        XCTAssertEqual(r.sip.hangups, 1)
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])
    }

    func testSipFailureEndsWithTheServersReason() async {
        let r = EngineRig()
        await r.ringing()
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        r.backend.onCall = { id in Views.inbound(4, state: "ended", device: "answered", reason: "answer_failed", id: id) }
        r.sip.state(.failed)
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Couldn't connect the call")
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])

        let out = EngineRig()
        out.backend.onPlace = { _, _ in Views.placed() }
        out.engine.place("020 123 4567")
        await out.settle()
        out.backend.onCall = { id in Views.outbound(3, state: "ended", reason: "remote_busy", id: id) }
        out.sip.state(.ended)
        await out.settle()
        XCTAssertEqual(out.engine.call?.end?.title, "Busy")
        XCTAssertEqual(out.system.ended.map(\.reason), [.remoteEnded])
    }

    func testSipFailureWithoutServerAnswerSaysCouldntConnect() async {
        let r = EngineRig()
        await r.ringing()
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        r.sip.state(.failed)
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Couldn't connect the call")
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])
        XCTAssertEqual(r.backend.count("hangup \(Views.id)"), 1)
    }

    func testMuteDtmfAndRoutes() async {
        let r = EngineRig()
        await r.connected()
        XCTAssertEqual(r.engine.call?.routes.map(\.id), ["earpiece", "speaker"])
        XCTAssertEqual(r.engine.call?.route?.id, "earpiece")
        r.engine.setMuted(true)
        await r.settle()
        XCTAssertEqual(r.sip.muted, [true])
        XCTAssertEqual(r.engine.call?.muted, true)
        r.engine.sendDtmf("5")
        r.engine.sendDtmf("#")
        await r.settle()
        XCTAssertEqual(r.sip.dtmf, "5#")
        XCTAssertEqual(r.engine.call?.dtmf, "5#")
        r.engine.selectRoute("speaker")
        XCTAssertEqual(r.sip.selected, ["speaker"])
        // A Bluetooth headset arriving shows up in the routes.
        var leg = r.sip.leg!
        leg.routes.append(AudioRoute(id: "bt", type: .bluetooth, name: "AirPods"))
        leg.route = leg.routes.last
        r.sip.set(leg)
        await r.settle()
        XCTAssertEqual(r.engine.call?.route?.type, .bluetooth)
        r.engine.audioSession(active: true)
        XCTAssertEqual(r.sip.audio, [true])
    }

    func testOneCallAtATime() async {
        let r = EngineRig()
        await r.connected()
        let other = UUID(uuidString: Views.other)!
        r.push(Views.other)
        XCTAssertEqual(r.system.reported.last?.id, other)
        XCTAssertEqual(r.system.ended.last?.id, other)
        XCTAssertEqual(r.system.ended.last?.reason, .failed)
        XCTAssertEqual(r.engine.call?.callId, Views.id)
        XCTAssertEqual(r.engine.call?.phase, .connected)
        XCTAssertEqual(r.engine.place("020 765 4321"), "Another call is using the line.")
    }

    func testCallKitResetEndsTheCall() async {
        let ringing = EngineRig()
        await ringing.ringing()
        ringing.engine.systemReset()
        await ringing.settle()
        XCTAssertEqual(ringing.engine.call?.phase, .ended)
        XCTAssertEqual(ringing.backend.count("decline"), 0)
        XCTAssertTrue(ringing.system.ended.isEmpty)

        let live = EngineRig()
        await live.connected()
        live.engine.systemReset()
        await live.settle()
        XCTAssertEqual(live.sip.hangups, 1)
        XCTAssertEqual(live.backend.count("hangup \(Views.id)"), 1)
        XCTAssertTrue(live.system.ended.isEmpty)
    }

    func testAnEndedCallIsReplacedByANewPush() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Views.inbound(3, state: "ended", device: "cleared", reason: "caller_cancelled"))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        r.push(Views.other)
        XCTAssertEqual(r.engine.call?.callId, Views.other)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        await r.advance(CallEngine.endShown)
        XCTAssertEqual(r.engine.call?.callId, Views.other, "the old call's end timer doesn't clear the new call")
    }

    func testPinMismatchStopsStreamRetryUntilExplicitRetry() async {
        let r = EngineRig()
        r.backend.streamConnects = false
        r.backend.streamError = TransportError.pinMismatch
        r.engine.setForeground(true)
        await r.settle()
        XCTAssertEqual(r.listener.pinMismatchCount, 1)
        XCTAssertEqual(r.backend.opened, 1)
        await r.advance(30)
        XCTAssertEqual(r.backend.opened, 1, "stream must not auto-retry while server key is mismatched")
        r.backend.streamConnects = true
        r.engine.retryStream()
        await r.settle()
        XCTAssertEqual(r.backend.opened, 2)
        XCTAssertEqual(r.listener.connects, 1)
    }

    /// Settings › Server address: the stream open at the old address stops and one opens at
    /// the new backend, also after the old address presented another key.
    func testServerChangedOpensTheStreamAtTheNewBackend() async {
        let r = EngineRig()
        r.backend.streamConnects = false
        r.backend.streamError = TransportError.pinMismatch
        r.engine.setForeground(true)
        await r.settle()
        XCTAssertEqual(r.backend.opened, 1)
        XCTAssertEqual(r.listener.pinMismatchCount, 1)

        let moved = FakeBackend()
        r.engine.backend = { moved }
        r.engine.serverChanged()
        await r.settle()
        XCTAssertEqual(moved.opened, 1, "the stream opens at the new address")
        XCTAssertEqual(r.listener.connects, 1)

        // Its events are followed; the old stream is gone.
        let other = FakeBackend()
        r.engine.backend = { other }
        r.engine.serverChanged()
        await r.settle()
        XCTAssertEqual(other.opened, 1)
        moved.emit(.call(Views.inbound(1)))
        await r.settle()
        XCTAssertNil(r.engine.call, "an event on the stream that was closed is ignored")
        await r.advance(30)
        XCTAssertEqual(moved.opened, 1, "the old address isn't tried again")
        XCTAssertEqual(r.backend.opened, 1)
    }

    /// The model refuses to switch during a call; the engine also leaves a live call's stream alone.
    func testServerChangedLeavesALiveCallAlone() async {
        let r = EngineRig()
        await r.ringing()
        let opened = r.backend.opened
        let moved = FakeBackend()
        r.engine.backend = { moved }
        r.engine.serverChanged()
        await r.settle()
        XCTAssertEqual(moved.opened, 0)
        XCTAssertEqual(r.backend.opened, opened)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
    }

    func testSignedOutHangsUpLiveSipLegAndInvalidDtmfIsIgnored() async {
        let r = EngineRig()
        await r.connected()
        r.engine.sendDtmf("+")
        r.engine.sendDtmf("9")
        await r.settle()
        XCTAssertEqual(r.sip.dtmf, "9")
        XCTAssertEqual(r.engine.call?.dtmf, "9")

        r.engine.signedOut()
        await r.settle()
        XCTAssertEqual(r.sip.hangups, 1)
        XCTAssertEqual(r.engine.call?.phase, .ended)
    }

    func testHangupWhileAnswerIsInFlightEndsTheCallOnTheServer() async {
        let r = EngineRig()
        await r.ringing()
        let gate = Gate()
        r.backend.onAnswer = { id in
            await gate.wait()
            return Views.answer(id)
        }
        r.engine.answer()
        while r.backend.count("answer") == 0 { await Task.yield() }
        r.engine.end()
        gate.release()
        await r.settle()
        XCTAssertGreaterThanOrEqual(r.backend.count("hangup \(Views.id)"), 1)
        XCTAssertTrue(r.sip.joins.isEmpty)
    }

    /// CallKit ends the call itself (its screen, a headset, iOS) while the answer is on its way,
    /// and then the answer fails: the call ended as the person ended it, hung up at Link, and
    /// the failure changes nothing. The log tells CallKit's End apart from Link's.
    func testCallKitsEndWhileAnsweringWinsOverTheAnswersFailure() async {
        let r = EngineRig()
        await r.ringing()
        let gate = Gate()
        r.backend.onAnswer = { _ in
            await gate.wait()
            throw TransportError.unreachable("test")
        }
        r.engine.answer()
        while r.backend.count("answer") == 0 { await Task.yield() }
        XCTAssertEqual(r.engine.call?.phase, .answering)
        r.engine.performEnd(r.uuid)
        XCTAssertEqual(r.engine.call?.end?.title, "Call ended")
        XCTAssertTrue(r.logs.all.contains("CallKit ended call=\(Views.id) while answering"))
        gate.release()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Call ended")
        XCTAssertEqual(r.backend.count("answer"), 1, "never tried again")
        XCTAssertEqual(r.backend.count("hangup \(Views.id)"), 1)
        XCTAssertEqual(r.system.answerResults, [false])
        XCTAssertTrue(r.system.ended.isEmpty, "CallKit ended it itself")
    }
}

/// The caller in the push (contract 5.1): CallKit gets the number, the contact's name and
/// the handle with the report itself, before any network request. The cipher is a fake
/// here (CallerSealTests runs the real one against the server's vectors).
@MainActor
final class CallerInPushTests: XCTestCase {
    static let sealed = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI"
    static let key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    func rig(_ plaintext: Data?, key: String? = key) -> EngineRig {
        let r = EngineRig()
        r.engine.callerCipher = CallerSealTests.FakeCipher(plaintext)
        r.engine.pushKey = { key }
        return r
    }

    func push(_ r: EngineRig, caller: String? = sealed) {
        r.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: r.clock.now, caller: caller))) {
            r.completions += 1
        }
    }

    func testTheNumberIsReportedWithTheCall() {
        let r = rig(CallerSealTests.padded("+31612345678"))
        push(r)
        XCTAssertEqual(r.system.reported.first?.caller, "06 1234 5678")
        XCTAssertEqual(r.system.reported.first?.handle, "+31612345678", "a phone number handle, so a Focus can let the call through")
        XCTAssertEqual(r.engine.call?.number, "+31612345678")
        XCTAssertEqual(r.completions, 1)
    }

    func testAContactsNameIsReportedWithTheCall() async {
        let r = rig(CallerSealTests.padded("+31612345678"))
        var asked: [String] = []
        r.engine.contactFor = { number in
            asked.append(number)
            return ContactMatch(name: "Sanne Visser", label: "Mobile")
        }
        push(r)
        XCTAssertEqual(asked, ["+31612345678"])
        XCTAssertEqual(r.system.reported.first?.caller, "Sanne Visser")
        XCTAssertEqual(r.system.reported.first?.handle, "+31612345678")
        XCTAssertEqual(r.engine.call?.numberLine, "06 1234 5678 · Mobile")
        // The stream then says the same number: CallKit isn't told anything new.
        await r.settle()
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Views.inbound(1, number: "+31612345678")])))
        await r.settle()
        XCTAssertEqual(r.engine.call?.callerTitle, "Sanne Visser")
        XCTAssertTrue(r.system.updates.isEmpty)
    }

    /// An empty caller is withheld or unavailable, which the push can't tell apart: the
    /// neutral "Unknown number" until the view says withheld. Unavailable stays "Unknown
    /// number" all call (as before push callers, and on Android).
    func testAnEmptyCallerIsUnknownUntilTheViewSaysWithheld() async {
        let r = rig(Data(count: 16))
        push(r)
        XCTAssertEqual(r.system.reported.first?.caller, "Unknown number")
        XCTAssertNil(r.system.reported.first?.handle)
        XCTAssertEqual(r.engine.call?.withheld, false)
        await r.settle()
        await r.emit(Views.inbound(1, number: nil, presentation: "unavailable"))
        XCTAssertEqual(r.engine.call?.callerTitle, "Unknown number")
        XCTAssertTrue(r.system.updates.isEmpty)

        let withheld = rig(Data(count: 16))
        push(withheld)
        await withheld.settle()
        await withheld.emit(Views.inbound(1, number: nil, presentation: "restricted"))
        XCTAssertEqual(withheld.engine.call?.callerTitle, "Withheld number")
        XCTAssertEqual(withheld.system.updates.map(\.caller), ["Withheld number"])
        XCTAssertNil(withheld.system.updates.last?.handle)
        await withheld.emit(Views.inbound(2, number: nil, presentation: "restricted"))
        XCTAssertEqual(withheld.system.updates.count, 1, "told once")
    }

    /// A caller that doesn't open (wrong key after a reinstall, tampered) or a phone without a
    /// push key: the call rings as "Link" and learns the number from the stream, as before.
    func testACallerThatDoesntOpenIsLeftOut() async {
        for r in [rig(nil), rig(CallerSealTests.padded("+31612345678"), key: nil)] {
            push(r)
            XCTAssertEqual(r.system.reported.first?.caller, "Link")
            XCTAssertNil(r.system.reported.first?.handle)
            XCTAssertEqual(r.completions, 1)
            await r.settle()
            r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Views.inbound(1)])))
            await r.settle()
            XCTAssertEqual(r.system.updates.last?.handle, "+31201234567")
        }
        let r = rig(CallerSealTests.padded("+31612345678"))
        let cipher = CallerSealTests.FakeCipher(CallerSealTests.padded("+31612345678"))
        r.engine.callerCipher = cipher
        push(r, caller: nil)
        XCTAssertTrue(cipher.opened.isEmpty, "no caller, nothing to open")
        XCTAssertEqual(r.system.reported.first?.caller, "Link")
    }

    /// Without the contacts index (a cold push) nothing slow runs before the report: the
    /// call is reported with the number, then the address book is asked and CallKit gets
    /// the name.
    func testWithoutTheIndexTheNameFollowsTheReport() async {
        let r = rig(CallerSealTests.padded("+31612345678"))
        var lookups: [String] = []
        r.engine.contactLookup = { number in
            lookups.append(number)
            return ContactMatch(name: "Sanne Visser", label: "Mobile")
        }
        push(r)
        XCTAssertEqual(r.system.reported.first?.caller, "06 1234 5678")
        XCTAssertEqual(r.system.reported.first?.handle, "+31612345678")
        XCTAssertTrue(lookups.isEmpty, "the address book isn't asked before the report")
        XCTAssertEqual(r.completions, 1)
        await r.settle()
        XCTAssertEqual(lookups, ["+31612345678"])
        XCTAssertEqual(r.engine.call?.callerTitle, "Sanne Visser")
        XCTAssertEqual(r.engine.call?.numberLine, "06 1234 5678 · Mobile")
        XCTAssertEqual(r.system.updates.last?.caller, "Sanne Visser")
        XCTAssertEqual(r.system.updates.last?.handle, "+31612345678")
        XCTAssertEqual(r.system.unreportedUpdates, 0)

        // No contact: nothing to tell CallKit.
        let unknown = rig(CallerSealTests.padded("+31612345678"))
        push(unknown)
        await unknown.settle()
        XCTAssertTrue(unknown.system.updates.isEmpty)
    }

    /// The push's caller is the number (or no number) already: the call screen doesn't say
    /// "Number not loaded yet" under it.
    func testTheCallerFromThePushIsLoaded() {
        let number = rig(CallerSealTests.padded("+31612345678"))
        push(number)
        XCTAssertEqual(number.engine.call?.numberLoaded, true)
        let empty = rig(Data(count: 16))
        push(empty)
        XCTAssertEqual(empty.engine.call?.numberLoaded, true)
        XCTAssertEqual(empty.engine.call?.withheld, false, "withheld or unavailable: the push can't say")
        let none = rig(nil)
        push(none)
        XCTAssertEqual(none.engine.call?.numberLoaded, false)
    }

    /// A caller that doesn't open with the phone's key is marked for the model (which asks
    /// for a new key at its next refresh); nothing is sent from the PushKit path.
    func testACallerThatDoesntOpenIsMarked() async {
        let r = rig(nil)
        push(r)
        XCTAssertTrue(r.engine.callerUnopened)
        XCTAssertTrue(r.backend.log.isEmpty)
        for other in [rig(CallerSealTests.padded("+31612345678")), rig(CallerSealTests.padded("+31612345678"), key: nil)] {
            push(other)
            XCTAssertFalse(other.engine.callerUnopened)
        }
    }

    func testContactsChangingDuringACall() {
        let r = rig(CallerSealTests.padded("+31612345678"))
        push(r)
        r.engine.contactFor = { _ in ContactMatch(name: "Sanne Visser") }
        r.engine.contactsChanged()
        XCTAssertEqual(r.engine.call?.callerTitle, "Sanne Visser")
        XCTAssertEqual(r.system.updates.last?.caller, "Sanne Visser")
        XCTAssertEqual(r.system.updates.last?.handle, "+31612345678")
        r.engine.contactsChanged()
        XCTAssertEqual(r.system.updates.count, 1, "unchanged: no update")
    }

    /// Long press on 1 places 1233, which reads "Voicemail" everywhere.
    func testVoicemailIsPlacedAs1233() async {
        let r = EngineRig()
        r.backend.onPlace = { _, _ in
            PlaceCallResponse(
                call: CallView(callId: Views.other, version: 1, direction: "outbound", state: "pending", device: "originator",
                               remote: RemoteParty(number: "1233", presentation: "allowed"), createdAt: Views.created),
                join: JoinInstructions(extension: "attach99887766554433221100ffeeddccbbaa", expiresAt: "2026-12-10T21:04:20Z")
            )
        }
        XCTAssertNil(r.engine.place(NumberRules.voicemail))
        XCTAssertEqual(r.engine.call?.callerTitle, "Voicemail")
        await r.settle()
        XCTAssertEqual(r.backend.log.first, "place 1233")
        XCTAssertEqual(r.system.started.first?.caller, "Voicemail")
        XCTAssertEqual(r.system.started.first?.handle, "1233")
    }
}
