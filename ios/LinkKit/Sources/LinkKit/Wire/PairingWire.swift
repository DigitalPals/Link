import Foundation

// Joining with a PIN on the home Wi-Fi (`/v1/pairing`): a new phone finds Link on the home
// network, checks its key, and sets up or enters a six-digit PIN instead of a one-time code.
// The PIN is a secret: it is never logged, stored or shown, and only sent over TLS pinned to
// the key the person checked.

/// What `GET /v1/pairing` says Link takes now.
public enum PairingMode: String, Sendable, Equatable, CaseIterable {
    /// No phone and no PIN yet: the first phone sets the PIN up (twice) and joins.
    case setup
    /// A PIN is set: a new phone joins with it.
    case join
    /// No PIN, and Link can't be claimed (it has phones already): add phones with a code, or
    /// set a PIN in Settings › Phones on a phone that uses Link.
    case locked
}

/// `GET /v1/pairing` (no token, home LAN only): `{"mode":"join"}`.
public struct PairingStatus: Codable, Sendable, Equatable {
    public var mode: String

    public init(mode: String) { self.mode = mode }
    public init(_ mode: PairingMode) { self.mode = mode.rawValue }

    /// Nil for a mode this build doesn't know (a newer Link).
    public var modeValue: PairingMode? { PairingMode(rawValue: mode) }
}

/// `POST /v1/pairing` (no token, home LAN only): the PIN and what an enrollment sends. `201`
/// is the same `EnrollResponse` as `POST /v1/enroll`.
public struct PairingRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case mode, pin, platform, push
        case deviceName = "device_name"
        case appVersion = "app_version"
    }

    /// `setup` or `join`.
    public var mode: String
    public var pin: String
    public var platform: String
    public var deviceName: String
    public var appVersion: String
    public var push: PushRegistration?

    public init(mode: PairingMode, pin: String, platform: String = "ios", deviceName: String, appVersion: String, push: PushRegistration?) {
        self.mode = mode.rawValue
        self.pin = pin
        self.platform = platform
        self.deviceName = deviceName
        self.appVersion = appVersion
        self.push = push
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(mode, forKey: .mode)
        try c.encode(pin, forKey: .pin)
        try c.encode(platform, forKey: .platform)
        try c.encode(deviceName, forKey: .deviceName)
        try c.encode(appVersion, forKey: .appVersion)
        try c.encodeIfPresent(push, forKey: .push)
    }
}

extension PairingRequest: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// Never the PIN, even in a debugger or a stray `print`.
    public var description: String { "PairingRequest(mode: \(mode), platform: \(platform))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["mode": mode, "platform": platform]) }
}

/// `PUT /v1/pairing` (with the token): sets the PIN, or changes it with the current one.
/// `204` when done.
public struct PairingPinRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case pin
        case currentPin = "current_pin"
    }

    public var pin: String
    /// Required once a PIN is set (`join`).
    public var currentPin: String?

    public init(pin: String, currentPin: String? = nil) {
        self.pin = pin
        self.currentPin = currentPin
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(pin, forKey: .pin)
        try c.encodeIfPresent(currentPin, forKey: .currentPin)
    }
}

extension PairingPinRequest: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "PairingPinRequest(change: \(currentPin != nil))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["change": currentPin != nil]) }
}
