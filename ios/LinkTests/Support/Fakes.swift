import Foundation
import LinkKit
@testable import Link

/// CallKit as the engine sees it, recording every call. Like CallKit, it answers a report
/// later, on the main actor.
@MainActor
final class RecordingCallSystem: CallSystem {
    var outcome: ReportOutcome = .shown
    private(set) var reported: [UUID] = []
    /// What CallKit was told about each reported call.
    private(set) var callers: [(caller: String, handle: String?)] = []
    private(set) var ended: [(UUID, SystemEndReason)] = []
    private(set) var pendingReports = 0

    func reportIncoming(_ id: UUID, caller: String, handle: String?, completion: @escaping @MainActor (ReportOutcome) -> Void) {
        reported.append(id)
        callers.append((caller, handle))
        pendingReports += 1
        let outcome = outcome
        Task { @MainActor in
            self.pendingReports -= 1
            completion(outcome)
        }
    }

    /// What CallKit was told later about a reported call.
    private(set) var updates: [(caller: String, handle: String?)] = []
    /// Updates for a call CallKit wasn't told about yet (never right).
    private(set) var unreportedUpdates = 0

    func update(_ id: UUID, caller: String, handle: String?) {
        if !reported.contains(id) { unreportedUpdates += 1 }
        updates.append((caller, handle))
    }
    func reportEnded(_ id: UUID, reason: SystemEndReason) { ended.append((id, reason)) }
    func reportOutgoingConnecting(_ id: UUID) {}
    func reportOutgoingConnected(_ id: UUID) {}
    func requestStart(_ id: UUID, caller: String, handle: String?) async -> Bool { true }
    func requestAnswer(_ id: UUID) async -> Bool { true }
    func requestEnd(_ id: UUID) async -> Bool { true }
    func requestMute(_ id: UUID, muted: Bool) async -> Bool { true }
    func requestDtmf(_ id: UUID, digits: String) async -> Bool { true }
}

@MainActor
final class FakeSip: SipEngine {
    var leg: SipLeg?
    var onLegChange: (@MainActor (SipLeg?) -> Void)?
    var onQuality: (@MainActor (String, CallQualityReport) -> Void)?
    func join(_ config: SipConfig, extension: String, callId: String, deadline: Date) {}
    func hangup() {}
    func setMuted(_ muted: Bool) {}
    func sendDtmf(_ digits: String) {}
    func selectRoute(_ routeId: String) {}
    func checkAccount(_ config: SipConfig) async -> Bool { false }
    func reset() {}
    func audioSession(active: Bool) {}
}

@MainActor
final class FakeTokens: VoIPTokens {
    var token: String?
    var environment: APNsEnvironment = .sandbox
    var onChange: (@MainActor (String?) -> Void)?
    func unregister() {}
    func register() {}
}

/// The address book for a cold VoIP push: no index yet, one number looked up.
@MainActor
final class FakeContacts: ContactDirectory {
    var onChange: (@MainActor (ContactNames) -> Void)?
    var names = ContactNames.none
    var indexed = false
    var book: [ContactCard] = []
    func lookup(_ number: String) async -> ContactMatch? { ContactNames(book).match(number) }
    func refresh() {}
    func clear() {}
}

@MainActor
final class FakeNotices: CallNotices {
    private(set) var missed: [CallUi] = []
    func missed(_ call: CallUi) { missed.append(call) }
}

/// A clock whose timers never fire: the tests look at what happens at once.
@MainActor
final class StillClock: EngineClock {
    var now = Date()
    func schedule(after seconds: TimeInterval, _ action: @escaping @MainActor () -> Void) -> EngineTimer { Never() }

    final class Never: EngineTimer {
        func cancel() {}
    }
}

/// The call service out of reach.
struct OfflineTransport: HTTPTransport {
    func send(_ request: HTTPRequest) async throws -> HTTPResponse { throw TransportError.unreachable("test") }
    func openLines(_ request: HTTPRequest) async throws -> HTTPLineStream { throw TransportError.unreachable("test") }
}

struct OfflineConnector: Connector {
    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI {
        LinkAPI(baseURL: base, transport: OfflineTransport(), token: token)
    }

    func probePin(base: URL) async throws -> String { throw TransportError.unreachable("test") }
}

@MainActor
struct ModelRig {
    let model: LinkModel
    let system: RecordingCallSystem
    let store: MemoryCredentialStore
    let local: MemoryLocalState
    let clock: StillClock

    init(
        credentials: Credentials? = Fixtures.credentials, locked: Bool = false, local: MemoryLocalState = MemoryLocalState(),
        contacts: ContactDirectory? = nil
    ) {
        store = MemoryCredentialStore(credentials)
        store.locked = locked
        system = RecordingCallSystem()
        clock = StillClock()
        self.local = local
        model = LinkModel(
            store: store, local: local, cache: MemoryRecentsStore(), tokens: FakeTokens(), connector: OfflineConnector(),
            sip: FakeSip(), system: system, notices: FakeNotices(), clock: clock, contacts: contacts, appVersion: "test",
            deviceName: { "iPhone" }
        )
    }
}
