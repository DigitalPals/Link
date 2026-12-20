import Foundation

// `GET /v1/status` (contract 4.11): Link's health for the Status screen, and the Pixel's
// mobile reception. Fixed states and numbers only: never a phone number, token, SIM, cell
// or other identifier. Enumerations travel as strings and are read through the typed
// accessors, so a value added later degrades to `.unknown`.

/// How calls to the number reach Link: always through the Pixel (`gateway`), paired or not.
/// Any other value (an older server's `fritzbox`) is `.unknown`.
public enum LineRoute: String, Sendable, CaseIterable { case gateway, unknown }

/// The last check of the Pixel's SIP registration.
public enum LineRegistration: String, Sendable, CaseIterable { case registered, unregistered, unknown }

/// The Link Gateway's pairing (GET /v1/gateway's `state`).
public enum GatewayPairing: String, Sendable, CaseIterable {
    case unavailable, empty, invited, claimed, paired, legacyTrial = "legacy_trial", unknown

    /// A Pixel is paired (the old trial's pairing counts).
    public var paired: Bool { self == .paired || self == .legacyTrial }
}

/// Calls or texts through the Gateway.
public enum GatewayRoute: String, Sendable, CaseIterable {
    case off, unavailable, offline, notReady = "not_ready", ready, unknown
}

/// The Pixel's mobile service: in service, out of service, emergency calls only, radio off.
public enum RadioService: String, Sendable, CaseIterable {
    case inService = "in", out, emergency, off, unknown
}

/// The Pixel's network: 5G standalone, 5G on 4G, 4G, 3G, 2G, none.
public enum RadioTech: String, Sendable, CaseIterable {
    case nr, nrNsa = "nr_nsa", lte, umts, gsm, none, unknown
}

/// The Pixel's power.
public enum GatewayCharge: String, Sendable, CaseIterable { case charging, full, paused, unplugged, unknown }

/// The Pixel's reception while its report is fresh. `level` is Android's 0–4 bars; `rsrp`,
/// `rsrq` and `sinr` (dBm, dB, dB) only on 4G and 5G, when Android gives them.
public struct GatewayRadio: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case service, level, rat, rsrp, rsrq, sinr, roaming
        case ageS = "age_s"
    }

    public static let maxLevel = 4

    public var service: String
    public var level: Int
    public var rat: String
    public var rsrp: Int?
    public var rsrq: Int?
    public var sinr: Int?
    public var roaming: Bool
    public var ageS: Int

    public init(service: String, level: Int, rat: String, rsrp: Int? = nil, rsrq: Int? = nil, sinr: Int? = nil, roaming: Bool, ageS: Int) {
        self.service = service
        self.level = level
        self.rat = rat
        self.rsrp = rsrp
        self.rsrq = rsrq
        self.sinr = sinr
        self.roaming = roaming
        self.ageS = ageS
    }

    public var serviceValue: RadioService { wire(service, RadioService.unknown) }
    public var ratValue: RadioTech { wire(rat, RadioTech.unknown) }
}

/// Five minutes of the Pixel's reception: the fewest and most bars, the usual network, and
/// whether any sample had no service. `at` is its start, on a 5-minute boundary (UTC).
public struct GatewayRadioBucket: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case at, low, high, rat
        case noService = "no_service"
    }

    public var at: String
    public var low: Int
    public var high: Int
    public var rat: String
    public var noService: Bool

    public init(at: String, low: Int, high: Int, rat: String, noService: Bool) {
        self.at = at
        self.low = low
        self.high = high
        self.rat = rat
        self.noService = noService
    }
}

/// The Pixel battery's health, as Android reports it.
public enum GatewayBatteryHealth: String, Sendable, CaseIterable {
    case good, overheat, dead, overVoltage = "over_voltage", cold, failure, unknown
}

/// Whether the Pixel limits its charge (battery care): on, off (it charges to 100%), or
/// unavailable (it can't: no root, or a Pixel without the charger's settings).
public enum GatewayBatteryCare: String, Sendable, CaseIterable { case on, off, unavailable, unknown }

/// The Pixel's battery: `deciC` is tenths of a degree Celsius. `health`, `cycles`, `care` and
/// `careLimitPercent` come from a Gateway that reports its battery (0.14 and later); `health`
/// and `care` come together, `careLimitPercent` only while `care` is on.
public struct GatewayBattery: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case percent, charge, health, cycles, care
        case deciC = "deci_c"
        case careLimitPercent = "care_limit_percent"
    }

    public var percent: Int
    public var charge: String
    public var deciC: Int
    public var health: String?
    public var cycles: Int?
    public var care: String?
    public var careLimitPercent: Int?

    public init(
        percent: Int, charge: String, deciC: Int, health: String? = nil, cycles: Int? = nil, care: String? = nil, careLimitPercent: Int? = nil
    ) {
        self.percent = percent
        self.charge = charge
        self.deciC = deciC
        self.health = health
        self.cycles = cycles
        self.care = care
        self.careLimitPercent = careLimitPercent
    }

    public var chargeValue: GatewayCharge { wire(charge, GatewayCharge.unknown) }
    /// Nil from a Gateway that doesn't report it.
    public var healthValue: GatewayBatteryHealth? { health.map { wire($0, GatewayBatteryHealth.unknown) } }
    /// Nil from a Gateway that doesn't report it.
    public var careValue: GatewayBatteryCare? { care.map { wire($0, GatewayBatteryCare.unknown) } }
}

/// link-callsvc itself.
public struct ServerHealth: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case version
        case startedAt = "started_at"
        case ariConnected = "ari_connected"
        case storageWritable = "storage_writable"
        case activeCalls = "active_calls"
    }

    public var version: String
    public var startedAt: String
    public var ariConnected: Bool
    public var storageWritable: Bool
    public var activeCalls: Int
}

/// The phone line: its route (the Pixel) and registration, texts, and the line issues
/// announced to the phones (`line.status`) and not yet restored.
public struct LineHealth: Codable, Sendable, Equatable {
    public var route: String
    public var registration: String
    public var sms: String
    public var issues: [String]

    public var routeValue: LineRoute { wire(route, LineRoute.unknown) }
    public var registrationValue: LineRegistration { wire(registration, LineRegistration.unknown) }
    public var smsValue: SMSAvailability { wire(sms, SMSAvailability.unknown) }
}

/// The Gateway's part of the status.
public struct GatewayHealth: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case state, online, calls, sms, radio, battery
        case lastSeenAt = "last_seen_at"
        case appVersion = "app_version"
        case radioHistory = "radio_history"
    }

    public var state: String
    /// A report under 30 seconds old.
    public var online: Bool
    public var calls: String
    public var sms: String
    public var lastSeenAt: String?
    public var appVersion: String?
    public var radio: GatewayRadio?
    /// Oldest first, only buckets with a sample; memory only on Link (empty after a restart).
    public var radioHistory: [GatewayRadioBucket]
    public var battery: GatewayBattery?

    public init(
        state: String, online: Bool, calls: String, sms: String, lastSeenAt: String? = nil, appVersion: String? = nil,
        radio: GatewayRadio? = nil, radioHistory: [GatewayRadioBucket] = [], battery: GatewayBattery? = nil
    ) {
        self.state = state
        self.online = online
        self.calls = calls
        self.sms = sms
        self.lastSeenAt = lastSeenAt
        self.appVersion = appVersion
        self.radio = radio
        self.radioHistory = radioHistory
        self.battery = battery
    }

    public var stateValue: GatewayPairing { wire(state, GatewayPairing.unknown) }
    public var callsValue: GatewayRoute { wire(calls, GatewayRoute.unknown) }
    public var smsValue: GatewayRoute { wire(sms, GatewayRoute.unknown) }
}

/// One enabled phone: no ID or token.
public struct PhoneHealth: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case name, platform
        case appVersion = "app_version"
        case pushReady = "push_ready"
        case thisDevice = "this_device"
        case lastSeenAt = "last_seen_at"
    }

    public var name: String
    /// `android` or `ios`.
    public var platform: String
    public var appVersion: String
    /// Link can ring it.
    public var pushReady: Bool
    /// The phone asking.
    public var thisDevice: Bool
    public var lastSeenAt: String?
}

/// `GET /v1/status`: read every 5 s while the Status screen shows; an older server answers 404.
public struct StatusResponse: Codable, Sendable, Equatable {
    public var server: ServerHealth
    public var line: LineHealth
    public var gateway: GatewayHealth
    public var phones: [PhoneHealth]
}
