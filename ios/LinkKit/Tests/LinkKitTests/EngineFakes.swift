import Foundation
@testable import LinkKit

/// Virtual time: timers fire only when a test advances the clock.
@MainActor
final class FakeClock: EngineClock {
    final class Timer: EngineTimer {
        let at: Date
        let seq: Int
        let action: @MainActor () -> Void
        var cancelled = false
        init(at: Date, seq: Int, action: @escaping @MainActor () -> Void) {
            self.at = at
            self.seq = seq
            self.action = action
        }
        func cancel() { cancelled = true }
    }

    var now = date("2026-12-10T21:04:05Z")
    private var timers: [Timer] = []
    private var seq = 0

    func schedule(after seconds: TimeInterval, _ action: @escaping @MainActor () -> Void) -> EngineTimer {
        seq += 1
        let t = Timer(at: now.addingTimeInterval(max(0, seconds)), seq: seq, action: action)
        timers.append(t)
        return t
    }

    /// Fires the earliest timer due by `end`, if any.
    func fireNext(until end: Date) -> Bool {
        timers.removeAll { $0.cancelled }
        guard let next = timers.filter({ $0.at <= end }).min(by: { ($0.at, $0.seq) < ($1.at, $1.seq) }) else { return false }
        now = max(now, next.at)
        next.cancelled = true
        next.action()
        return true
    }

    var pending: Int { timers.filter { !$0.cancelled }.count }
}

@MainActor
final class FakeSip: SipEngine {
    var leg: SipLeg?
    var onLegChange: (@MainActor (SipLeg?) -> Void)?
    var onQuality: (@MainActor (String, CallQualityReport) -> Void)?
    var joins: [(ext: String, callId: String, deadline: Date, config: SipConfig)] = []
    var hangups = 0
    var muted: [Bool] = []
    var dtmf = ""
    var selected: [String] = []
    var resets = 0
    var audio: [Bool] = []
    var accountOk = true
    var checks = 0

    func join(_ config: SipConfig, extension ext: String, callId: String, deadline: Date) {
        joins.append((ext, callId, deadline, config))
        set(SipLeg(callId: callId, state: .dialing))
    }

    func hangup() { hangups += 1 }
    func setMuted(_ m: Bool) {
        muted.append(m)
        if var l = leg { l.muted = m; leg = l }
    }
    func sendDtmf(_ digits: String) { dtmf += digits }
    func selectRoute(_ routeId: String) { selected.append(routeId) }
    /// The accounts checked, in order.
    var checked: [SipConfig] = []
    func checkAccount(_ config: SipConfig) async -> Bool {
        checks += 1
        checked.append(config)
        return accountOk
    }
    func reset() { resets += 1; leg = nil }
    func audioSession(active: Bool) { audio.append(active) }
    var warmUps: [SipConfig] = []
    func warmUp(_ config: SipConfig) { warmUps.append(config) }

    /// The SIP stack reports a change.
    func set(_ l: SipLeg?) {
        leg = l
        onLegChange?(l)
    }

    func state(_ s: SipLegState, codec: String? = nil, routes: [AudioRoute] = []) {
        guard var l = leg else { return }
        l.state = s
        if let codec { l.codec = codec }
        if !routes.isEmpty { l.routes = routes; l.route = routes.first }
        set(l)
    }

    /// The SIP stack's quality report of the leg that was connected (`CallQualityMeter`), as the
    /// app's engine gives it once the leg is over.
    func quality(_ report: CallQualityReport, callId: String? = nil) {
        guard let id = callId ?? leg?.callId else { return }
        onQuality?(id, report)
    }
}

/// CallKit: records reports; a requested transaction performs its action on the engine,
/// as CXProvider's delegate does in the app.
@MainActor
final class FakeSystem: CallSystem {
    weak var engine: CallEngine?
    var outcome: ReportOutcome = .shown
    /// False: the transaction is refused (CallKit error), so the engine acts directly.
    var accepts = true
    var reported: [(id: UUID, caller: String, handle: String?)] = []
    var updates: [(id: UUID, caller: String, handle: String?)] = []
    var ended: [(id: UUID, reason: SystemEndReason)] = []
    var connecting: [UUID] = []
    var connected: [UUID] = []
    var started: [(id: UUID, caller: String, handle: String?)] = []
    var startResults: [Bool] = []
    var answerResults: [Bool] = []

    func reportIncoming(_ id: UUID, caller: String, handle: String?, completion: @escaping @MainActor (ReportOutcome) -> Void) {
        reported.append((id, caller, handle))
        if holding.contains(id) {
            held.append((id, completion))
            return
        }
        completion(outcome)
    }
    /// Reports of these CallKit calls wait for CallKit's answer until the test gives it (`answerReport`).
    var holding: Set<UUID> = []
    private var held: [(id: UUID, completion: @MainActor (ReportOutcome) -> Void)] = []
    /// CallKit answers the oldest report of `id` it held, late: `reportNewIncomingCall`'s
    /// completion. Once none waits, reports of `id` are answered at once again.
    func answerReport(_ id: UUID, _ outcome: ReportOutcome) {
        guard let i = held.firstIndex(where: { $0.id == id }) else { return }
        let waiting = held.remove(at: i)
        if !held.contains(where: { $0.id == id }) { holding.remove(id) }
        waiting.completion(outcome)
    }
    /// Updates for a call CallKit wasn't told about yet (never right).
    var unreportedUpdates = 0
    /// CallKit's own End actions (`requestEnd`, or `endAction` for a press on CallKit's screen).
    var endActions: [UUID] = []
    /// Updates for a call CallKit already ended, by an End action or `reportEnded` (never right).
    var updatesAfterEnd = 0
    func update(_ id: UUID, caller: String, handle: String?) {
        if !reported.contains(where: { $0.id == id }) && !started.contains(where: { $0.id == id }) { unreportedUpdates += 1 }
        if endActions.contains(id) || ended.contains(where: { $0.id == id }) { updatesAfterEnd += 1 }
        updates.append((id, caller, handle))
    }
    /// The person pressed End (or Decline) on CallKit's screen: CallKit performs the action.
    func endAction(_ id: UUID) {
        endActions.append(id)
        engine?.performEnd(id)
    }
    /// Ends told for a call whose start CallKit hasn't taken yet: CallKit doesn't know it, so they
    /// are lost.
    var lostEnds = 0
    func reportEnded(_ id: UUID, reason: SystemEndReason) {
        if startsPending.contains(id) {
            lostEnds += 1
            return
        }
        ended.append((id, reason))
    }
    func reportOutgoingConnecting(_ id: UUID) { connecting.append(id) }
    func reportOutgoingConnected(_ id: UUID) { connected.append(id) }

    /// Holds CallKit's start transactions until the test opens it.
    var startGate: Gate?
    private var startsPending: Set<UUID> = []
    func requestStart(_ id: UUID, caller: String, handle: String?) async -> Bool {
        started.append((id, caller, handle))
        if let startGate {
            startsPending.insert(id)
            await startGate.wait()
            startsPending.remove(id)
        }
        guard accepts else { return false }
        startResults.append(engine?.performStart(id) ?? false)
        return true
    }
    func requestAnswer(_ id: UUID) async -> Bool {
        guard accepts, let engine else { return false }
        answerResults.append(await engine.performAnswer(id))
        return true
    }
    func requestEnd(_ id: UUID) async -> Bool {
        // CallKit refuses to end a call it doesn't know yet.
        guard accepts, !startsPending.contains(id) else { return false }
        endAction(id)
        return true
    }
    func requestMute(_ id: UUID, muted: Bool) async -> Bool {
        guard accepts else { return false }
        engine?.performMute(id, muted: muted)
        return true
    }
    func requestDtmf(_ id: UUID, digits: String) async -> Bool {
        guard accepts else { return false }
        engine?.performDtmf(id, digits: digits)
        return true
    }
}

@MainActor
final class FakeNotices: CallNotices {
    var missed: [CallUi] = []
    var cleared = 0
    func missed(_ call: CallUi) { missed.append(call) }
    func clearMissed() { cleared += 1 }
}

@MainActor
final class FakeListener: CallEngineListener {
    var finished = 0
    var unauthorizedCount = 0
    var devices: [DeviceView] = []
    var reachability: [Bool] = []
    var sms: [SMSMessage] = []
    var connects = 0
    var deletedEvents: [DeletedEvent] = []
    var settingsVersions: [Int64] = []
    var pinMismatchCount = 0
    var seen: [(views: [CallView], all: Bool)] = []
    func callFinished() { finished += 1 }
    func callsSeen(_ views: [CallView], all: Bool) { seen.append((views, all)) }
    func unauthorized() { unauthorizedCount += 1 }
    func deviceChanged(_ device: DeviceView) { devices.append(device) }
    func reachabilityChanged(_ reachable: Bool) { reachability.append(reachable) }
    func smsChanged(_ message: SMSMessage) { sms.append(message) }
    func streamConnected() { connects += 1 }
    func deleted(_ event: DeletedEvent) { deletedEvents.append(event) }
    func settingsChanged(version: Int64) { settingsVersions.append(version) }
    func pinMismatch() { pinMismatchCount += 1 }
}

/// Holds a request until the test opens it.
final class Gate: @unchecked Sendable {
    private let lock = NSLock()
    private var open = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func wait() async {
        await withCheckedContinuation { c in
            lock.lock()
            if open { lock.unlock(); c.resume(); return }
            waiters.append(c)
            lock.unlock()
        }
    }

    func release() {
        lock.lock()
        open = true
        let w = waiters
        waiters = []
        lock.unlock()
        w.forEach { $0.resume() }
    }
}

/// The call service as the engine sees it. Handlers are set by tests; every call is recorded.
final class FakeBackend: CallBackend, @unchecked Sendable {
    typealias Handler<T> = @Sendable (String) async throws -> T
    private let lock = NSLock()
    let deviceId = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"
    let sip = SipConfig(host: "10.42.0.40", port: 5060, username: "dev-c4d5", password: "pw", realm: "link", transports: ["tcp", "udp"])

    private var _log: [String] = []
    private var _keys: [String] = []
    private var _streams: [AsyncThrowingStream<StreamItem, Error>.Continuation] = []
    private var _opened = 0
    var onCall: Handler<CallView> = { _ in throw TransportError.unreachable("no view scripted") }
    var onAnswer: Handler<AnswerResponse> = { _ in throw TransportError.unreachable("no answer scripted") }
    var onDecline: Handler<DeclineResponse> = { id in DeclineResponse(call: CallView(callId: id, version: 9, direction: "inbound", state: "ringing", device: "declined", createdAt: "2026-12-10T21:04:05Z")) }
    var onHangup: Handler<HangupResponse> = { id in HangupResponse(call: CallView(callId: id, version: 9, direction: "inbound", state: "ended", endReason: "completed", device: "answered", createdAt: "2026-12-10T21:04:05Z")) }
    var onPlace: @Sendable (String, String) async throws -> PlaceCallResponse = { _, _ in throw TransportError.unreachable("no place scripted") }
    /// `POST …/assistant`: the call id and the first name sent.
    var onAssistant: @Sendable (String, String?) async throws -> AssistantResponse = { _, _ in throw TransportError.unreachable("no assistant scripted") }
    var onPickup: Handler<AnswerResponse> = { _ in throw TransportError.unreachable("no pickup scripted") }
    var onTranscribe: @Sendable (String, Bool) async throws -> TranscribeResponse = { _, _ in throw TransportError.unreachable("no transcribe scripted") }
    /// `POST …/quality`: taken (`204`) unless a test says otherwise.
    var onQuality: @Sendable (String, CallQualityReport) async throws -> Void = { _, _ in }
    private var _qualities: [(callId: String, report: CallQualityReport)] = []
    /// The quality reports sent, in order.
    var qualities: [(callId: String, report: CallQualityReport)] { lock.lock(); defer { lock.unlock() }; return _qualities }
    private var _names: [String?] = []
    /// The first names sent with `POST …/assistant`.
    var names: [String?] { lock.lock(); defer { lock.unlock() }; return _names }
    /// What a new event stream does: connect, or fail at once.
    var streamConnects = true
    var streamError: Error = TransportError.unreachable("stream down")

    var log: [String] { lock.lock(); defer { lock.unlock() }; return _log }
    var keys: [String] { lock.lock(); defer { lock.unlock() }; return _keys }
    var opened: Int { lock.lock(); defer { lock.unlock() }; return _opened }

    private func record(_ s: String) { lock.withLock { _log.append(s) } }
    /// Answer, decline and the send to the assistant, with the ring each named (contract 4.2).
    private func record(_ s: String, ring: Int?) {
        lock.withLock {
            _log.append(s)
            _rings.append("\(s) \(ring.map(String.init) ?? "-")")
        }
    }
    private var _rings: [String] = []
    /// "answer 1", "decline 2", "assistant -" (no ring): the requests that may name a ring, in order.
    var rings: [String] { lock.lock(); defer { lock.unlock() }; return _rings }

    func call(_ callId: String) async throws -> CallView { record("call"); return try await onCall(callId) }
    func answer(_ callId: String, ring: Int?) async throws -> AnswerResponse {
        record("answer", ring: ring)
        return try await onAnswer(callId)
    }
    func decline(_ callId: String, ring: Int?) async throws -> DeclineResponse {
        record("decline", ring: ring)
        return try await onDecline(callId)
    }
    func hangup(_ callId: String) async throws -> HangupResponse { record("hangup \(callId)"); return try await onHangup(callId) }
    func place(to: String, idempotencyKey: String) async throws -> PlaceCallResponse {
        lock.withLock { _log.append("place \(to)"); _keys.append(idempotencyKey) }
        return try await onPlace(to, idempotencyKey)
    }

    func sendToAssistant(_ callId: String, firstName: String?, ring: Int?) async throws -> AssistantResponse {
        lock.withLock { _names.append(firstName) }
        record("assistant", ring: ring)
        return try await onAssistant(callId, firstName)
    }
    func pickup(_ callId: String) async throws -> AnswerResponse { record("pickup"); return try await onPickup(callId) }
    func setTranscribe(_ callId: String, enabled: Bool) async throws -> TranscribeResponse {
        record("transcribe \(enabled)")
        return try await onTranscribe(callId, enabled)
    }

    private var _ringReports: [(String, RingReport)] = []
    var ringReports: [(String, RingReport)] { lock.withLock { _ringReports } }
    func reportRing(_ callId: String, _ report: RingReport) async throws {
        lock.withLock { _ringReports.append((callId, report)) }
    }

    func reportQuality(_ callId: String, _ report: CallQualityReport) async throws {
        lock.withLock {
            _log.append("quality \(callId)")
            _qualities.append((callId, report))
        }
        try await onQuality(callId, report)
    }

    func events() -> AsyncThrowingStream<StreamItem, Error> {
        let (stream, c) = AsyncThrowingStream<StreamItem, Error>.makeStream()
        lock.lock()
        _opened += 1
        _streams.append(c)
        let connects = streamConnects
        let error = streamError
        lock.unlock()
        if connects { c.yield(.connected) } else { c.finish(throwing: error) }
        return stream
    }

    func emit(_ event: LinkEvent) {
        lock.lock(); let c = _streams.last; lock.unlock()
        c?.yield(.event(event))
    }

    func dropStream(_ error: Error = TransportError.unreachable("dropped")) {
        lock.lock(); let c = _streams.last; lock.unlock()
        c?.finish(throwing: error)
    }

    func count(_ prefix: String) -> Int { log.filter { $0.hasPrefix(prefix) }.count }
}

enum Views {
    static let id = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
    static let other = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
    static let created = "2026-12-10T21:04:05Z"

    static func inbound(_ version: Int64, state: String = "ringing", device: String = "ringing", reason: String? = nil,
                        number: String? = "+31201234567", presentation: String = "allowed", id: String = id) -> CallView {
        CallView(callId: id, version: version, direction: "inbound", state: state, endReason: reason, device: device,
                 remote: RemoteParty(number: number, presentation: number == nil && presentation == "allowed" ? "restricted" : presentation),
                 createdAt: created, ringExpiresAt: "2026-12-10T21:05:05Z")
    }

    static func outbound(_ version: Int64, state: String = "pending", reason: String? = nil, id: String = other) -> CallView {
        CallView(callId: id, version: version, direction: "outbound", state: state, endReason: reason, device: "originator",
                 remote: RemoteParty(number: "+31201234567", presentation: "allowed"), createdAt: created)
    }

    static func answer(_ id: String = id) -> AnswerResponse {
        AnswerResponse(call: inbound(2, state: "answering", device: "answered", id: id),
                       join: JoinInstructions(extension: "attach0f1e2d3c4b5a69788796a5b4c3d2e1f0", expiresAt: "2026-12-10T21:04:21Z"))
    }

    static func placed(_ id: String = other) -> PlaceCallResponse {
        PlaceCallResponse(call: outbound(1, id: id), join: JoinInstructions(extension: "attach99887766554433221100ffeeddccbbaa", expiresAt: "2026-12-10T21:04:20Z"))
    }
}
