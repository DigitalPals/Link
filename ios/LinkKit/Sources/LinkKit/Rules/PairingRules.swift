import Foundation

/// Six ASCII digits typed on Link's own PIN pad. Held in memory only, never logged: its
/// description shows how many digits it has, not which.
public struct PinEntry: Sendable, Equatable {
    public static let length = 6

    private var digits: [UInt8] = []

    public init() {}

    /// How many digits are typed.
    public var count: Int { digits.count }
    public var isComplete: Bool { digits.count == Self.length }
    /// The PIN as sent; only meaningful once complete.
    public var value: String { String(decoding: digits, as: UTF8.self) }

    /// Adds an ASCII digit; anything else, or a seventh digit, is ignored. True when it was added.
    @discardableResult
    public mutating func type(_ c: Character) -> Bool {
        guard digits.count < Self.length, let a = c.asciiValue, a >= 0x30, a <= 0x39 else { return false }
        digits.append(a)
        return true
    }

    public mutating func delete() {
        guard !digits.isEmpty else { return }
        digits[digits.count - 1] = 0
        digits.removeLast()
    }

    /// Overwrites the digits before forgetting them.
    public mutating func clear() {
        for i in digits.indices { digits[i] = 0 }
        digits.removeAll()
    }

    /// Exactly six ASCII digits ("012345"): what the server takes.
    public static func isValid(_ pin: String) -> Bool {
        pin.utf8.count == length && pin.utf8.allSatisfy { $0 >= 0x30 && $0 <= 0x39 }
    }
}

extension PinEntry: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "PinEntry(\(count) of \(Self.length))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["count": count]) }
}

/// Finding Link on the home Wi-Fi: Bonjour's `_link-phone._tcp` answers, of which only a
/// literal home LAN address on port 8443 is tried. Names and TXT records are ignored.
public enum HomeServer {
    /// The Bonjour service Link announces (`_link-phone._tcp.local.`).
    public static let serviceType = "_link-phone._tcp"
    public static let port = 8443

    /// A discovery hint or typed IP, never a trust decision.
    public static func candidate(host: String, port: Int) -> String? {
        guard port == Self.port, ServerAddress.isLANAddress(host) else { return nil }
        return "https://\(host):\(port)/"
    }

    /// Only a bounded list of distinct private addresses.
    public static func candidates(_ found: [DiscoveredService]) -> [String] {
        var out: [String] = []
        for s in found {
            if out.count >= 4 { break }
            guard let c = candidate(host: s.host, port: s.port), !out.contains(c) else { continue }
            out.append(c)
        }
        return out
    }

    /// First 12 characters in groups of four, as printed on the console.
    public static func fingerprint(_ pin: String) -> String { Pins.displayPrefix(pin) }
}

/// One Bonjour answer, resolved: an address and a port as the network gave them.
public struct DiscoveredService: Sendable, Equatable {
    public var host: String
    public var port: Int

    public init(host: String, port: Int) {
        self.host = host
        self.port = port
    }
}

/// The words of joining with a PIN and of Settings › Manage phones › PIN, the same as Android's
/// `LanPairing`.
public enum PairingText {
    // Welcome
    public static let connectAtHome = "Connect at home"
    public static let welcomeTitle = "Home Wi-Fi, Tailscale off"
    public static let welcomeBody = "Already have a PIN? Find Link and compare its key before entering the six digits."
    public static let welcomeCodeIntro = "For the first phone, run on the server"

    // Finding Link
    public static let searching = "Looking for Link on this Wi-Fi…"
    public static let searchingHint = "Be on the home Wi-Fi with Tailscale off."
    public static let notFound = "No Link server found"
    public static let notFoundBody = "Join your home Wi-Fi and turn Tailscale off. Search again or enter the server’s private IPv4 address."
    public static let address = "Server IP address"
    public static let lookUp = "Check address"
    public static let invalidAddress = "Enter a private IPv4 address, such as 192.168.1.20."
    public static let searchAgain = "Search again"
    public static let useCode = "Use an enrollment code"

    // Found
    public static let foundUnknown = "Compare this key first"
    public static let foundUnknownBody =
        "Compare all 12 characters with the server console or Settings › Manage phones on a paired phone."
    public static let keyLabel = "Server key"
    public static let keyMatches = "Key matches, connect"
    public static let keyDifferent = "Key is different"
    public static let notYours = "That wasn't your Link server. No PIN was sent."

    // The PIN
    public static let createTitle = "Create a PIN"
    public static let createBody = "Six digits. Other phones enter it to join Link at home."
    public static let confirmTitle = "Enter it again"
    public static let confirmBody = "The same six digits, to be sure."
    public static let enterTitle = "Enter the PIN"
    public static let enterBody = "The six-digit PIN of your Link. A phone that uses Link can change it in Settings › Manage phones."
    public static let noMatch = "The PINs didn't match. Create it again."

    // Can't join with a PIN
    public static let lockedTitle = "Link needs a PIN first"
    public static let lockedBody =
        "First phone? Use the enrollment code from the server console. Otherwise, set a PIN in Settings › Manage phones on a paired phone."
    public static let checkAgain = "Check again"
    public static let olderTitle = "This Link server is older"
    public static let olderBody = "It can't add phones with a PIN yet. Add this phone with an enrollment code instead."

    // Refusals
    public static let unreachable = "Can't reach the Link server. At home on Wi-Fi, with Tailscale off?"
    public static let pinMismatch = "This isn't your Link server."
    public static let homeOnly = "Only on home Wi-Fi. Turn Tailscale off, then try again."
    public static let wrongPin = "That PIN isn't right. Try again."
    public static let setUpMeanwhile = "Link is already set up. Enter the PIN chosen during setup."
    public static let noPinNow = "Link has no PIN any more. Create one."
    public static let deviceLimit = "Link already has 8 phones. Remove one on another phone first."
    public static let badPin = "Use six digits."
    public static let incomplete = "The server's answer was incomplete. Try again."

    public static func refused(_ code: String) -> String { "The Link server refused this phone (\(code))." }

    /// `429`: "Too many tries. Try again in 2 minutes."
    public static func tooMany(_ retryAfterS: Int?) -> String {
        let s = retryAfterS ?? 60
        if s == 1 { return "Link is busy. Try again in a second." }
        let wait = s < 90 ? "\(s) seconds" : "\((s + 59) / 60) minutes"
        return "Too many tries. Try again in \(wait)."
    }

    /// For VoiceOver: "3 of 6 digits entered".
    public static func spokenCount(_ entered: Int) -> String { "\(entered) of \(PinEntry.length) digits entered" }

    /// The key for VoiceOver, one character at a time ("Server key a d 9 u, w J z x, …").
    public static func spokenKey(_ pin: String) -> String {
        "Server key " + HomeServer.fingerprint(pin).split(separator: " ").map { $0.map(String.init).joined(separator: " ") }.joined(separator: ", ")
    }

    // Settings › Manage phones › PIN
    public static let phonesGroup = "Joining at home"
    public static let pinRow = "PIN for new phones"

    public static func pinSubtitle(_ s: PairingPinStatus) -> String {
        switch s {
        case .set: "Set · new phones enter it on home Wi-Fi"
        case .notSet: "Not set · new phones need a code"
        case .homeOnly: "Shows on home Wi-Fi"
        case .unknown, .unreachable, .older: "Can't check now"
        }
    }

    public static let setPin = "Set"
    public static let changePin = "Change"
    public static let keyFooter = "A new phone shows this key when it finds Link at home. Compare them before you enter the PIN there."
    public static let addWithPin =
        "Open Link on the new phone on home Wi-Fi. Compare the server key, then enter your PIN."

    public static let setTitle = "Set a PIN"
    public static let changeTitle = "Change PIN"
    public static let currentTitle = "Current PIN"
    public static let currentBody = "Enter the PIN new phones use now."
    public static let newTitle = "New PIN"
    public static let newBody = "Six digits. New phones enter it on the home Wi-Fi to join Link."
    public static let againTitle = "Enter it again"
    public static let againBody = "The same six digits, to be sure."
    public static let wrongCurrent = "That's not the current PIN. Try again."
    public static let noMatchNew = "The PINs didn't match. Enter the new PIN again."
    public static let setMeanwhile = "A PIN is already set. Enter it to change it."
    public static let pinSaved = "PIN saved. New phones enter it at home."

    /// Why `POST` or `PUT /v1/pairing` didn't work. `403 forbidden` (a wrong PIN, or a mode that
    /// changed meanwhile) is told apart by the caller.
    public static func problem(_ e: APIError) -> String {
        if e.code == "home_lan_only" { return homeOnly }
        if e.httpStatus == 429 || e.code == "rate_limited" { return tooMany(e.retryAfterS) }
        if e.code == "device_limit_reached" { return deviceLimit }
        if e.httpStatus == 422 || e.code == "invalid_field" { return badPin }
        if e.httpStatus == 403 { return wrongPin }
        return refused(e.code)
    }

    /// Link is busy with another PIN operation: it asks to try again in a second (`429` with
    /// `Retry-After: 1`). The app does so once by itself.
    public static func isBusy(_ e: APIError) -> Bool {
        (e.httpStatus == 429 || e.code == "rate_limited") && (e.retryAfterS ?? 0) >= 1 && (e.retryAfterS ?? 0) <= 1
    }
}
