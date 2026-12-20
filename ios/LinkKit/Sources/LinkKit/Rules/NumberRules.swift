import Foundation

/// Set in the app's signed Info.plist. A server response cannot broaden the profile.
public enum DialingProfile: String, Sendable {
    case nlOdido = "nl-odido"
    case nlGeneric = "nl-generic"
    case beGeneric = "be-generic"
    case disabled

    public static let current = configured(Bundle.main.object(forInfoDictionaryKey: "LinkDialingProfile") as? String)

    static func configured(_ setting: String?) -> DialingProfile {
        guard let setting else { return .nlOdido } // Plain LinkKit builds predate the setting.
        return DialingProfile(rawValue: setting) ?? .disabled
    }

    public var hasVoicemailShortcut: Bool { self == .nlOdido }
    public var isDutch: Bool { self == .nlOdido || self == .nlGeneric }
    var destinationHint: String {
        switch self {
        case .nlOdido, .nlGeneric: "Only Dutch numbers are supported."
        case .beGeneric: "Use a Belgian mobile number starting with +32."
        case .disabled: "Calling is disabled by the dialing profile."
        }
    }
}

/// Why Link refuses an outbound number (contract 4.4). The raw values are the
/// server's `422` codes, so a refusal from the server reads the same as a local one.
public enum NumberRefusal: String, Sendable, CaseIterable {
    case invalid = "number_invalid"
    case emergency = "number_emergency_blocked"
    case premium = "number_premium_blocked"
    case international = "number_international_blocked"
    case notAllowed = "number_not_allowed"

    /// The line shown under the number on the keypad.
    public var message: String {
        switch self {
        case .emergency: "Emergency numbers can't be called from Link."
        case .premium: "Premium-rate numbers can't be called from Link."
        case .international: DialingProfile.current.destinationHint
        case .notAllowed: "This number can't be called from Link."
        case .invalid: "That isn't a phone number."
        }
    }

    public init?(code: String) { self.init(rawValue: code) }
}

public enum NumberCheck: Sendable, Equatable {
    case allowed(e164: String)
    case refused(NumberRefusal)
}

/// Port of contract.NormalizeOutbound, tested against the same outbound_numbers.json
/// and dialing_profiles.json as the service and Android.
public enum NumberRules {
    static let maxInput = 32
    static let emergencyNumbers: [StaticString] = ["112", "911", "+31112", "0031112"]
    static let emergency: Set<String> = Set(emergencyNumbers.map { "\($0)" })
    /// Odido's voicemail: the one short code Link dials (long press on 1).
    public static let voicemail = "1233"

    public static func normalizeOutbound(_ raw: String) -> NumberCheck {
        normalizeOutbound(raw, profile: .current)
    }

    static func normalizeOutbound(_ raw: String, profile: DialingProfile) -> NumberCheck {
        // Byte by byte, as the Go code does: any non-ASCII byte makes the number invalid.
        let u = raw.utf8
        if u.isEmpty || u.count > maxInput { return .refused(.invalid) }
        // The kept bytes, then (from `maxInput` on) the national form: on the stack.
        return withUnsafeTemporaryAllocation(of: UInt8.self, capacity: 2 * maxInput) { buf -> NumberCheck in
            var n = 0
            for byte in u {
                switch byte {
                case UInt8(ascii: " "), UInt8(ascii: "-"), UInt8(ascii: "."), UInt8(ascii: "("), UInt8(ascii: ")"):
                    continue
                case UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "*"), UInt8(ascii: "#"):
                    buf[n] = byte
                    n += 1
                case UInt8(ascii: "+") where n == 0:
                    buf[n] = byte
                    n += 1
                default:
                    return .refused(.invalid)
                }
            }
            return check(UnsafeBufferPointer(rebasing: buf[0..<n]), profile: profile, national: UnsafeMutableBufferPointer(rebasing: buf[maxInput...]))
        }
    }

    /// The rules after the separators are gone: `s` is ASCII digits, `*`, `#` and a leading
    /// `+`; `scratch` has room for its national form.
    private static func check(_ s: UnsafeBufferPointer<UInt8>, profile: DialingProfile, national scratch: UnsafeMutableBufferPointer<UInt8>) -> NumberCheck {
        let n = s.count
        if n < 2 { return .refused(.invalid) }
        @inline(__always) func starts(_ prefix: StaticString) -> Bool {
            let p = prefix.utf8Start, k = prefix.utf8CodeUnitCount
            guard n >= k else { return false }
            for i in 0..<k where s[i] != p[i] { return false }
            return true
        }
        @inline(__always) func equals(_ text: StaticString) -> Bool { n == text.utf8CodeUnitCount && starts(text) }
        for e in emergencyNumbers where equals(e) { return .refused(.emergency) }
        if equals("1233") { return profile.hasVoicemailShortcut ? .allowed(e164: voicemail) : .refused(.notAllowed) }
        if s[0] == UInt8(ascii: "*") || s[0] == UInt8(ascii: "#") { return .refused(.notAllowed) }
        if s.contains(where: { $0 == UInt8(ascii: "*") || $0 == UInt8(ascii: "#") }) { return .refused(.invalid) }

        if profile == .disabled { return .refused(.notAllowed) }
        if profile == .beGeneric {
            if n == 12, starts("+324"), (0x35...0x39).contains(s[4]) {
                // Only ASCII digits can remain after the checked prefix.
                return .allowed(e164: String(decoding: s, as: UTF8.self))
            }
            let digits = String(decoding: s, as: UTF8.self)
            if belgianEmergency.contains(digits) { return .refused(.emergency) }
            if belgianPremium(digits) { return .refused(.premium) }
            return .refused(starts("+") || (starts("00") && n > 2) ? .international : .notAllowed)
        }

        // The national form: "0" and what follows +31 or 0031, else the number itself.
        let cut: Int
        if starts("+31") {
            cut = 3
        } else if starts("0031") {
            cut = 4
        } else if s[0] == UInt8(ascii: "+") || (starts("00") && n > 2) {
            return .refused(.international)
        } else {
            cut = 0
        }
        let national: UnsafeBufferPointer<UInt8>
        if cut > 0 {
            scratch[0] = UInt8(ascii: "0")
            for i in cut..<n { scratch[1 + i - cut] = s[i] }
            national = UnsafeBufferPointer(rebasing: scratch[0..<(1 + n - cut)])
        } else {
            national = s
        }
        let m = national.count
        // Premium: 0900, 0906, 0909 and at least one more digit.
        if m >= 5, national[0] == UInt8(ascii: "0"), national[1] == UInt8(ascii: "9"), national[2] == UInt8(ascii: "0"),
           national[3] == UInt8(ascii: "0") || national[3] == UInt8(ascii: "6") || national[3] == UInt8(ascii: "9") {
            return .refused(.premium)
        }
        if allowedNational(national) {
            var e164 = "+31"
            e164.reserveCapacity(m + 2)
            e164 += String(decoding: UnsafeBufferPointer(rebasing: national[1...]), as: UTF8.self)
            return .allowed(e164: e164)
        }
        return .refused(cut > 0 ? .international : .notAllowed)
    }

    private static func allowedNational(_ n: UnsafeBufferPointer<UInt8>) -> Bool {
        guard !n.isEmpty, n[0] == UInt8(ascii: "0"), n.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) else { return false }
        // Freephone: 0800 + 4 to 7 digits.
        if n.count >= 4, n[1] == UInt8(ascii: "8"), n[2] == UInt8(ascii: "0"), n[3] == UInt8(ascii: "0") { return n.count >= 8 && n.count <= 11 }
        guard n.count == 10 else { return false }
        if n[1] >= UInt8(ascii: "1") && n[1] <= UInt8(ascii: "7") { return true }
        return n[1] == UInt8(ascii: "8") && (n[2] == UInt8(ascii: "5") || n[2] == UInt8(ascii: "8"))
    }

    /// What to say while the person is still typing: only refusals that more digits
    /// cannot fix (an emergency number, a premium or foreign prefix). Everything else
    /// is checked when the call button is pressed.
    public static func liveRefusal(_ raw: String) -> NumberRefusal? {
        liveRefusal(raw, profile: .current)
    }

    static func liveRefusal(_ raw: String, profile: DialingProfile) -> NumberRefusal? {
        let digits = String(raw.filter { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "*" || $0 == "#") })
        if emergency.contains(digits) { return .emergency }
        if profile == .disabled { return .notAllowed }
        if profile == .beGeneric {
            if belgianEmergency.contains(digits) { return .emergency }
            if belgianPremium(digits) { return .premium }
            if digits.hasPrefix("0") { return .international }
            if digits.hasPrefix("+"), !"+324".hasPrefix(digits) {
                guard digits.hasPrefix("+324"), let d = digits.dropFirst(4).first, "56789".contains(d) else {
                    return .international
                }
            }
            return nil
        }
        let national: String
        if digits.hasPrefix("+31") {
            national = "0" + digits.dropFirst(3)
        } else if digits.hasPrefix("0031") {
            national = "0" + digits.dropFirst(4)
        } else if digits.hasPrefix("+"), digits.count >= 2, !"+31".hasPrefix(digits) {
            return .international
        } else if digits.hasPrefix("00"), digits.count >= 3, !"0031".hasPrefix(digits) {
            return .international
        } else {
            national = digits
        }
        // As soon as 0900/0906/0909 is typed, before the number is complete.
        let n = Array(national)
        if n.count >= 4, national.hasPrefix("090"), "069".contains(n[3]) { return .premium }
        return nil
    }

    private static let belgianEmergency: Set<String> = [
        "100", "101", "+32100", "+32101", "+32112", "+32911", "0032100", "0032101", "0032112", "0032911",
    ]

    private static func belgianPremium(_ s: String) -> Bool {
        s.hasPrefix("090") || s.hasPrefix("+3290") || s.hasPrefix("003290")
    }
}

/// Dutch display formatting: "020 123 4567", "06 1234 5678", "0111 123 456".
public enum PhoneFormat {
    public enum Kind: Sendable { case mobile, landline, none }

    /// Two-digit area codes (after the trunk 0); every other geographic code has three digits.
    static let twoDigitAreas = [
        10, 13, 15, 20, 23, 24, 26, 30, 33, 35, 36, 38, 40, 43, 45, 46,
        50, 53, 55, 58, 70, 71, 72, 73, 74, 75, 76, 77, 78, 79,
    ]
    /// `twoDigitAreas` as bits 0–99 of two words.
    private static let twoDigitMask: (UInt64, UInt64) = twoDigitAreas.reduce((0, 0)) { m, a in
        a < 64 ? (m.0 | 1 << UInt64(a), m.1) : (m.0, m.1 | 1 << UInt64(a - 64))
    }

    /// The digits `a` and `b` (ASCII) are a two-digit area code.
    @inline(__always)
    static func twoDigitArea(_ a: UInt8, _ b: UInt8) -> Bool {
        guard a >= 0x30, a <= 0x39, b >= 0x30, b <= 0x39 else { return false }
        let v = Int(a - 0x30) * 10 + Int(b - 0x30)
        return v < 64 ? twoDigitMask.0 & (1 << UInt64(v)) != 0 : twoDigitMask.1 & (1 << UInt64(v - 64)) != 0
    }

    @inline(__always)
    private static func compactByte(_ b: UInt8) -> Bool {
        (b >= 0x30 && b <= 0x39) || b == UInt8(ascii: "+") || b == UInt8(ascii: "*") || b == UInt8(ascii: "#")
    }

    /// +31… or 0031… to the national 0… form; anything else unchanged.
    public static func toNational(_ number: String) -> String {
        guard DialingProfile.current.isDutch else { return number }
        if number.hasPrefix("+31") { return "0" + number.dropFirst(3) }
        if number.hasPrefix("0031") { return "0" + number.dropFirst(4) }
        return number
    }

    /// Formats a full or partial number as it is typed or shown.
    public static func format(_ input: String) -> String {
        if !DialingProfile.current.isDutch {
            return String(input.filter { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "*" || $0 == "#") })
        }
        // ASCII (every number Link has): byte by byte. Anything else keeps the rules on
        // characters, where "1" with a combining accent is one character and no digit.
        guard input.utf8.allSatisfy({ $0 < 0x80 }) else { return formatCharacters(input) }
        var compact: [UInt8] = []
        compact.reserveCapacity(input.utf8.count)
        for b in input.utf8 where compactByte(b) { compact.append(b) }
        if compact.isEmpty { return "" }
        let cut = compact.starts(with: "+31".utf8) ? 3 : compact.starts(with: "0031".utf8) ? 4 : 0
        if cut > 0 {
            if compact.count == cut { return String(decoding: compact, as: UTF8.self) }
            var national: [UInt8] = [UInt8(ascii: "0")]
            national += compact[cut...]
            var out = Array(compact[0..<cut])
            out.append(UInt8(ascii: " "))
            out += formatNational(national).dropFirst()
            return String(decoding: out, as: UTF8.self)
        }
        if compact[0] != UInt8(ascii: "0") || compact.contains(where: { $0 < 0x30 || $0 > 0x39 }) {
            return String(decoding: compact, as: UTF8.self)
        }
        return String(decoding: formatNational(compact), as: UTF8.self)
    }

    /// The national number in groups (ASCII bytes).
    static func formatNational(_ n: [UInt8]) -> [UInt8] {
        if n.count < 3 { return n }
        let groups: (Int, Int, Int)
        if n[0] == UInt8(ascii: "0") && n[1] == UInt8(ascii: "6") {
            groups = (2, 4, 4)
        } else if n[0] == UInt8(ascii: "0") && n[1] == UInt8(ascii: "8") && (n[2] == UInt8(ascii: "5") || n[2] == UInt8(ascii: "8")) {
            groups = (3, 3, 4)
        } else if n.starts(with: "0800".utf8), n.count <= 9 {
            // Short freephone numbers: "0800 1234", "0800 12345".
            groups = (4, 5, 0)
        } else if n[1] == UInt8(ascii: "8") || n[1] == UInt8(ascii: "9") {
            groups = (4, 3, 3)
        } else if twoDigitArea(n[1], n[2]) {
            groups = (3, 3, 4)
        } else {
            groups = (4, 3, 3)
        }
        let sizes = groups.2 == 0 ? [groups.0, groups.1] : [groups.0, groups.1, groups.2]
        var out: [UInt8] = []
        out.reserveCapacity(n.count + 2)
        var i = 0
        for (index, size) in sizes.enumerated() {
            if i >= n.count { break }
            let end = index == sizes.count - 1 ? n.count : min(n.count, i + size)
            if index > 0 { out.append(UInt8(ascii: " ")) }
            out += n[i..<end]
            i = end
        }
        return out
    }

    /// `format` on characters, for text that isn't ASCII.
    static func formatCharacters(_ input: String) -> String {
        let compact = String(input.filter { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "*" || $0 == "#") })
        if compact.isEmpty { return "" }
        if compact.hasPrefix("+31") || compact.hasPrefix("0031") {
            let prefix = compact.hasPrefix("+31") ? "+31" : "0031"
            let rest = String(compact.dropFirst(prefix.count))
            if rest.isEmpty { return prefix }
            let national = formatNational("0" + rest)
            return prefix + " " + national.dropFirst()
        }
        if !compact.hasPrefix("0") || compact.contains(where: { !$0.isNumber }) { return compact }
        return formatNational(compact)
    }

    /// A number as Recents and the call screens show it: national form, grouped; Odido's
    /// voicemail (`1233`) as "Voicemail".
    public static func display(_ e164: String) -> String {
        if DialingProfile.current.hasVoicemailShortcut, e164 == NumberRules.voicemail { return "Voicemail" }
        return format(toNational(e164))
    }

    /// "Mobile", "Landline" or nothing, from the number alone.
    public static func kind(_ number: String) -> Kind {
        if !DialingProfile.current.isDutch {
            if case .allowed = NumberRules.normalizeOutbound(number) { return .mobile }
            return .none
        }
        guard number.utf8.allSatisfy({ $0 < 0x80 }) else { return kindCharacters(number) }
        var c: [UInt8] = []
        c.reserveCapacity(number.utf8.count)
        for b in number.utf8 where (b >= 0x30 && b <= 0x39) || b == UInt8(ascii: "+") { c.append(b) }
        // The national form: "0" and what follows +31 or 0031, else the digits as they are.
        let cut = c.starts(with: "+31".utf8) ? 3 : c.starts(with: "0031".utf8) ? 4 : 0
        let length = cut > 0 ? 1 + c.count - cut : c.count
        guard length >= 3 else { return .none }
        let first = cut > 0 ? UInt8(ascii: "0") : c[0]
        let second = cut > 0 ? c[cut] : c[1]
        guard first == UInt8(ascii: "0") else { return .none }
        if second == UInt8(ascii: "6") { return .mobile }
        if second == UInt8(ascii: "8") || second == UInt8(ascii: "9") { return .none }
        if second >= UInt8(ascii: "1") && second <= UInt8(ascii: "7") { return .landline }
        return .none
    }

    /// `kind` on characters, for text that isn't ASCII.
    static func kindCharacters(_ number: String) -> Kind {
        let n = Array(toNational(String(number.filter { $0.isASCII && ($0.isNumber || $0 == "+") })))
        guard n.count >= 3, n[0] == "0" else { return .none }
        if n[1] == "6" { return .mobile }
        if n[1] == "8" || n[1] == "9" { return .none }
        if n[1] >= "1" && n[1] <= "7" { return .landline }
        return .none
    }

    public static func kindLabel(_ number: String) -> String? {
        switch kind(number) {
        case .mobile: "Mobile"
        case .landline: "Landline"
        case .none: nil
        }
    }

    static func formatNational(_ number: String) -> String {
        let n = Array(number)
        if n.count < 3 { return number }
        let groups: [Int]
        if number.hasPrefix("06") {
            groups = [2, 4, 4]
        } else if number.hasPrefix("085") || number.hasPrefix("088") {
            groups = [3, 3, 4]
        } else if number.hasPrefix("0800"), n.count <= 9 {
            // Short freephone numbers: "0800 1234", "0800 12345".
            groups = [4, 5]
        } else if n[1] == "8" || n[1] == "9" {
            groups = [4, 3, 3]
        } else if let a = n[1].asciiValue, let b = n[2].asciiValue, twoDigitArea(a, b) {
            groups = [3, 3, 4]
        } else {
            groups = [4, 3, 3]
        }
        var out: [String] = []
        var i = 0
        for (index, size) in groups.enumerated() {
            if i >= n.count { break }
            let last = index == groups.count - 1
            let end = last ? n.count : min(n.count, i + size)
            out.append(String(n[i..<end]))
            i = end
        }
        return out.joined(separator: " ")
    }
}

/// Port of `contract.RedactNumber`: the only form a number may take in a log line.
public enum Redact {
    public static func number(_ n: String?) -> String {
        guard let n, !n.isEmpty else { return "(none)" }
        if !n.allSatisfy({ $0.isASCII && ($0.isNumber || $0 == "+") }) { return "(withheld)" }
        if n.count <= 6 { return String(repeating: "*", count: n.count) }
        return String(n.prefix(3)) + String(repeating: "*", count: n.count - 5) + String(n.suffix(2))
    }
}
