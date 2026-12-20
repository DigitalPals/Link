import Foundation

/// One of the Pixel's settings Link can manage (docs/pixel-management.md): Silence this Pixel,
/// Reduce screen wakes, and Mute media. Each is a saved choice on Link, applied by Link
/// Gateway on the Pixel.
public enum PixelSetting: String, Sendable, CaseIterable {
    case silent, screen, media
}

/// One change to This Pixel's choices: one setting on or off, apply the saved choices again,
/// or restore the Pixel's own settings (all three off). One at a time.
public enum PixelChange: Sendable, Equatable {
    case set(PixelSetting, Bool)
    case reapply
    case restore

    /// `PATCH /v1/gateway`'s `management`: the revision it was made from and only what changed.
    public func patch(revision: String) -> PixelManagementPatch {
        switch self {
        case .set(.silent, let on): PixelManagementPatch(revision: revision, silent: on)
        case .set(.screen, let on): PixelManagementPatch(revision: revision, screen: on)
        case .set(.media, let on): PixelManagementPatch(revision: revision, media: on)
        case .reapply: PixelManagementPatch(revision: revision, reapply: true)
        case .restore: PixelManagementPatch(revision: revision, silent: false, screen: false, media: false)
        }
    }

    public func request(revision: String) -> GatewayManagementRequest {
        GatewayManagementRequest(management: patch(revision: revision))
    }

    /// The choices with this change made on them (shown at once, while it is on its way).
    public func applied(to m: PixelManagement) -> PixelManagement {
        switch self {
        case .set(let setting, let on): m.setting(setting, on)
        case .reapply: m
        case .restore: PixelManagement(revision: m.revision, report: m.report)
        }
    }

    /// Nothing to send: the setting is already so, or nothing is on to restore.
    public func unchanged(on m: PixelManagement) -> Bool {
        switch self {
        case .set(let setting, let on): m.saved(setting) == on
        case .reapply: false
        case .restore: !m.anyOn
        }
    }
}

/// Settings › Gateway › This Pixel: the words, and what the Pixel does with each saved choice.
/// The same as Android's (`docs/pixel-management.md`).
public enum PixelRules {
    public static let section = "Gateway"
    public static let title = "This Pixel"
    /// While This Pixel is in front, `GET /v1/gateway` every 5 s (contract 4.10).
    public static let pollSeconds: TimeInterval = 5
    /// No answer from Link for this long: what's shown is faded and the controls are off.
    public static let staleSeconds: TimeInterval = 20

    public static func name(_ s: PixelSetting) -> String {
        switch s {
        case .silent: "Silence this Pixel"
        case .screen: "Reduce screen wakes"
        case .media: "Mute media"
        }
    }

    /// What a setting covers, and what it leaves alone.
    public static func scope(_ s: PixelSetting) -> String {
        switch s {
        case .silent: "Mutes ringing, notifications and vibration. Call audio and alarms stay unchanged."
        case .screen: "A 15 s timeout and no ambient wakes. Calls may still light the screen."
        case .media: "Sets the Pixel’s current media volume to zero."
        }
    }

    public static func symbol(_ s: PixelSetting) -> String {
        switch s {
        case .silent: "bell.slash"
        case .screen: "moon.zzz"
        case .media: "speaker.slash"
        }
    }

    /// The Settings row's word for a setting that is on.
    static func short(_ s: PixelSetting) -> String {
        switch s {
        case .silent: "Silenced"
        case .screen: "Fewer screen wakes"
        case .media: "Media muted"
        }
    }

    public static let footer =
        "Your Link phones still ring, and the power button still wakes the Pixel. To restore settings offline, open Recovery in Link Gateway on the Pixel."
    public static let reapply = "Apply again"
    public static let reapplyLine = "Puts your choices back where the Pixel's settings were changed."
    public static let restore = "Restore previous settings"
    public static let restoreLine = "Turns all three off. The Pixel gets back the settings it had before."
    public static let consentTitle = "Allow this on the Pixel"
    public static let consentText =
        "On the Pixel, open Link Gateway › Recovery › Sound and screen and tap Allow Pixel controls."
    public static let countersNote = "Screen time and wakes count from when Link Gateway started watching."

    // MARK: Saved and actual

    /// What the Pixel does with one saved choice.
    public enum Actual: Sendable, Equatable {
        /// Saved on and applied.
        case applied
        /// Saved off, and the Pixel's own setting is in effect.
        case off
        /// The Pixel hasn't caught up with the saved choice yet (or reported another revision).
        case pending
        /// Saved off, and the Pixel is still putting its own setting back.
        case restoring
        /// Someone changed it on the Pixel after Link applied it.
        case changed
        /// This Pixel can't do it.
        case unavailable
        /// Saved on, but the owner hasn't allowed Link to manage the Pixel on the Pixel itself.
        case needsConsent
        /// The Pixel reports something this app doesn't know.
        case unknown
        /// The Pixel reports to Link, but its Link Gateway doesn't report these settings.
        case notReported
        /// No fresh report from the Pixel (offline).
        case notCurrent
    }

    /// One setting: the saved choice against the Pixel's fresh report. A report of another
    /// revision is the Pixel catching up. `pixelFresh`: the Pixel's report to Link is under 30 s
    /// old (`GET /v1/gateway`'s `pixel`).
    public static func actual(_ s: PixelSetting, _ m: PixelManagement, pixelFresh: Bool) -> Actual {
        guard pixelFresh else { return .notCurrent }
        guard let report = m.report else { return .notReported }
        let saved = m.saved(s)
        guard report.revision == m.revision else { return saved ? .pending : (report.state(s) == .applied ? .restoring : .pending) }
        let state = report.state(s)
        if saved {
            guard report.consent else { return .needsConsent }
            switch state {
            case .applied: return .applied
            case .changed: return .changed
            case .unavailable: return .unavailable
            case .unknown: return .unknown
            case .off, .pending: return .pending
            }
        }
        switch state {
        case .applied, .pending: return .restoring
        case .unknown: return .unknown
        case .unavailable: return .unavailable
        case .off, .changed: return .off
        }
    }

    /// The line under a switch: what the Pixel does now, and its colour.
    public static func actualLine(_ a: Actual) -> (text: String, tone: StatusRules.Tone) {
        switch a {
        case .applied: ("On the Pixel", .good)
        case .off: ("Off · the Pixel's own setting", .none)
        case .pending: ("Waiting for the Pixel", .none)
        case .restoring: ("Putting the Pixel's own setting back", .none)
        case .changed: ("Changed on the Pixel", .warn)
        case .unavailable: ("Gateway couldn’t verify the change", .warn)
        case .needsConsent: ("Needs your OK on the Pixel", .warn)
        case .unknown: ("Not known", .none)
        case .notReported: ("Not reported", .none)
        case .notCurrent: ("No recent report", .none)
        }
    }

    /// Apply again is offered: a saved choice was changed on the Pixel, or the Pixel couldn't
    /// apply it (it may now).
    public static func offersReapply(_ m: PixelManagement, pixelFresh: Bool) -> Bool {
        guard m.report?.consent == true else { return false }
        return PixelSetting.allCases.contains { s in
            [.changed, .unavailable].contains(actual(s, m, pixelFresh: pixelFresh))
        }
    }

    /// The owner's OK on the Pixel is missing (a fresh report says so).
    public static func needsConsent(_ m: PixelManagement) -> Bool {
        guard let report = m.report else { return false }
        return !report.consent
    }

    /// The Settings row: the choices that are on, and what needs a look.
    public static func summary(_ m: PixelManagement, pixelFresh: Bool) -> (text: String, attention: Bool) {
        let on = PixelSetting.allCases.filter { m.saved($0) }
        let actuals = PixelSetting.allCases.map { actual($0, m, pixelFresh: pixelFresh) }
        if actuals.contains(.needsConsent) { return ("Needs your OK on the Pixel", true) }
        if actuals.contains(.unavailable) { return ("Gateway couldn’t verify the change", true) }
        if actuals.contains(.changed) { return ("Changed on the Pixel", true) }
        if actuals.contains(.notCurrent) { return ("No recent report", false) }
        if actuals.contains(.notReported) { return ("Not reported", false) }
        if actuals.contains(.unknown) { return ("Not known", false) }
        if actuals.contains(.restoring) || actuals.contains(.pending) { return ("Waiting for the Pixel", false) }
        return (on.isEmpty ? "Off · the Pixel's own settings" : on.map(short).joined(separator: " · "), false)
    }

    /// The report expires 30 seconds after Link received it, even between refreshes.
    public static func fresh(_ status: GatewayStatus?, sinceAnswer: TimeInterval) -> Bool {
        guard let pixel = status?.pixel else { return false }
        return TimeInterval(pixel.ageS) + max(0, sinceAnswer) < 30
    }

    /// The Pixel's last report: "4 s ago"; offline with when Link last heard from it.
    /// `sinceAnswer`: seconds since Link's answer.
    public static func lastReport(_ status: GatewayStatus, sinceAnswer: TimeInterval, serverNow: Date, timeZone: TimeZone) -> StatusRules.Row {
        if let pixel = status.pixel {
            let age = pixel.ageS + max(0, Int(sinceAnswer))
            return StatusRules.Row("Last report", age < 10 ? "Just now" : "\(age) s ago", fresh(status, sinceAnswer: sinceAnswer) ? .good : .warn)
        }
        return StatusRules.Row("Last report", "Offline · last seen " + StatusRules.lastSeen(status.lastSeenAt, serverNow: serverNow, timeZone: timeZone), .bad)
    }

    public static func root(_ r: PixelManagementReport) -> StatusRules.Row {
        r.root ? StatusRules.Row("Root access", "Available", .good) : StatusRules.Row("Root access", "Unavailable for device settings", .warn)
    }

    public static func unlocked(_ r: PixelManagementReport) -> StatusRules.Row {
        r.unlocked
            ? StatusRules.Row("Unlock", "Unlocked since it started", .good)
            : StatusRules.Row("Unlock", "Unlock the Pixel once to resume texts", .warn)
    }

    public static func spam(_ r: PixelManagementReport) -> StatusRules.Row {
        r.spam
            ? StatusRules.Row("Spam labels", "Allowed", .good)
            : StatusRules.Row("Spam labels", "To enable, open Link Gateway › Recovery › Allow spam labels")
    }

    public static func standby(_ r: PixelManagementReport) -> StatusRules.Row {
        StatusRules.Row("Standby", r.standby ? "On · Gateway stays awake with the screen off" : "Off")
    }

    public static func display(_ r: PixelManagementReport) -> StatusRules.Row {
        let value = switch r.displayValue {
        case .on: "On"
        case .off: "Off"
        case .doze: "Always-on display"
        case .unknown: "Not known"
        }
        return StatusRules.Row("Screen now", value)
    }

    /// "1 min 30 s · 3 wakes", since Link Gateway started watching.
    public static func screenTime(_ r: PixelManagementReport) -> StatusRules.Row {
        let wakes = r.wakes == 1 ? "1 wake" : "\(r.wakes) wakes"
        return StatusRules.Row("Screen on", duration(r.screenOnS) + " · " + wakes)
    }

    public static func power(_ r: PixelManagementReport) -> StatusRules.Row {
        let (word, tone): (String, StatusRules.Tone) = switch r.powerValue {
        case .ok: ("OK", .good)
        case .hot: ("Hot", .warn)
        case .unplugged: ("Unplugged", .bad)
        case .draining: ("Draining faster than it charges", .warn)
        case .unknown: ("Not known", .none)
        }
        let temp = r.tempDeciC.map { StatusRules.temperature(GatewayBattery(percent: 0, charge: "unknown", deciC: $0)).value }
        return StatusRules.Row("Power", [word, temp].compactMap { $0 }.joined(separator: " · "), tone)
    }

    /// The health rows of a fresh report.
    public static func health(_ r: PixelManagementReport) -> [StatusRules.Row] {
        [root(r), unlocked(r), spam(r), standby(r), display(r), screenTime(r), power(r)]
    }

    /// The health section's colour: the worst of its rows.
    public static func tone(_ rows: [StatusRules.Row]) -> StatusRules.Tone {
        if rows.contains(where: { $0.tone == .bad }) { return .bad }
        if rows.contains(where: { $0.tone == .warn }) { return .warn }
        return rows.contains(where: { $0.tone == .good }) ? .good : .none
    }

    /// "45 s", "1 min 30 s", "2 h 5 min".
    public static func duration(_ seconds: Int) -> String {
        let s = max(0, seconds)
        if s < 60 { return "\(s) s" }
        if s < 3600 { return s % 60 == 0 ? "\(s / 60) min" : "\(s / 60) min \(s % 60) s" }
        let minutes = (s % 3600) / 60
        return minutes == 0 ? "\(s / 3600) h" : "\(s / 3600) h \(minutes) min"
    }
}
