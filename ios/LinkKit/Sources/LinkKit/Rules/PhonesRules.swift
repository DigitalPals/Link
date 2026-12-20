import Foundation

/// The answer of the check before Phones opens: a fingerprint, face or the phone's passcode
/// (iOS: `LAContext` `deviceOwnerAuthentication`). Anything but `passed` keeps Phones shut.
public enum OwnerCheck: Sendable, Equatable {
    case passed
    /// The person cancelled (or another app came in front): nothing to say.
    case cancelled
    /// The phone has no passcode, so there's nothing to check with: Phones stays shut.
    case noScreenLock
    /// Face ID or Touch ID locked out, or the check failed some other way.
    case failed
}

/// The words of Settings › Phones and its rules (contract 4.13): the rows, the check, the
/// name a phone may have, and every refusal in plain English.
public enum PhonesRules {
    /// A name is 1 to 64 characters of text without control characters (contract `validText`).
    public static let maxName = 64
    /// The most phones that can be enabled at once (contract `MaxEnabledDevices`).
    public static let maxEnabled = 8

    public static let checkReason = "Check it's you before you manage the phones that use Link."
    public static let setScreenLock = "Set a screen lock to manage phones"
    public static let checkFailed = "Couldn't check it's you. Try again."
    public static let unreachable = "Can't reach the Link server."
    public static let paused = "This phone is paused on the server."
    public static let serverProblem = "The Link server had a problem. Try again."
    public static let readRefused = "Can't read the phones from Link."
    public static let changeRefused = "Link refused this change."
    public static let thisPhone = "This is the phone you're using. Disable or remove it from another phone, or sign out here."
    /// Away from home, or at home with Tailscale on (its router hides that the phone is home).
    public static let homeOnly = "Only on home Wi-Fi, without Tailscale. Turn Tailscale off, then try again."
    public static let tooMany = "Link allows 8 phones at once. Disable or remove one first."
    public static let gone = "That phone is no longer on Link."
    public static let badName = "Give it a name of 1 to 64 characters."
    public static let newer = "Phones need a newer Link server"

    /// What the check's answer says on the screen; nil when there's nothing to say.
    public static func message(_ check: OwnerCheck) -> String? {
        switch check {
        case .passed, .cancelled: nil
        case .noScreenLock: setScreenLock
        case .failed: checkFailed
        }
    }

    /// The name as it would be sent (spaces around it trimmed), or nil when Link would refuse it.
    public static func name(_ raw: String) -> String? {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, name.count <= maxName else { return nil }
        guard !name.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) else { return nil }
        return name
    }

    /// Why a request about the phones failed, in plain words (codes and fields go to the log).
    public static func message(_ e: APIError) -> String {
        switch e.code {
        case "device_self": thisPhone
        case "home_lan_only": homeOnly
        case "device_limit_reached": tooMany
        case "device_disabled": paused
        case "not_found": gone
        case "invalid_field" where e.field == "name" || e.field == "device_name": badName
        case "rate_limited":
            waitIsLong(e.retryAfterS) ? "Too many changes. Try again in \(minutes(e.retryAfterS))." : "Too many changes in a short time. Try again in \(e.retryAfterS ?? 60) s."
        default: e.httpStatus >= 500 ? serverProblem : changeRefused
        }
    }

    /// How many codes a phone may make in an hour (contract `AppEnrollmentCodesPerDevice`).
    public static let codesPerHour = 5

    /// Why a code couldn't be made. Past 5 codes an hour Link asks for a wait of up to an hour:
    /// "You've made 5 codes this hour. Try again in 55 minutes."
    public static func codeMessage(_ e: APIError) -> String {
        if e.code == "rate_limited", waitIsLong(e.retryAfterS) {
            return "You've made \(codesPerHour) codes this hour. Try again in \(minutes(e.retryAfterS))."
        }
        return message(e)
    }

    /// A wait of a minute or more is said in minutes.
    private static func waitIsLong(_ seconds: Int?) -> Bool { (seconds ?? 60) >= 60 }

    /// "1 minute", "55 minutes" (rounded up, so the wait is never shorter than said).
    private static func minutes(_ seconds: Int?) -> String {
        let m = ((seconds ?? 60) + 59) / 60
        return m == 1 ? "1 minute" : "\(m) minutes"
    }

    /// "iPhone" or "Android".
    public static func platform(_ p: String) -> String {
        switch p {
        case "android": "Android"
        case "ios": "iPhone"
        default: p
        }
    }

    /// A row's line under the name: "iPhone · 0.1.0 (1) · seen 02:58" or "Android · 0.9.0 (9) ·
    /// disabled".
    public static func line(_ p: PhoneView, now: Date, timeZone: TimeZone) -> String {
        var parts = [platform(p.platform), p.appVersion].filter { !$0.isEmpty }
        if !p.enabled {
            parts.append("Disabled")
        } else if p.thisDevice {
            parts.append("This phone")
        } else {
            parts.append(lastSeen(p.lastSeenAt, now: now, timeZone: timeZone))
        }
        return parts.joined(separator: " · ")
    }

    /// "Seen just now", "Seen 13:56", "Seen yesterday 22:10", "Seen 3 Dec", "Not seen yet".
    public static func lastSeen(_ iso: String?, now: Date, timeZone: TimeZone) -> String {
        guard let at = Timestamp.parse(iso) else { return "Not seen yet" }
        if now.timeIntervalSince(at) < 60 { return "Seen just now" }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let days = calendar.dateComponents([.day], from: calendar.startOfDay(for: now), to: calendar.startOfDay(for: at)).day ?? 0
        switch days {
        case 0: return "Seen " + format(at, "HH:mm", timeZone)
        case -1: return "Seen yesterday " + format(at, "HH:mm", timeZone)
        default: return "Seen " + format(at, calendar.component(.year, from: at) == calendar.component(.year, from: now) ? "d MMM" : "d MMM yyyy", timeZone)
        }
    }

    /// How long a code works (contract: app-made codes last 10 minutes).
    public static let codeMinutes = 10
    public static let codeRanOut = "This code has run out"
    public static let codeRanOutText = "Make a new one to add a phone."

    /// When the code runs out on this phone's clock: Link's `expires_at` moved by the answer's
    /// `Date` (Link's clock), so a phone whose clock is off still counts down right. Without a
    /// readable `expires_at`, 10 minutes from the answer.
    public static func codeExpiresAt(_ iso: String, answeredAt now: Date, serverDate: Date?) -> Date {
        guard let at = Timestamp.parse(iso) else { return now.addingTimeInterval(TimeInterval(codeMinutes * 60)) }
        guard let serverDate else { return at }
        return now.addingTimeInterval(at.timeIntervalSince(serverDate))
    }

    /// Under the code, ticking: "Works once, until 05:43 · 10 min left", "… · less than a minute
    /// left", then "This code has run out" (all on this phone's clock, in its zone).
    public static func expiry(_ expiresAt: Date, now: Date, timeZone: TimeZone) -> String {
        // Run out exactly when the sheet says so (`now >= expiresAt`); a part second left counts as one.
        let interval = expiresAt.timeIntervalSince(now)
        if interval <= 0 { return codeRanOut }
        let left = Int(interval.rounded(.up))
        let until = "Works once, until \(format(expiresAt, "HH:mm", timeZone))"
        return left < 60 ? "\(until) · less than a minute left" : "\(until) · \((left + 59) / 60) min left"
    }

    /// The new phone's server address, from the code's link ("10.42.0.66").
    public static func server(_ enrollUri: String) -> String? {
        if case .ok(let target) = EnrollLink.parse(enrollUri) { return target.host }
        return nil
    }

    private static func format(_ date: Date, _ pattern: String, _ zone: TimeZone) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_GB")
        f.timeZone = zone
        f.dateFormat = pattern
        return f.string(from: date)
    }
}
