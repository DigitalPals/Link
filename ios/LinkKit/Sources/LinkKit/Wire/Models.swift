import Foundation

// Wire types of the call service device API v1 (docs/call-service-api.md,
// server/callsvc/contract/api.go). Enumerations travel as strings and are read
// through the typed accessors, so a value added to the contract later degrades
// to `.unknown` instead of failing to decode ("apps ignore fields they do not
// know"). Keys are snake_case on the wire, spelled out in each type's `CodingKeys` (no key
// conversion while decoding).

public enum LinkJSON {
    /// Keys as the types name them: every wire type spells its snake_case keys out
    /// (`CodingKeys`), so no key is converted while decoding.
    public static func decoder() -> JSONDecoder {
        JSONDecoder()
    }

    /// Keys as the types name them (snake_case), sorted.
    public static func encoder() -> JSONEncoder {
        let e = JSONEncoder()
        e.outputFormatting = [.sortedKeys]
        return e
    }

    public static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
        try decoder().decode(type, from: data)
    }

    public static func encode<T: Encodable>(_ value: T) throws -> Data {
        try encoder().encode(value)
    }
}

public enum Direction: String, Sendable, CaseIterable { case inbound, outbound, unknown }
/// A call's state (contract 4.1). `assistant` and `screening` are inbound calls the receptionist
/// answered (contract 4.16): it is talking with the caller, or it put the caller through and
/// the phones ring again.
public enum CallState: String, Sendable, CaseIterable { case ringing, answering, pending, dialing, connected, ended, assistant, screening, unknown }
public enum DeviceCallState: String, Sendable, CaseIterable {
    case ringing, declined, answered, answeredElsewhere = "answered_elsewhere", cleared, originator
    /// The assistant has the call (contract 4.16): it answered while this phone rang, took the
    /// call back after a put-through, or answered at once and this phone never rang.
    case assistant
    case unknown
}
public enum Presentation: String, Sendable, CaseIterable { case allowed, restricted, unavailable, unknown }
public enum HistoryOutcome: String, Sendable, CaseIterable {
    case answered, missed, declined, completed, notConnected = "not_connected"
    /// The assistant answered and no phone took the call (contract 4.16); the entry's
    /// `assistant` says what came of it.
    case assistant
    case unknown
}
public enum SMSStatus: String, Sendable, CaseIterable {
    case received, sent, uncertain, failed, unknown
}
public enum SMSAvailability: String, Sendable, CaseIterable {
    case ready, unconfigured, unsupported, unavailable, unknown
}
/// What a `gateway.changed` alert push announces (contract section 5): the Link Gateway was
/// paired or removed, its calls or texts switch turned on or off, or a call rang only on the
/// Pixel and never reached Link (`call_missed`).
public enum GatewayChange: String, Sendable, CaseIterable {
    case paired, removed
    case callsOn = "calls_on", callsOff = "calls_off"
    case smsOn = "sms_on", smsOff = "sms_off"
    case callMissed = "call_missed"
    case warning, recovered
    case unknown
}

public enum EndReason: String, Sendable, CaseIterable {
    case completed
    case callerCancelled = "caller_cancelled"
    case timeout, declined
    case noDevices = "no_devices"
    case lineBusy = "line_busy"
    case answerFailed = "answer_failed"
    case cancelled
    case remoteBusy = "remote_busy"
    case remoteUnavailable = "remote_unavailable"
    case setupFailed = "setup_failed"
    case serviceRestart = "service_restart"
    /// Only in Android's call.ended pushes: another device won.
    case answeredElsewhere = "answered_elsewhere"
    /// Quiet hours applied: no phone rang and the caller went to voicemail (outcome missed).
    case quietHours = "quiet_hours"
    /// The call ended while the assistant had it (contract 4.16); in Android's call.ended
    /// pushes, that the assistant answered.
    case assistant
    /// The assistant stopped working after it answered; the caller was cut off.
    case assistantFailed = "assistant_failed"
    case unknown
}

/// The enumeration value of a wire string, in any case; `unknown` for one this app doesn't
/// know. The server writes lower case, so the string is lowered (a copy) only when it
/// doesn't match as it is.
@inline(__always)
func wire<E: RawRepresentable>(_ value: String?, _ unknown: E) -> E where E.RawValue == String {
    guard let value else { return unknown }
    if let known = E(rawValue: value) { return known }
    return E(rawValue: value.lowercased()) ?? unknown
}

public struct RemoteParty: Codable, Sendable, Equatable {
    public var number: String?
    public var presentation: String

    public init(number: String? = nil, presentation: String = "unavailable") {
        self.number = number
        self.presentation = presentation
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        number = try c.decodeIfPresent(String.self, forKey: .number)
        presentation = try c.decodeIfPresent(String.self, forKey: .presentation) ?? "unavailable"
    }

    public var presentationValue: Presentation { wire(presentation, Presentation.unknown) }

    /// The full number only when the caller allowed it.
    public var shownNumber: String? {
        guard presentationValue == .allowed, let n = number, !n.trimmingCharacters(in: .whitespaces).isEmpty else { return nil }
        return n
    }
}

public struct CallView: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case callId = "call_id"
        case version
        case direction
        case state
        case endReason = "end_reason"
        case device
        case remote
        case ownerDeviceId = "owner_device_id"
        case createdAt = "created_at"
        case ringExpiresAt = "ring_expires_at"
        case answeredAt = "answered_at"
        case endedAt = "ended_at"
        case assistant
        case transcribe
        case suspectedSpam = "suspected_spam"
        case ring
        case audioPending = "audio_pending"
    }

    public var callId: String
    public var version: Int64
    public var direction: String
    public var state: String
    public var endReason: String?
    public var device: String
    public var remote: RemoteParty
    public var ownerDeviceId: String?
    public var createdAt: String
    public var ringExpiresAt: String?
    public var answeredAt: String?
    public var endedAt: String?
    /// Set once the assistant answered the call (contract 4.16), and from then on: when it
    /// answered and, while it puts the caller through, what the caller told it.
    public var assistant: CallAssistant?
    /// Whether the call is recorded for a transcript while connected (contract 4.14): from the
    /// transcripts setting when the call was created, changed per call with
    /// `PUT /v1/calls/{call_id}/transcribe`. Nil from a server older than that: no per-call switch.
    public var transcribe: Bool?
    /// Google Phone on the Pixel labelled the call suspected spam (contract 4.19). Link sends
    /// it only when true and it stays set; false from a server that doesn't label calls.
    public var suspectedSpam: Bool
    /// Which ring of the call this is (contract 4.2, "Rings"), inbound calls only: 1 when it
    /// arrives, 2 once the assistant puts it through. It keeps that number after the ring ends.
    /// Nil on outbound calls and from a server before rings.
    public var ring: Int?
    /// The call is joining or connected and its owner (`device` `answered` or `originator`) waits for the
    /// Pixel's audio: the phone's own leg may be up already. Link sends it only while true; false
    /// from a server that doesn't send it.
    public var audioPending: Bool

    public init(
        callId: String, version: Int64, direction: String, state: String, endReason: String? = nil,
        device: String, remote: RemoteParty = RemoteParty(), ownerDeviceId: String? = nil,
        createdAt: String, ringExpiresAt: String? = nil, answeredAt: String? = nil, endedAt: String? = nil,
        assistant: CallAssistant? = nil, transcribe: Bool? = nil, suspectedSpam: Bool = false, ring: Int? = nil,
        audioPending: Bool = false
    ) {
        self.callId = callId
        self.version = version
        self.direction = direction
        self.state = state
        self.endReason = endReason
        self.device = device
        self.remote = remote
        self.ownerDeviceId = ownerDeviceId
        self.createdAt = createdAt
        self.ringExpiresAt = ringExpiresAt
        self.answeredAt = answeredAt
        self.endedAt = endedAt
        self.assistant = assistant
        self.transcribe = transcribe
        self.suspectedSpam = suspectedSpam
        self.ring = ring
        self.audioPending = audioPending
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        callId = try c.decode(String.self, forKey: .callId)
        version = try c.decode(Int64.self, forKey: .version)
        direction = try c.decode(String.self, forKey: .direction)
        state = try c.decode(String.self, forKey: .state)
        endReason = try c.decodeIfPresent(String.self, forKey: .endReason)
        device = try c.decode(String.self, forKey: .device)
        remote = try c.decodeIfPresent(RemoteParty.self, forKey: .remote) ?? RemoteParty()
        ownerDeviceId = try c.decodeIfPresent(String.self, forKey: .ownerDeviceId)
        createdAt = try c.decode(String.self, forKey: .createdAt)
        ringExpiresAt = try c.decodeIfPresent(String.self, forKey: .ringExpiresAt)
        answeredAt = try c.decodeIfPresent(String.self, forKey: .answeredAt)
        endedAt = try c.decodeIfPresent(String.self, forKey: .endedAt)
        assistant = try c.decodeIfPresent(CallAssistant.self, forKey: .assistant)
        transcribe = try c.decodeIfPresent(Bool.self, forKey: .transcribe)
        suspectedSpam = try c.decodeIfPresent(Bool.self, forKey: .suspectedSpam) ?? false
        ring = try c.decodeIfPresent(Int.self, forKey: .ring)
        audioPending = try c.decodeIfPresent(Bool.self, forKey: .audioPending) ?? false
    }

    public var directionValue: Direction { wire(direction, Direction.unknown) }
    public var stateValue: CallState { wire(state, CallState.unknown) }
    public var deviceValue: DeviceCallState { wire(device, DeviceCallState.unknown) }
    public var endReasonValue: EndReason? { endReason.map { wire($0, EndReason.unknown) } }
}

/// The body of `POST /v1/calls/{call_id}/answer` and `…/decline` (contract 4.2, "Rings"): the
/// ring the person answered or declined, so a late request never acts on a newer ring. Nil
/// sends `{}`, as before rings.
public struct RingRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey { case ring }

    public var ring: Int?

    public init(ring: Int? = nil) { self.ring = ring }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(ring, forKey: .ring)
    }
}

public struct JoinInstructions: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case `extension`
        case expiresAt = "expires_at"
    }

    public var `extension`: String
    public var expiresAt: String

    public init(extension: String, expiresAt: String) {
        self.extension = `extension`
        self.expiresAt = expiresAt
    }
}

public struct AnswerResponse: Codable, Sendable, Equatable {
    public var call: CallView
    public var join: JoinInstructions?

    public init(call: CallView, join: JoinInstructions?) {
        self.call = call
        self.join = join
    }
}

public struct DeclineResponse: Codable, Sendable, Equatable { public var call: CallView }
public struct HangupResponse: Codable, Sendable, Equatable { public var call: CallView }

public struct PlaceCallRequest: Codable, Sendable, Equatable {
    public var to: String
    public init(to: String) { self.to = to }
}

public struct PlaceCallResponse: Codable, Sendable, Equatable {
    public var call: CallView
    public var join: JoinInstructions

    public init(call: CallView, join: JoinInstructions) {
        self.call = call
        self.join = join
    }
}

public struct ActiveCallsResponse: Codable, Sendable, Equatable {
    public var calls: [CallView]

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        calls = try c.decodeIfPresent([CallView].self, forKey: .calls) ?? []
    }
}

public struct HelloEvent: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case deviceId = "device_id"
        case serverTime = "server_time"
        case activeCalls = "active_calls"
    }

    public var deviceId: String
    public var serverTime: String
    public var activeCalls: [CallView]

    public init(deviceId: String, serverTime: String, activeCalls: [CallView]) {
        self.deviceId = deviceId
        self.serverTime = serverTime
        self.activeCalls = activeCalls
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        deviceId = try c.decode(String.self, forKey: .deviceId)
        serverTime = try c.decode(String.self, forKey: .serverTime)
        activeCalls = try c.decodeIfPresent([CallView].self, forKey: .activeCalls) ?? []
    }
}

public struct PushStatus: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case registered
        case alertRegistered = "alert_registered"
        case provider
        case environment
        case updatedAt = "updated_at"
    }

    public var registered: Bool
    /// The iPhone's alert token (SMS and line alerts) is registered.
    public var alertRegistered: Bool
    public var provider: String?
    public var environment: String?
    public var updatedAt: String?

    public init(registered: Bool = false, alertRegistered: Bool = false, provider: String? = nil, environment: String? = nil, updatedAt: String? = nil) {
        self.registered = registered
        self.alertRegistered = alertRegistered
        self.provider = provider
        self.environment = environment
        self.updatedAt = updatedAt
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        registered = try c.decodeIfPresent(Bool.self, forKey: .registered) ?? false
        alertRegistered = try c.decodeIfPresent(Bool.self, forKey: .alertRegistered) ?? false
        provider = try c.decodeIfPresent(String.self, forKey: .provider)
        environment = try c.decodeIfPresent(String.self, forKey: .environment)
        updatedAt = try c.decodeIfPresent(String.self, forKey: .updatedAt)
    }
}

public struct DeviceView: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case deviceId = "device_id"
        case name
        case platform
        case enabled
        case appVersion = "app_version"
        case createdAt = "created_at"
        case lastSeenAt = "last_seen_at"
        case push
        case pushKeySet = "push_key_set"
        case sipUsername = "sip_username"
        case serverAddresses = "server_addresses"
    }

    public var deviceId: String
    public var name: String
    public var platform: String
    public var enabled: Bool
    public var appVersion: String
    public var createdAt: String
    public var lastSeenAt: String?
    public var push: PushStatus
    /// The server holds a push key for this phone (contract section 3). False while the phone
    /// holds one: the server lost it (restored from an older state), so the phone asks for a
    /// new one. Absent (a server from before the field) reads as true.
    public var pushKeySet: Bool
    public var sipUsername: String
    /// The server's addresses (contract 3.1), as it sends them (`https://host:port`): only in
    /// `GET /v1/devices/self` and the enrollment answer; empty elsewhere and from older servers.
    public var serverAddresses: [String]

    public init(
        deviceId: String, name: String, platform: String = "ios", enabled: Bool = true, appVersion: String,
        createdAt: String, lastSeenAt: String? = nil, push: PushStatus = PushStatus(), pushKeySet: Bool = true, sipUsername: String,
        serverAddresses: [String] = []
    ) {
        self.deviceId = deviceId
        self.name = name
        self.platform = platform
        self.enabled = enabled
        self.appVersion = appVersion
        self.createdAt = createdAt
        self.lastSeenAt = lastSeenAt
        self.push = push
        self.pushKeySet = pushKeySet
        self.sipUsername = sipUsername
        self.serverAddresses = serverAddresses
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        deviceId = try c.decode(String.self, forKey: .deviceId)
        name = try c.decode(String.self, forKey: .name)
        platform = try c.decode(String.self, forKey: .platform)
        enabled = try c.decode(Bool.self, forKey: .enabled)
        appVersion = try c.decode(String.self, forKey: .appVersion)
        createdAt = try c.decode(String.self, forKey: .createdAt)
        lastSeenAt = try c.decodeIfPresent(String.self, forKey: .lastSeenAt)
        push = try c.decodeIfPresent(PushStatus.self, forKey: .push) ?? PushStatus()
        pushKeySet = try c.decodeIfPresent(Bool.self, forKey: .pushKeySet) ?? true
        sipUsername = try c.decode(String.self, forKey: .sipUsername)
        serverAddresses = try c.decodeIfPresent([String].self, forKey: .serverAddresses) ?? []
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(deviceId, forKey: .deviceId)
        try c.encode(name, forKey: .name)
        try c.encode(platform, forKey: .platform)
        try c.encode(enabled, forKey: .enabled)
        try c.encode(appVersion, forKey: .appVersion)
        try c.encode(createdAt, forKey: .createdAt)
        try c.encodeIfPresent(lastSeenAt, forKey: .lastSeenAt)
        try c.encode(push, forKey: .push)
        try c.encode(pushKeySet, forKey: .pushKeySet)
        try c.encode(sipUsername, forKey: .sipUsername)
        if !serverAddresses.isEmpty { try c.encode(serverAddresses, forKey: .serverAddresses) }
    }
}

/// `PUT /v1/devices/self/push`. The iPhone always uses `apns_voip` with an environment.
/// A registration replaces the previous one: every request carries the VoIP token and,
/// when iOS gave one, the alert token (left out, the server unregisters it), and the app's
/// version (fixture push_registration_apns.json).
public struct PushRegistration: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case provider
        case token
        case environment
        case alertToken = "alert_token"
        case appVersion = "app_version"
        case whatsappAlerts = "whatsapp_alerts"
    }

    public var provider: String
    public var token: String
    public var environment: String?
    /// Hex APNs device token for alert pushes (`sms.received`, `line.status`, `gateway.changed`).
    public var alertToken: String?
    /// "0.2.0 (5)": keeps the server's record of this phone's version current.
    public var appVersion: String?
    /// True to get `whatsapp.received` alerts (contract 5.8). Nil leaves the field out, as older
    /// apps do: set it only after `GET /v1/whatsapp/status` answered 200, because an older
    /// server refuses the unknown field.
    public var whatsappAlerts: Bool?

    public init(
        provider: String, token: String, environment: String? = nil, alertToken: String? = nil, appVersion: String? = nil,
        whatsappAlerts: Bool? = nil
    ) {
        self.provider = provider
        self.token = token
        self.environment = environment
        self.alertToken = alertToken
        self.appVersion = appVersion
        self.whatsappAlerts = whatsappAlerts
    }

    public static func voip(
        token: String, environment: APNsEnvironment, alertToken: String? = nil, appVersion: String? = nil, whatsappAlerts: Bool? = nil
    ) -> PushRegistration {
        PushRegistration(
            provider: "apns_voip", token: token, environment: environment.rawValue, alertToken: alertToken, appVersion: appVersion,
            whatsappAlerts: whatsappAlerts
        )
    }
}

/// TestFlight and App Store builds get production VoIP tokens, Xcode debug builds sandbox ones.
public enum APNsEnvironment: String, Sendable { case production, sandbox }

public struct EnrollRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case code
        case platform
        case deviceName = "device_name"
        case appVersion = "app_version"
        case push
    }

    public var code: String
    public var platform: String
    public var deviceName: String
    public var appVersion: String
    public var push: PushRegistration?

    public init(code: String, platform: String = "ios", deviceName: String, appVersion: String, push: PushRegistration?) {
        self.code = code
        self.platform = platform
        self.deviceName = deviceName
        self.appVersion = appVersion
        self.push = push
    }
}

public struct DeviceCredentials: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case apiToken = "api_token"
        case sipPass = "sip_password"
        case pushKey = "push_key"
    }

    public var apiToken: String?
    public var sipPassword: String?
    /// The AES-256 key the server seals the caller's number with (contract 5.1).
    public var pushKey: String?

    public init(apiToken: String? = nil, sipPassword: String? = nil, pushKey: String? = nil) {
        self.apiToken = apiToken
        self.sipPassword = sipPassword
        self.pushKey = pushKey
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        apiToken = try c.decodeIfPresent(String.self, forKey: .apiToken)
        sipPassword = try c.decodeIfPresent(String.self, forKey: .sipPass)
        pushKey = try c.decodeIfPresent(String.self, forKey: .pushKey)
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(apiToken, forKey: .apiToken)
        try c.encodeIfPresent(sipPassword, forKey: .sipPass)
        try c.encodeIfPresent(pushKey, forKey: .pushKey)
    }
}

public struct SipAccount: Codable, Sendable, Equatable {
    public var username: String
    public var realm: String
    public var port: Int
    public var transports: [String]

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        username = try c.decode(String.self, forKey: .username)
        realm = try c.decode(String.self, forKey: .realm)
        port = try c.decode(Int.self, forKey: .port)
        transports = try c.decodeIfPresent([String].self, forKey: .transports) ?? ["tcp", "udp"]
    }
}

public struct EnrollResponse: Codable, Sendable, Equatable {
    public var device: DeviceView
    public var credentials: DeviceCredentials
    public var sip: SipAccount
}

public struct RotateRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case apiToken = "api_token"
        case sipPass = "sip_password"
        case pushKey = "push_key"
    }

    public var apiToken: Bool
    public var sipPassword: Bool
    /// A new push key; a phone enrolled before push keys existed asks once.
    public var pushKey: Bool?

    public init(apiToken: Bool, sipPassword: Bool, pushKey: Bool? = nil) {
        self.apiToken = apiToken
        self.sipPassword = sipPassword
        self.pushKey = pushKey
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        apiToken = try c.decode(Bool.self, forKey: .apiToken)
        sipPassword = try c.decode(Bool.self, forKey: .sipPass)
        pushKey = try c.decodeIfPresent(Bool.self, forKey: .pushKey)
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(apiToken, forKey: .apiToken)
        try c.encode(sipPassword, forKey: .sipPass)
        try c.encodeIfPresent(pushKey, forKey: .pushKey)
    }

    /// `{"api_token": false, "sip_password": false, "push_key": true}`.
    public static let pushKeyOnly = RotateRequest(apiToken: false, sipPassword: false, pushKey: true)
}

public struct RotateResponse: Codable, Sendable, Equatable { public var credentials: DeviceCredentials }
/// `GET /v1/health`'s `status`: `degraded` when Link answers but part of it is unwell. Either way
/// the server answered with its key, which is all the address check needs.
public enum HealthStatus: String, Sendable, CaseIterable { case ok, degraded, unknown }

public struct HealthResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case status
        case apiVersion = "api_version"
    }

    public var status: String
    public var apiVersion: String

    public var statusValue: HealthStatus { wire(status, HealthStatus.unknown) }
}

public struct ErrorBody: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case code
        case message
        case field
        case retryAfterS = "retry_after_s"
    }

    public var code: String
    public var message: String?
    public var field: String?
    public var retryAfterS: Int?
}

public struct ErrorResponse: Codable, Sendable, Equatable { public var error: ErrorBody }

/// `GET /v1/history` (contract 4.6).
public struct HandledBy: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case deviceId = "device_id"
        case name
    }

    public var deviceId: String
    public var name: String

    public init(deviceId: String, name: String) {
        self.deviceId = deviceId
        self.name = name
    }
}

public struct HistoryEntry: Codable, Sendable, Equatable, Identifiable {
    enum CodingKeys: String, CodingKey {
        case callId = "call_id"
        case direction
        case outcome
        case endReason = "end_reason"
        case device
        case handledBy = "handled_by"
        case remote
        case startedAt = "started_at"
        case answeredAt = "answered_at"
        case endedAt = "ended_at"
        case transcript
        case assistant
        case suspectedSpam = "suspected_spam"
        case contentExpiresAt = "content_expires_at"
    }

    public var callId: String
    public var direction: String
    public var outcome: String
    public var endReason: String?
    public var device: String?
    public var handledBy: HandledBy?
    public var remote: RemoteParty
    public var startedAt: String
    public var answeredAt: String?
    public var endedAt: String
    /// The call's transcript (contract 4.14): `pending`, `ready` or `failed`; nil when it
    /// has none. Only the state: the text is read on its own, when the call's detail opens.
    public var transcript: String?
    /// Set when the assistant answered the call (contract 4.16): when, what came of it, and
    /// the message it took. Private: never logged.
    public var assistant: HistoryAssistant?
    /// Google Phone on the Pixel labelled the call suspected spam (contract 4.19): Recents says
    /// so next to the caller. False from a server that doesn't label calls.
    public var suspectedSpam: Bool
    public var contentExpiresAt: String?

    public var id: String { callId }

    public init(
        callId: String, direction: String, outcome: String, endReason: String? = nil, device: String? = nil,
        handledBy: HandledBy? = nil, remote: RemoteParty = RemoteParty(), startedAt: String,
        answeredAt: String? = nil, endedAt: String, transcript: String? = nil, assistant: HistoryAssistant? = nil,
        suspectedSpam: Bool = false
    ) {
        self.callId = callId
        self.direction = direction
        self.outcome = outcome
        self.endReason = endReason
        self.device = device
        self.handledBy = handledBy
        self.remote = remote
        self.startedAt = startedAt
        self.answeredAt = answeredAt
        self.endedAt = endedAt
        self.transcript = transcript
        self.assistant = assistant
        self.suspectedSpam = suspectedSpam
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        callId = try c.decode(String.self, forKey: .callId)
        direction = try c.decode(String.self, forKey: .direction)
        outcome = try c.decode(String.self, forKey: .outcome)
        endReason = try c.decodeIfPresent(String.self, forKey: .endReason)
        device = try c.decodeIfPresent(String.self, forKey: .device)
        handledBy = try c.decodeIfPresent(HandledBy.self, forKey: .handledBy)
        remote = try c.decodeIfPresent(RemoteParty.self, forKey: .remote) ?? RemoteParty()
        startedAt = try c.decode(String.self, forKey: .startedAt)
        answeredAt = try c.decodeIfPresent(String.self, forKey: .answeredAt)
        endedAt = try c.decode(String.self, forKey: .endedAt)
        transcript = try c.decodeIfPresent(String.self, forKey: .transcript)
        assistant = try c.decodeIfPresent(HistoryAssistant.self, forKey: .assistant)
        contentExpiresAt = try c.decodeIfPresent(String.self, forKey: .contentExpiresAt)
        suspectedSpam = try c.decodeIfPresent(Bool.self, forKey: .suspectedSpam) ?? false
    }

    public var directionValue: Direction { wire(direction, Direction.unknown) }
    public var outcomeValue: HistoryOutcome { wire(outcome, HistoryOutcome.unknown) }
    /// nil without a transcript; `.unknown` for a state a newer server adds.
    public var transcriptValue: TranscriptState? { transcript.map { wire($0, TranscriptState.unknown) } }
    public var deviceValue: DeviceCallState? { device.map { wire($0, DeviceCallState.unknown) } }
    public var endReasonValue: EndReason? { endReason.map { wire($0, EndReason.unknown) } }
}

public struct HistoryResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case entries
        case nextBefore = "next_before"
    }

    public var entries: [HistoryEntry]
    public var nextBefore: String?

    public init(entries: [HistoryEntry], nextBefore: String? = nil) {
        self.entries = entries
        self.nextBefore = nextBefore
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        entries = try c.decodeIfPresent([HistoryEntry].self, forKey: .entries) ?? []
        nextBefore = try c.decodeIfPresent(String.self, forKey: .nextBefore)
    }
}

public struct SMSLimits: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case maxChars = "max_chars"
        case encoding
        case allowEmoji = "allow_emoji"
    }

    public var maxChars: Int
    public var encoding: String
    public var allowEmoji: Bool

    public init(maxChars: Int = 70, encoding: String = "utf16_bmp", allowEmoji: Bool = false) {
        self.maxChars = maxChars
        self.encoding = encoding
        self.allowEmoji = allowEmoji
    }
}

public struct SMSMessage: Codable, Sendable, Equatable, Identifiable {
    enum CodingKeys: String, CodingKey {
        case messageId = "message_id"
        case direction
        case status
        case peer
        case body
        case sentBy = "sent_by"
        case createdAt = "created_at"
        case updatedAt = "updated_at"
        case sentAt = "sent_at"
        case reconcileCheckedAt = "reconcile_checked_at"
        case failureReason = "failure_reason"
    }

    public var messageId: String
    public var direction: String
    public var status: String
    public var peer: String
    public var body: String
    public var sentBy: HandledBy?
    public var createdAt: String
    public var updatedAt: String
    public var sentAt: String?
    public var reconcileCheckedAt: String?
    public var failureReason: String?

    public var id: String { messageId }
    public var directionValue: Direction { wire(direction, Direction.unknown) }
    public var statusValue: SMSStatus { wire(status, SMSStatus.unknown) }

    public init(
        messageId: String, direction: String, status: String, peer: String, body: String,
        sentBy: HandledBy? = nil, createdAt: String, updatedAt: String,
        sentAt: String? = nil, reconcileCheckedAt: String? = nil, failureReason: String? = nil
    ) {
        self.messageId = messageId
        self.direction = direction
        self.status = status
        self.peer = peer
        self.body = body
        self.sentBy = sentBy
        self.createdAt = createdAt
        self.updatedAt = updatedAt
        self.sentAt = sentAt
        self.reconcileCheckedAt = reconcileCheckedAt
        self.failureReason = failureReason
    }
}

public struct SMSMessagesResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case status
        case limits
        case lastSyncedAt = "last_synced_at"
        case messages
        case nextBefore = "next_before"
    }

    public var status: String
    public var limits: SMSLimits
    public var lastSyncedAt: String?
    public var messages: [SMSMessage]
    public var nextBefore: String?

    public var statusValue: SMSAvailability { wire(status, SMSAvailability.unknown) }

    public init(
        status: String, limits: SMSLimits = SMSLimits(), lastSyncedAt: String? = nil,
        messages: [SMSMessage] = [], nextBefore: String? = nil
    ) {
        self.status = status
        self.limits = limits
        self.lastSyncedAt = lastSyncedAt
        self.messages = messages
        self.nextBefore = nextBefore
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        status = try c.decode(String.self, forKey: .status)
        limits = try c.decodeIfPresent(SMSLimits.self, forKey: .limits) ?? SMSLimits()
        lastSyncedAt = try c.decodeIfPresent(String.self, forKey: .lastSyncedAt)
        messages = try c.decodeIfPresent([SMSMessage].self, forKey: .messages) ?? []
        nextBefore = try c.decodeIfPresent(String.self, forKey: .nextBefore)
    }
}

public struct SMSCheckRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey { case idempotencyKey = "idempotency_key" }
    public var idempotencyKey: String

    public init(idempotencyKey: String) { self.idempotencyKey = idempotencyKey }
}

public struct SendSMSRequest: Codable, Sendable, Equatable {
    public var to: String
    public var body: String

    public init(to: String, body: String) {
        self.to = to
        self.body = body
    }
}

public struct SMSMessageResponse: Codable, Sendable, Equatable {
    public var message: SMSMessage

    public init(message: SMSMessage) {
        self.message = message
    }
}

public struct SMSSyncResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case status
        case newInbound = "new_inbound"
        case reconciledSent = "reconciled_sent"
        case reconciledFailed = "reconciled_failed"
        case lastSyncedAt = "last_synced_at"
    }

    public var status: String
    public var newInbound: Int
    public var reconciledSent: Int
    public var reconciledFailed: Int
    public var lastSyncedAt: String

    public var statusValue: SMSAvailability { wire(status, SMSAvailability.unknown) }

    public init(status: String, newInbound: Int, reconciledSent: Int, reconciledFailed: Int, lastSyncedAt: String) {
        self.status = status
        self.newInbound = newInbound
        self.reconciledSent = reconciledSent
        self.reconciledFailed = reconciledFailed
        self.lastSyncedAt = lastSyncedAt
    }
}

// MARK: Deleting (contract 4.6 and 4.7)

/// `POST /v1/history/delete`: `{"call_ids": [...]}`, 1 to `maxIds` lowercase UUIDs. The
/// server answers `204` and ignores ids it doesn't know, so sending again is harmless.
public struct HistoryDeleteRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case callIds = "call_ids"
    }

    public static let maxIds = 200

    public var callIds: [String]

    public init(callIds: [String]) {
        self.callIds = callIds
    }
}

/// `POST /v1/sms/delete`: exactly one of `{"message_ids": [...]}` (1 to `maxIds`) or
/// `{"peer": "..."}` (the whole conversation, also the pages this phone hasn't loaded).
/// The peer travels only in this body, never in a path or a log line.
public struct SMSDeleteRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case messageIds = "message_ids"
        case peer
    }

    public static let maxIds = 500

    public var messageIds: [String]?
    public var peer: String?

    public init(messageIds: [String]) {
        self.messageIds = messageIds
        peer = nil
    }

    public init(peer: String) {
        messageIds = nil
        self.peer = peer
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(messageIds, forKey: .messageIds)
        try c.encodeIfPresent(peer, forKey: .peer)
    }
}

public enum DeletedKind: String, Sendable, CaseIterable { case history, sms, unknown }

/// The event stream's `deleted` event: a phone deleted these calls (`history`, call ids) or
/// texts (`sms`, message ids). Every phone drops them at once.
public struct DeletedEvent: Codable, Sendable, Equatable {
    public var kind: String
    public var ids: [String]

    public init(kind: String, ids: [String]) {
        self.kind = kind
        self.ids = ids
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        kind = try c.decode(String.self, forKey: .kind)
        ids = try c.decodeIfPresent([String].self, forKey: .ids) ?? []
    }

    public var kindValue: DeletedKind { wire(kind, DeletedKind.unknown) }
}

/// Formatting goes through `ISO8601DateFormatter`, which isn't safe to share between threads
/// without a lock. Only `Timestamp.format` uses it (tests and requests); parsing doesn't.
private final class TimestampFormatter: @unchecked Sendable {
    static let shared = TimestampFormatter()
    private let lock = NSLock()
    private let plain: ISO8601DateFormatter

    private init() {
        let p = ISO8601DateFormatter()
        p.formatOptions = [.withInternetDateTime]
        plain = p
    }

    func format(_ date: Date) -> String {
        lock.lock()
        defer { lock.unlock() }
        return plain.string(from: date)
    }
}

/// RFC 3339 timestamps of the API (`2026-12-10T21:04:05Z`), with or without fractions.
public enum Timestamp {
    /// Strict RFC 3339 (`date-time`): `YYYY-MM-DD`, `T`, `hh:mm:ss`, an optional
    /// fraction of one or more digits, then `Z` (or `z`) or `±hh:mm`. Every field is checked:
    /// a month 01–12, a day that exists in that month (leap years by the Gregorian rules),
    /// hours 00–23, minutes and seconds 00–59, offsets up to ±23:59. The fraction is kept to
    /// the nanosecond (digits after the ninth are read but don't count). Anything else is
    /// nil. Parsed from the UTF-8 bytes without a formatter, a lock or an allocation.
    public static func parse(_ text: String?) -> Date? {
        guard let text else { return nil }
        if let parsed = text.utf8.withContiguousStorageIfAvailable({ parse(utf8: $0) }) { return parsed }
        return Array(text.utf8).withUnsafeBufferPointer { parse(utf8: $0) }
    }

    public static func format(_ date: Date) -> String {
        TimestampFormatter.shared.format(date)
    }

    /// Seconds from 1970 to 2001, Foundation's reference date.
    static let referenceOffset: Int64 = 978_307_200

    static func parse(utf8 b: UnsafeBufferPointer<UInt8>) -> Date? {
        let n = b.count
        // "YYYY-MM-DDThh:mm:ssZ" is the shortest form.
        guard n >= 20 else { return nil }
        @inline(__always) func digit(_ i: Int) -> Int? {
            let v = b[i] &- 0x30
            return v < 10 ? Int(v) : nil
        }
        @inline(__always) func two(_ i: Int) -> Int? {
            guard let a = digit(i), let c = digit(i + 1) else { return nil }
            return a * 10 + c
        }
        guard let y1 = two(0), let y2 = two(2), b[4] == 0x2D, let month = two(5), b[7] == 0x2D, let day = two(8),
              b[10] == 0x54, // T (the formatter this replaced took no "t" either)
              let hour = two(11), b[13] == 0x3A, let minute = two(14), b[16] == 0x3A, let second = two(17)
        else { return nil }
        let year = y1 * 100 + y2
        guard month >= 1, month <= 12, day >= 1, day <= Civil.daysInMonth(year, month),
              hour <= 23, minute <= 59, second <= 59
        else { return nil }
        var i = 19
        var nanos = 0
        if b[i] == 0x2E { // .
            i += 1
            var digits = 0
            while i < n, let d = digit(i) {
                if digits < 9 { nanos = nanos * 10 + d }
                digits += 1
                i += 1
            }
            guard digits > 0 else { return nil }
            if digits < 9 {
                for _ in digits..<9 { nanos *= 10 }
            }
        }
        guard i < n else { return nil }
        var offset = 0
        switch b[i] {
        case 0x5A, 0x7A: // Z z
            i += 1
        case 0x2B, 0x2D: // + -
            guard i + 6 <= n, let oh = two(i + 1), b[i + 3] == 0x3A, let om = two(i + 4), oh <= 23, om <= 59 else { return nil }
            offset = (oh * 60 + om) * 60
            if b[i] == 0x2D { offset = -offset }
            i += 6
        default:
            return nil
        }
        guard i == n else { return nil }
        let days = Civil.days(year: year, month: month, day: day)
        let seconds = Int64(days) * 86_400 + Int64(hour * 3600 + minute * 60 + second - offset)
        // One rounding at most: whole seconds from the reference date are exact in a Double.
        let sinceReference = Double(seconds - referenceOffset)
        return Date(timeIntervalSinceReferenceDate: nanos == 0 ? sinceReference : sinceReference + Double(nanos) / 1_000_000_000)
    }
}
