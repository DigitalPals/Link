import Foundation

/// The SIP account the call service issued at enrollment; `host` is the API's host.
public struct SipConfig: Sendable, Equatable, CustomStringConvertible {
    public var host: String
    public var port: Int
    public var username: String
    public var password: String
    public var realm: String
    public var transports: [String]

    public init(host: String, port: Int, username: String, password: String, realm: String, transports: [String]) {
        self.host = host
        self.port = port
        self.username = username
        self.password = password
        self.realm = realm
        self.transports = transports
    }

    /// Never prints the password.
    public var description: String { "SipConfig(\(host):\(port), \(username))" }
}

public enum SipLegState: String, Sendable, Equatable { case dialing, ringing, connected, ended, failed }

/// The one SIP leg Link ever has: the join leg to `attach<token>`.
public struct SipLeg: Sendable, Equatable {
    public var callId: String
    public var state: SipLegState
    public var codec: String?
    public var muted: Bool
    public var routes: [AudioRoute]
    public var route: AudioRoute?
    /// Set on `.failed`: the leg never connected.
    public var failure: String?

    public init(callId: String, state: SipLegState, codec: String? = nil, muted: Bool = false, routes: [AudioRoute] = [], route: AudioRoute? = nil, failure: String? = nil) {
        self.callId = callId
        self.state = state
        self.codec = codec
        self.muted = muted
        self.routes = routes
        self.route = route
        self.failure = failure
    }

    public var isOver: Bool { state == .ended || state == .failed }
}

/// What the call code needs from a SIP stack. Linphone implements it; PJSIP would
/// slot in behind the same protocol. Link never registers while idle: it only places
/// join INVITEs.
@MainActor
public protocol SipEngine: AnyObject, Sendable {
    var leg: SipLeg? { get }
    /// Set by the call engine; called on every change of `leg`.
    var onLegChange: (@MainActor (SipLeg?) -> Void)? { get set }
    /// Set by the call engine; called once for each leg that connected, when it is over (hung
    /// up on either side, or failed), with its quality report (`CallQualityMeter`).
    var onQuality: (@MainActor (_ callId: String, _ report: CallQualityReport) -> Void)? { get set }

    /// Places `sip:<extension>@host` with `X-Link-Call-Id`, TCP first, then UDP.
    func join(_ config: SipConfig, extension: String, callId: String, deadline: Date)
    /// BYE, or CANCEL before the leg is answered.
    func hangup()
    func setMuted(_ muted: Bool)
    func sendDtmf(_ digits: String)
    func selectRoute(_ routeId: String)
    /// A one-off REGISTER, then an unregister: does the server accept this account?
    func checkAccount(_ config: SipConfig) async -> Bool
    /// Forget the leg once the call screen has shown its end.
    func reset()
    /// CallKit activated (or deactivated) the audio session for the call.
    func audioSession(active: Bool)
    /// A call will soon need SIP (CallKit shows it ringing, or it is being placed): get the
    /// SIP stack ready so the join starts at once, without touching the audio session and
    /// without registering. `reset` (after the call) undoes it.
    func warmUp(_ config: SipConfig)
}

extension SipEngine {
    /// Nothing to get ready.
    public func warmUp(_ config: SipConfig) {}
}

/// The call-service calls the engine makes; `APICallBackend` in the app, a fake in tests.
public protocol CallBackend: Sendable {
    var deviceId: String { get }
    var sip: SipConfig { get }
    func call(_ callId: String) async throws -> CallView
    /// `ring`: the ring the person answered or declined (contract 4.2, "Rings"), nil when it has
    /// none (a server before rings): then the body is `{}`, as before.
    func answer(_ callId: String, ring: Int?) async throws -> AnswerResponse
    func decline(_ callId: String, ring: Int?) async throws -> DeclineResponse
    func hangup(_ callId: String) async throws -> HangupResponse
    func place(to: String, idempotencyKey: String) async throws -> PlaceCallResponse
    /// `POST /v1/calls/{id}/assistant` (contract 4.16): the ringing call goes to the assistant,
    /// for the ring `ring` (nil: none, as for `answer`).
    func sendToAssistant(_ callId: String, firstName: String?, ring: Int?) async throws -> AssistantResponse
    /// `POST /v1/calls/{id}/pickup` (contract 4.16): this phone takes the call from the assistant.
    func pickup(_ callId: String) async throws -> AnswerResponse
    /// `PUT /v1/calls/{id}/transcribe` (contract 4.14): this call recorded for a transcript, or not.
    func setTranscribe(_ callId: String, enabled: Bool) async throws -> TranscribeResponse
    func reportRing(_ callId: String, _ report: RingReport) async throws
    /// `POST /v1/calls/{id}/quality`: the owning phone's report of a connected leg, once, after it.
    func reportQuality(_ callId: String, _ report: CallQualityReport) async throws
    /// `GET /v1/events`; ends by throwing.
    func events() -> AsyncThrowingStream<StreamItem, Error>
}

public struct APICallBackend: CallBackend {
    public let api: LinkAPI
    public let deviceId: String
    public let sip: SipConfig

    public init(api: LinkAPI, deviceId: String, sip: SipConfig) {
        self.api = api
        self.deviceId = deviceId
        self.sip = sip
    }

    public func call(_ callId: String) async throws -> CallView { try await api.call(callId) }
    public func answer(_ callId: String, ring: Int?) async throws -> AnswerResponse { try await api.answer(callId, ring: ring) }
    public func decline(_ callId: String, ring: Int?) async throws -> DeclineResponse { try await api.decline(callId, ring: ring) }
    public func hangup(_ callId: String) async throws -> HangupResponse { try await api.hangup(callId) }
    public func place(to: String, idempotencyKey: String) async throws -> PlaceCallResponse { try await api.placeCall(to: to, idempotencyKey: idempotencyKey) }
    public func sendToAssistant(_ callId: String, firstName: String?, ring: Int?) async throws -> AssistantResponse {
        try await api.sendToAssistant(callId, AssistantRequest(firstName: firstName, ring: ring))
    }
    public func pickup(_ callId: String) async throws -> AnswerResponse { try await api.pickup(callId) }
    public func setTranscribe(_ callId: String, enabled: Bool) async throws -> TranscribeResponse { try await api.setTranscribe(callId, enabled: enabled) }
    public func reportRing(_ callId: String, _ report: RingReport) async throws { try await api.reportRing(callId, report) }
    public func reportQuality(_ callId: String, _ report: CallQualityReport) async throws { try await api.reportQuality(callId, report) }
    public func events() -> AsyncThrowingStream<StreamItem, Error> { api.events() }
}

/// What CallKit said to a reported incoming call.
public enum ReportOutcome: String, Sendable, Equatable {
    case shown = "callkit_shown"
    /// `callUUIDAlreadyExists`: a repeat of a call on screen.
    case alreadyExists = "callkit_duplicate"
    /// Do Not Disturb, a blocked caller or another refusal: nothing rings.
    case refused = "callkit_refused"
    case doNotDisturb = "callkit_dnd"
    case blocked = "callkit_blocked"
}

/// The system side of a call: CallKit. The app's adapter turns the provider
/// delegate's actions into `perform…` calls on the engine, so a tap on CallKit's
/// screen, a headset button and the app's own buttons run the same code.
@MainActor
public protocol CallSystem: AnyObject, Sendable {
    /// `reportNewIncomingCall`; `completion` runs when CallKit has answered.
    func reportIncoming(_ id: UUID, caller: String, handle: String?, completion: @escaping @MainActor (ReportOutcome) -> Void)
    /// Updates the caller shown for a call (the number arrives after the push).
    func update(_ id: UUID, caller: String, handle: String?)
    /// `reportCall(with:endedAt:reason:)`: the call ended without a local action.
    func reportEnded(_ id: UUID, reason: SystemEndReason)
    func reportOutgoingConnecting(_ id: UUID)
    func reportOutgoingConnected(_ id: UUID)
    /// Transactions the app's own buttons request; false when CallKit refused them. `handle`:
    /// the number, nil for a withheld caller this phone picks up from the assistant.
    func requestStart(_ id: UUID, caller: String, handle: String?) async -> Bool
    func requestAnswer(_ id: UUID) async -> Bool
    func requestEnd(_ id: UUID) async -> Bool
    func requestMute(_ id: UUID, muted: Bool) async -> Bool
    func requestDtmf(_ id: UUID, digits: String) async -> Bool
}

/// Missed-call notifications, posted on the phone itself (the server never sends them).
@MainActor
public protocol CallNotices: AnyObject, Sendable {
    func missed(_ call: CallUi)
    func clearMissed()
}

extension CallNotices {
    public func clearMissed() {}
}

/// Time for the engine: `now` and timers. `SystemClock` in the app, a virtual clock in tests.
@MainActor
public protocol EngineClock: AnyObject, Sendable {
    var now: Date { get }
    func schedule(after seconds: TimeInterval, _ action: @escaping @MainActor () -> Void) -> EngineTimer
}

@MainActor
public protocol EngineTimer: AnyObject, Sendable {
    func cancel()
}

@MainActor
public final class SystemClock: EngineClock {
    public init() {}

    public var now: Date { Date() }

    public func schedule(after seconds: TimeInterval, _ action: @escaping @MainActor () -> Void) -> EngineTimer {
        TaskTimer(Task { @MainActor in
            try? await Task.sleep(nanoseconds: UInt64(max(0, seconds) * 1_000_000_000))
            if !Task.isCancelled { action() }
        })
    }

    final class TaskTimer: EngineTimer {
        let task: Task<Void, Never>
        init(_ task: Task<Void, Never>) { self.task = task }
        func cancel() { task.cancel() }
    }
}

/// Log lines without numbers, tokens or codes (callers use `Redact.number`).
public typealias LinkLogger = @Sendable (_ message: String) -> Void
