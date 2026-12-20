import Foundation

// `GET /v1/gateway` and `PATCH /v1/gateway` (contract 4.10), as far as this app uses them:
// Settings › Gateway › This Pixel, the owner's saved choices for the paired Pixel and what
// the Pixel reports back. Pairing, the route switches and remote control stay Android's.
// Fixed states and numbers only: never a number, name, address or token. Enumerations
// travel as strings and are read through typed accessors, so a value added later is
// `.unknown`.

/// One of the Pixel's managed settings, as the Pixel reports it: `off` (Link isn't managing it),
/// `applied`, `pending` (not applied yet), `changed` (someone changed it on the Pixel after Link
/// applied it), `unavailable` (this Pixel can't do it).
public enum PixelSettingState: String, Sendable, CaseIterable {
    case off, applied, pending, changed, unavailable, unknown
}

/// The Pixel's screen: on, off, or dozing (the always-on display).
public enum PixelDisplay: String, Sendable, CaseIterable { case on, off, doze, unknown }

/// The Pixel's power: fine, hot, unplugged, or draining (plugged in but losing charge).
public enum PixelPower: String, Sendable, CaseIterable { case ok, hot, unplugged, draining, unknown }

/// The Pixel's own report on its managed settings and its health, only while its report to
/// Link is fresh. `revision` is the saved choices it last saw; the counters (`screenOnS`,
/// `wakes`) run from when Link Gateway started watching; `tempDeciC` is tenths of a degree
/// Celsius, absent when Android gave none.
public struct PixelManagementReport: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case revision, silent, screen, media, consent, root, unlocked, spam, standby, display, wakes, power
        case screenOnS = "screen_on_s"
        case tempDeciC = "temp_deci_c"
    }

    public var revision: String
    public var silent: String
    public var screen: String
    public var media: String
    /// The owner allowed Link to manage this Pixel on the Pixel itself (Link Gateway › Recovery).
    public var consent: Bool
    /// The call helper is running as root or the last settings access succeeded.
    public var root: Bool
    /// The Pixel was unlocked once since it started, as required for texts.
    public var unlocked: Bool
    /// Link Gateway may read Google Phone's spam labels.
    public var spam: Bool
    /// Gateway holds a partial wake lock. The screen can still turn off.
    public var standby: Bool
    public var display: String
    public var screenOnS: Int
    public var wakes: Int
    public var power: String
    public var tempDeciC: Int?

    public init(
        revision: String, silent: String = "off", screen: String = "off", media: String = "off", consent: Bool = true, root: Bool = true,
        unlocked: Bool = true, spam: Bool = false, standby: Bool = false, display: String = "off", screenOnS: Int = 0, wakes: Int = 0,
        power: String = "ok", tempDeciC: Int? = nil
    ) {
        self.revision = revision
        self.silent = silent
        self.screen = screen
        self.media = media
        self.consent = consent
        self.root = root
        self.unlocked = unlocked
        self.spam = spam
        self.standby = standby
        self.display = display
        self.screenOnS = screenOnS
        self.wakes = wakes
        self.power = power
        self.tempDeciC = tempDeciC
    }

    public var displayValue: PixelDisplay { wire(display, PixelDisplay.unknown) }
    public var powerValue: PixelPower { wire(power, PixelPower.unknown) }

    /// What the Pixel says of one setting.
    public func state(_ setting: PixelSetting) -> PixelSettingState {
        switch setting {
        case .silent: wire(silent, PixelSettingState.unknown)
        case .screen: wire(screen, PixelSettingState.unknown)
        case .media: wire(media, PixelSettingState.unknown)
        }
    }
}

/// `management` in `GET /v1/gateway`, for a paired Pixel on a Link that has it: the owner's
/// saved choices at `revision` (16 lowercase hex characters, Link's), and the Pixel's
/// report while it is fresh.
public struct PixelManagement: Codable, Sendable, Equatable {
    public var revision: String
    public var silent: Bool
    public var screen: Bool
    public var media: Bool
    public var report: PixelManagementReport?

    public init(revision: String, silent: Bool = false, screen: Bool = false, media: Bool = false, report: PixelManagementReport? = nil) {
        self.revision = revision
        self.silent = silent
        self.screen = screen
        self.media = media
        self.report = report
    }

    /// The saved choice for one setting.
    public func saved(_ setting: PixelSetting) -> Bool {
        switch setting {
        case .silent: silent
        case .screen: screen
        case .media: media
        }
    }

    /// The same choices with one changed.
    public func setting(_ setting: PixelSetting, _ on: Bool) -> PixelManagement {
        var m = self
        switch setting {
        case .silent: m.silent = on
        case .screen: m.screen = on
        case .media: m.media = on
        }
        return m
    }

    /// At least one setting is saved on.
    public var anyOn: Bool { silent || screen || media }
}

/// The Pixel's fresh report to Link, as far as This Pixel uses it: how old it is (whole
/// seconds since Link's challenge, 0–29).
public struct GatewayPixel: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case ageS = "age_s"
    }

    public var ageS: Int

    public init(ageS: Int) {
        self.ageS = ageS
    }
}

/// `GET /v1/gateway`, and the answer to a `PATCH`: the pairing's `state`, the Pixel's fresh
/// report (`pixel`, absent once it is 30 s old), when Link last heard from it, which Link
/// Gateway it runs, and `management` (paired only, on a Link that has it). The rest is
/// Android's and not read here.
public struct GatewayStatus: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case state, pixel, management
        case lastSeenAt = "last_seen_at"
        case appVersion = "app_version"
    }

    public var state: String
    public var pixel: GatewayPixel?
    public var lastSeenAt: String?
    public var appVersion: String?
    public var management: PixelManagement?

    public init(state: String, pixel: GatewayPixel? = nil, lastSeenAt: String? = nil, appVersion: String? = nil, management: PixelManagement? = nil) {
        self.state = state
        self.pixel = pixel
        self.lastSeenAt = lastSeenAt
        self.appVersion = appVersion
        self.management = management
    }

    public var stateValue: GatewayPairing { wire(state, GatewayPairing.unknown) }

    /// This Pixel's choices, only for a paired Pixel (the old trial's pairing has none).
    public var managed: PixelManagement? { stateValue == .paired ? management : nil }
}

/// The fields of `management` a `PATCH /v1/gateway` sends: always the `revision` the change
/// was made from, then either the one setting changed (all three to restore) or `reapply`
/// (always true) to apply the saved choices again. Nothing else: the route switches go in
/// their own requests.
public struct PixelManagementPatch: Codable, Sendable, Equatable {
    public var revision: String
    public var silent: Bool?
    public var screen: Bool?
    public var media: Bool?
    public var reapply: Bool?

    public init(revision: String, silent: Bool? = nil, screen: Bool? = nil, media: Bool? = nil, reapply: Bool? = nil) {
        self.revision = revision
        self.silent = silent
        self.screen = screen
        self.media = media
        self.reapply = reapply
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(revision, forKey: .revision)
        try c.encodeIfPresent(silent, forKey: .silent)
        try c.encodeIfPresent(screen, forKey: .screen)
        try c.encodeIfPresent(media, forKey: .media)
        try c.encodeIfPresent(reapply, forKey: .reapply)
    }
}

/// `PATCH /v1/gateway` with `management` as its only key.
public struct GatewayManagementRequest: Codable, Sendable, Equatable {
    public var management: PixelManagementPatch

    public init(management: PixelManagementPatch) {
        self.management = management
    }
}
