import CallKit
import LinkKit
import UIKit
import XCTest
@testable import Link

final class CallKitMappingTests: XCTestCase {
    func testEndReasons() {
        XCTAssertEqual(CallKitMapping.reason(.failed), .failed)
        XCTAssertEqual(CallKitMapping.reason(.remoteEnded), .remoteEnded)
        XCTAssertEqual(CallKitMapping.reason(.unanswered), .unanswered)
        XCTAssertEqual(CallKitMapping.reason(.answeredElsewhere), .answeredElsewhere)
        XCTAssertEqual(CallKitMapping.reason(.declinedElsewhere), .declinedElsewhere)
    }

    func testReportOutcomes() {
        func error(_ code: CXErrorCodeIncomingCallError.Code) -> Error {
            NSError(domain: CXErrorDomainIncomingCall, code: code.rawValue)
        }
        XCTAssertEqual(CallKitMapping.outcome(nil), .shown)
        XCTAssertEqual(CallKitMapping.outcome(error(.callUUIDAlreadyExists)), .alreadyExists)
        XCTAssertEqual(CallKitMapping.outcome(CXErrorCodeIncomingCallError(.callUUIDAlreadyExists)), .alreadyExists)
        XCTAssertEqual(CallKitMapping.outcome(error(.filteredByDoNotDisturb)), .doNotDisturb)
        XCTAssertEqual(CallKitMapping.outcome(error(.filteredByBlockList)), .blocked)
        XCTAssertEqual(CallKitMapping.outcome(error(.unentitled)), .refused)
        XCTAssertEqual(CallKitMapping.outcome(NSError(domain: NSURLErrorDomain, code: -1)), .refused)
    }
}

@MainActor
final class CallKitSystemTests: XCTestCase {
    func testProviderConfiguration() {
        let c = CallKitSystem.configuration(iconTemplate: nil)
        XCTAssertFalse(c.supportsVideo)
        XCTAssertEqual(c.maximumCallGroups, 1)
        XCTAssertEqual(c.maximumCallsPerCallGroup, 1)
        XCTAssertEqual(c.supportedHandleTypes, [.phoneNumber, .generic], "generic: a withheld caller picked up from the assistant")
        XCTAssertFalse(c.includesCallsInRecents)
    }

    func testCallUpdate() {
        let anonymous = CallKitSystem.update(caller: "Link", handle: nil)
        XCTAssertNil(anonymous.remoteHandle)
        XCTAssertEqual(anonymous.localizedCallerName, "Link")
        XCTAssertFalse(anonymous.hasVideo)
        XCTAssertFalse(anonymous.supportsHolding)
        XCTAssertTrue(anonymous.supportsDTMF)

        let known = CallKitSystem.update(caller: "06 12 34 56 78", handle: "+31612345678")
        XCTAssertEqual(known.remoteHandle, CXHandle(type: .phoneNumber, value: "+31612345678"))
        XCTAssertEqual(known.localizedCallerName, "06 12 34 56 78")
    }

    func testIconTemplateIs40Points() throws {
        let data = try XCTUnwrap(CallKitIcon.template())
        let image = try XCTUnwrap(UIImage(data: data))
        XCTAssertEqual(image.size.width * image.scale, 120)
        XCTAssertEqual(image.size.height * image.scale, 120)
    }

    /// The real provider on the simulator: a reported call shows, a second report of the
    /// same UUID is `alreadyExists`, and ending it works.
    func testReportsToCallKit() async throws {
        let system = CallKitSystem(iconTemplate: nil)
        let id = UUID()
        let first = await report(system, id)
        guard first == .shown else {
            throw XCTSkip("CallKit doesn't show incoming calls on this simulator (\(first))")
        }
        let second = await report(system, id)
        XCTAssertEqual(second, .alreadyExists)
        system.reportEnded(id, reason: .unanswered)
        system.provider.invalidate()
    }

    private func report(_ system: CallKitSystem, _ id: UUID) async -> ReportOutcome {
        await withCheckedContinuation { continuation in
            system.reportIncoming(id, caller: "Link", handle: nil) { continuation.resume(returning: $0) }
        }
    }
}

/// The app's buttons through the real CallKit on the simulator: the engine requests a
/// transaction, CallKit performs the action on the provider's delegate, and the delegate
/// hands it to the engine.
@MainActor
final class CallKitFlowTests: XCTestCase {
    final class Flag { var on = false }

    /// The engine's log lines.
    final class EngineLog: @unchecked Sendable {
        private let lock = NSLock()
        private var lines: [String] = []
        var all: [String] { lock.withLock { lines } }
        func add(_ line: String) { lock.withLock { lines.append(line) } }
    }

    private func ringing(log: EngineLog? = nil) async throws -> (LinkModel, CallKitSystem, UUID, Flag) {
        let system = CallKitSystem(iconTemplate: nil)
        let prepared = Flag()
        system.prepareAudio = { prepared.on = true }
        let model = LinkModel(
            store: MemoryCredentialStore(Fixtures.credentials), local: MemoryLocalState(), cache: MemoryRecentsStore(),
            tokens: FakeTokens(), connector: OfflineConnector(), sip: FakeSip(), system: system, notices: FakeNotices(),
            clock: StillClock(), appVersion: "test", deviceName: { "iPhone" }, log: { log?.add($0) }
        )
        system.engine = model.engine
        let id = UUID()
        let done = Flag()
        VoIPPushDelivery.deliver(Fixtures.push(id.uuidString.lowercased()), to: model) { done.on = true }
        await waitUntil(3, "CallKit answered the report") { done.on }
        guard model.engine.call?.phase == .ringing else {
            system.provider.invalidate()
            throw XCTSkip("CallKit didn't show the call on this simulator")
        }
        return (model, system, id, prepared)
    }

    private func gone(_ id: UUID) async {
        let observer = CXCallObserver()
        await waitUntil(5, "CallKit call gone") { !observer.calls.contains { $0.uuid == id && !$0.hasEnded } }
    }

    func testDeclineGoesThroughCallKitsEndAction() async throws {
        let (model, system, id, _) = try await ringing()
        defer { system.provider.invalidate() }
        model.engine.end()
        await waitUntil(5, "declined") { model.engine.call?.phase == .ended }
        // Out of reach (the fake server), Decline only stops this phone ringing.
        XCTAssertEqual(model.engine.call?.end?.title, "Silenced")
        await gone(id)
    }

    /// The assistant's put-through through the real CallKit (reviewer's check): the first ring,
    /// still ringing or with its Answer on its way, ends there, and the put-through rings as a
    /// call of its own until it is declined.
    func testAPutThroughReplacesTheFirstRingInCallKit() async throws {
        for answering in [false, true] {
            try await putThrough(whileAnswering: answering)
        }
    }

    private func putThrough(whileAnswering: Bool) async throws {
        let system = CallKitSystem(iconTemplate: nil)
        defer { system.provider.invalidate() }
        let notices = FakeNotices()
        let model = LinkModel(
            store: MemoryCredentialStore(Fixtures.credentials), local: MemoryLocalState(), cache: MemoryRecentsStore(),
            tokens: FakeTokens(), connector: SlowAnswerConnector(), sip: FakeSip(), system: system, notices: notices,
            clock: SystemClock(), appVersion: "test", deviceName: { "iPhone" }
        )
        system.engine = model.engine
        let first = UUID()
        let id = first.uuidString.lowercased()
        let screened = ScreenedRing.uuid(first)
        let observer = CXCallObserver()
        let rang = Flag()
        VoIPPushDelivery.deliver(Fixtures.push(id), to: model) { rang.on = true }
        await waitUntil(4, "first ring") { rang.on && observer.calls.contains { $0.uuid == first && !$0.hasEnded } }
        guard model.engine.call?.phase == .ringing else {
            throw XCTSkip("CallKit didn't show the call on this simulator")
        }
        // Some simulators end every incoming call by themselves a moment after it shows (an End
        // action nobody pressed): nothing to learn about the put-through there.
        try await Task.sleep(nanoseconds: 500_000_000)
        guard observer.calls.contains(where: { $0.uuid == first && !$0.hasEnded }) else {
            throw XCTSkip("CallKit on this simulator ends a ringing call by itself")
        }
        if whileAnswering {
            model.engine.answer()
            await waitUntil(3, "answer on its way") { model.engine.call?.phase == .answering }
        }
        let reported = Flag()
        VoIPPushDelivery.deliver(Fixtures.push(id, expiresIn: 20, screened: true), to: model) { reported.on = true }
        await waitUntil(4, "the put-through rings") {
            reported.on && observer.calls.contains { $0.uuid == screened && !$0.hasEnded && !$0.hasConnected && !$0.isOutgoing }
        }
        // Past the slow answer's refusal: it changes nothing.
        try await Task.sleep(nanoseconds: 3_000_000_000)
        XCTAssertFalse(observer.calls.contains { $0.uuid == first && !$0.hasEnded }, "answering: \(whileAnswering)")
        XCTAssertTrue(observer.calls.contains { $0.uuid == screened && !$0.hasEnded && !$0.hasConnected && !$0.isOutgoing })
        XCTAssertEqual(model.engine.call?.phase, .ringing)
        XCTAssertEqual(model.engine.call?.screened, true)
        XCTAssertTrue(notices.missed.isEmpty)
        model.engine.end()
        await waitUntil(4, "the put-through declined") { !observer.calls.contains { $0.uuid == screened && !$0.hasEnded } }
    }

    /// Answer through CallKit's answer action, Link out of reach: the audio session is set up
    /// before CallKit activates it, and the answer's failure ends the call (“Couldn't answer”).
    ///
    /// The simulator's CallKit ends an answered call by itself, a few milliseconds after the
    /// answer: an End nobody pressed. The failure is usually first. On a busy Mac the End can be,
    /// and the call then ends as when the person ends it while answering (“Call ended”); the
    /// failure after it changes nothing (`CallEngineTests`). The engine's log says which came
    /// first, so each order is held to its own result, never to the other's; another call is
    /// tried until the failure's order has been checked.
    func testAnswerGoesThroughCallKitsAnswerAction() async throws {
        for attempt in 1...3 {
            let log = EngineLog()
            let (model, system, id, prepared) = try await ringing(log: log)
            model.engine.answer()
            await waitUntil(8, "answer over") { model.engine.call?.phase == .ended }
            let callId = id.uuidString.lowercased()
            let endedByCallKit = log.all.first { $0.hasPrefix("CallKit ended call=\(callId) while ") }
            let title = model.engine.call?.end?.title
            await gone(id)
            system.provider.invalidate()
            switch endedByCallKit {
            case nil:
                XCTAssertTrue(prepared.on, "the audio session is set up before CallKit activates it")
                XCTAssertEqual(title, "Couldn't answer")
                return
            case "CallKit ended call=\(callId) while answering"?:
                XCTAssertTrue(prepared.on, "the audio session is set up before CallKit activates it")
                XCTAssertEqual(title, "Call ended", "attempt \(attempt): CallKit ended it while answering")
            default:
                // CallKit ended the ring before the answer reached it: nothing about answering.
                break
            }
        }
        throw XCTSkip("CallKit on this simulator ended every call before the answer failed")
    }
}

/// Answers come slowly (2.5 s) and fail; every other request fails at once.
private struct SlowAnswerTransport: HTTPTransport {
    func send(_ request: HTTPRequest) async throws -> HTTPResponse {
        if request.url.path.hasSuffix("/answer") { try await Task.sleep(nanoseconds: 2_500_000_000) }
        throw TransportError.unreachable("test")
    }

    func openLines(_ request: HTTPRequest) async throws -> HTTPLineStream { throw TransportError.unreachable("test") }
}

private struct SlowAnswerConnector: Connector {
    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI {
        LinkAPI(baseURL: base, transport: SlowAnswerTransport(), token: token)
    }

    func probePin(base: URL) async throws -> String { throw TransportError.unreachable("test") }
}
