import Foundation

// Phones (contract 4.13, docs/server-settings.md B): the enrolled phones, managed from the
// apps. Never a SIP username, token or key. Names are free text the person typed: they are
// shown, but never logged.

/// One enrolled phone in `GET /v1/devices`: the Status phone row plus its ID, whether it is
/// enabled and when it enrolled.
public struct PhoneView: Codable, Sendable, Equatable, Identifiable {
    enum CodingKeys: String, CodingKey {
        case name, platform, enabled
        case deviceId = "device_id"
        case appVersion = "app_version"
        case pushReady = "push_ready"
        case thisDevice = "this_device"
        case createdAt = "created_at"
        case lastSeenAt = "last_seen_at"
    }

    public var deviceId: String
    public var name: String
    /// `android` or `ios`.
    public var platform: String
    public var enabled: Bool
    public var appVersion: String
    /// Link can ring it; false while disabled.
    public var pushReady: Bool
    /// The phone asking: it can't be disabled or removed from here.
    public var thisDevice: Bool
    public var createdAt: String
    public var lastSeenAt: String?

    public init(
        deviceId: String, name: String, platform: String, enabled: Bool, appVersion: String, pushReady: Bool, thisDevice: Bool,
        createdAt: String, lastSeenAt: String? = nil
    ) {
        self.deviceId = deviceId
        self.name = name
        self.platform = platform
        self.enabled = enabled
        self.appVersion = appVersion
        self.pushReady = pushReady
        self.thisDevice = thisDevice
        self.createdAt = createdAt
        self.lastSeenAt = lastSeenAt
    }

    public var id: String { deviceId }
}

/// `GET /v1/devices`: every enrolled phone, enabled or disabled, oldest first.
public struct DevicesResponse: Codable, Sendable, Equatable {
    public var devices: [PhoneView]

    public init(devices: [PhoneView]) {
        self.devices = devices
    }
}

/// `PATCH /v1/devices/{device_id}`: a new name, enabled or disabled; only what changes.
public struct DeviceUpdateRequest: Codable, Sendable, Equatable {
    public var name: String?
    public var enabled: Bool?

    public init(name: String? = nil, enabled: Bool? = nil) {
        self.name = name
        self.enabled = enabled
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(name, forKey: .name)
        try c.encodeIfPresent(enabled, forKey: .enabled)
    }
}

/// `POST /v1/enrollment-codes`: a one-time code to add a phone, with the name it suggests.
/// Home Wi-Fi only; it works for 10 minutes.
public struct EnrollmentCodeRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case deviceName = "device_name"
    }

    public var deviceName: String

    public init(deviceName: String) {
        self.deviceName = deviceName
    }
}

/// The code to add a phone: typed on the new phone, or its `enroll_uri` scanned as a QR code
/// (the same `link://enroll` link the server's own codes use). Shown once, kept in memory
/// only, never stored or logged.
public struct EnrollmentCodeResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case code
        case enrollUri = "enroll_uri"
        case expiresAt = "expires_at"
    }

    public var code: String
    public var enrollUri: String
    public var expiresAt: String

    public init(code: String, enrollUri: String, expiresAt: String) {
        self.code = code
        self.enrollUri = enrollUri
        self.expiresAt = expiresAt
    }
}
