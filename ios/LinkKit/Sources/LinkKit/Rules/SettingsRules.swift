import Foundation

/// The stored quiet hours group: what a `PATCH` merges into (contract `MergeQuietHours`).
public struct QuietHoursGroup: Codable, Sendable, Equatable {
    public var mode: String
    public var from: String
    public var until: String

    public init(mode: String, from: String, until: String) {
        self.mode = mode
        self.from = from
        self.until = until
    }
}

/// One change the person makes on the Quiet hours screen: sent as that one field, and made
/// again on the newer document after a `409`.
public enum QuietHoursChange: Sendable, Equatable {
    case mode(QuietHoursMode)
    case from(String)
    case until(String)

    /// The request's `quiet_hours` for this change alone.
    public var patch: QuietHoursPatch {
        switch self {
        case .mode(let mode): QuietHoursPatch(mode: mode.rawValue)
        case .from(let time): QuietHoursPatch(from: time)
        case .until(let time): QuietHoursPatch(until: time)
        }
    }
}

/// Why a quiet hours change can't be made: the `422 invalid_field` field the server would
/// name, and why (the server says only the field).
public struct SettingsRefusal: Error, Sendable, Equatable {
    public enum Reason: Sendable, Equatable {
        /// No `quiet_hours`, or an empty one.
        case nothingToChange
        /// A mode other than off, on and scheduled.
        case mode
        /// Not a time from 00:00 to 23:59 as `HH:MM`.
        case time
        /// Start and end are the same.
        case sameTimes
        /// A battery care level that isn't 60 to 95 in steps of 5.
        case limit
        /// An assistant delay that isn't a whole number from 10 to 20 seconds.
        case answerAfter
        /// An assistant voice that isn't one of Link's.
        case voice
        /// A Link AI rule other than normal, ring and assistant.
        case aiRule
        /// Known numbers that aren't callable E.164 numbers, each once, at most 128.
        case knownNumbers
        /// Keeping transcripts for other than 7, 30 or 90 days.
        case retention
        /// A monthly budget outside $0 to $10,000.
        case budget
        /// A rate outside 0 to 10,000 cents a minute.
        case rate
    }

    public var field: String
    public var reason: Reason

    public init(field: String, reason: Reason) {
        self.field = field
        self.reason = reason
    }

    public var message: String {
        switch reason {
        case .nothingToChange: "Nothing to change."
        case .mode: "Choose Off, On or Scheduled."
        case .time: "Choose a time from 00:00 to 23:59."
        case .sameTimes: SettingsRules.sameTimes
        case .limit: BatteryCareRules.limitRefused
        case .answerAfter: ReceptionistRules.delayRefused
        case .voice: ReceptionistRules.voiceRefused
        case .aiRule: AIRules.ruleRefused
        case .knownNumbers: AIRules.knownRefused
        case .retention: AIRules.retentionRefused
        case .budget: AIRules.budgetRefused
        case .rate: AIRules.rateRefused
        }
    }
}

/// The quiet hours rules both apps share with the server (contract `MergeQuietHours`;
/// vectors server/callsvc/contract/testdata/settings_rules.json `patch_cases`), and the
/// words the screens show.
public enum SettingsRules {
    public static let sameTimes = "Start and end can't be the same."

    /// A patch merged into the stored group, or the field it fails on. A field present in
    /// the patch replaces the stored one, an absent one is kept. Checked in this order: no
    /// or an empty `quiet_hours`, the mode, `from`, `until`, then the merged `from` equal to
    /// `until` (on `until`).
    public static func merge(_ stored: QuietHoursGroup, _ patch: QuietHoursPatch?) -> Result<QuietHoursGroup, SettingsRefusal> {
        guard let patch, !patch.isEmpty else { return .failure(SettingsRefusal(field: "quiet_hours", reason: .nothingToChange)) }
        if let mode = patch.mode, QuietHoursMode(rawValue: mode).map({ $0 == .unknown }) ?? true {
            return .failure(SettingsRefusal(field: "quiet_hours.mode", reason: .mode))
        }
        if let from = patch.from, !isTime(from) { return .failure(SettingsRefusal(field: "quiet_hours.from", reason: .time)) }
        if let until = patch.until, !isTime(until) { return .failure(SettingsRefusal(field: "quiet_hours.until", reason: .time)) }
        let merged = QuietHoursGroup(mode: patch.mode ?? stored.mode, from: patch.from ?? stored.from, until: patch.until ?? stored.until)
        if merged.from == merged.until { return .failure(SettingsRefusal(field: "quiet_hours.until", reason: .sameTimes)) }
        return .success(merged)
    }

    /// Exactly `HH:MM`, 00:00 to 23:59, ASCII digits.
    public static func isTime(_ s: String) -> Bool {
        let b = Array(s.utf8)
        guard b.count == 5, b[2] == UInt8(ascii: ":") else { return false }
        let digits = [b[0], b[1], b[3], b[4]].map { Int($0) - 48 }
        guard digits.allSatisfy({ (0...9).contains($0) }) else { return false }
        return digits[0] * 10 + digits[1] <= 23 && digits[2] * 10 + digits[3] <= 59
    }

    /// "HH:MM" from hours and minutes.
    public static func time(hour: Int, minute: Int) -> String {
        String(format: "%02d:%02d", hour, minute)
    }

    /// The hours and minutes of an `HH:MM` time; nil for anything else.
    public static func hourMinute(_ s: String) -> (hour: Int, minute: Int)? {
        guard isTime(s) else { return nil }
        let b = Array(s.utf8).map { Int($0) - 48 }
        return (b[0] * 10 + b[1], b[3] * 10 + b[4])
    }

    // MARK: Words

    /// Settings' Quiet hours row: "Off", "On" or "22:30–07:00" (an en dash).
    public static func summary(_ q: QuietHours) -> String {
        switch q.modeValue {
        case .off: "Off"
        case .on: "On"
        case .scheduled: "\(q.from)–\(q.until)"
        case .unknown: "Unknown"
        }
    }

    /// The Quiet hours screen's status line: "On now", "On until 07:00", "Starts at 22:30",
    /// or nothing while off. Times are `changes_at` in the document's zone (not the
    /// phone's); without one, the stored hours.
    public static func statusLine(_ q: QuietHours, timeZone: TimeZone) -> String? {
        switch q.modeValue {
        case .on:
            return "On now"
        case .scheduled:
            let at = Timestamp.parse(q.changesAt).map { clock($0, timeZone) }
            return q.active ? "On until \(at ?? q.until)" : "Starts at \(at ?? q.from)"
        case .off, .unknown:
            return nil
        }
    }

    /// "HH:mm" of an instant in a zone.
    public static func clock(_ date: Date, _ zone: TimeZone) -> String {
        let t = Int(date.timeIntervalSince1970.rounded(.down)) + zone.secondsFromGMT(for: date)
        return CivilText.time(t - Civil.floorDiv(t, 86_400) * 86_400)
    }
}

/// One change the person makes to the Pixel's battery care: sent as that one field, and made
/// again on the newer document after a `409`.
public enum BatteryCareChange: Sendable, Equatable {
    case enabled(Bool)
    case limit(Int)

    /// The request's `battery_care` for this change alone.
    public var patch: BatteryCarePatch {
        switch self {
        case .enabled(let on): BatteryCarePatch(enabled: on)
        case .limit(let percent): BatteryCarePatch(limitPercent: percent)
        }
    }
}

/// A change to the shared settings, in any group: one at a time.
public enum SettingsChange: Sendable, Equatable {
    case quietHours(QuietHoursChange)
    case batteryCare(BatteryCareChange)
    /// The Transcripts switch, on or off.
    case transcripts(Bool)
    /// One field of the Assistant section.
    case receptionist(ReceptionistChange)
    /// One field of Settings › Link AI.
    case ai(AIChange)

    /// The request for this change, made from `version`.
    public func request(version: Int64) -> SettingsPatchRequest {
        switch self {
        case .quietHours(let c): SettingsPatchRequest(version: version, quietHours: c.patch)
        case .batteryCare(let c): SettingsPatchRequest(version: version, batteryCare: c.patch)
        case .transcripts(let on): SettingsPatchRequest(version: version, transcripts: TranscriptsPatch(enabled: on))
        case .receptionist(let c): SettingsPatchRequest(version: version, receptionist: c.patch)
        // Without the document: a known number change needs `request(on:)`.
        case .ai(let c): SettingsPatchRequest(version: version, ai: c.patch(on: AIRules.defaults))
        }
    }

    /// The request for this change, made on the document `s` (its version, and the known
    /// numbers a Link AI change adds to or removes from).
    public func request(on s: SettingsResponse) -> SettingsPatchRequest {
        if case .ai(let c) = self { return SettingsPatchRequest(version: s.version, ai: c.patch(on: s.ai ?? AIRules.defaults)) }
        return request(version: s.version)
    }

    /// The change made on a document: the merged one, or why it can't be made. A document
    /// without the group (an older Link, for battery care, transcripts or the receptionist)
    /// refuses it as unreachable would.
    public func merged(into s: SettingsResponse) -> Result<SettingsResponse, SettingsRefusal> {
        var next = s
        switch self {
        case .quietHours(let c):
            switch SettingsRules.merge(s.quietHours.group, c.patch) {
            case .failure(let refusal): return .failure(refusal)
            case .success(let group):
                next.quietHours.mode = group.mode
                next.quietHours.from = group.from
                next.quietHours.until = group.until
            }
        case .batteryCare(let c):
            guard let stored = s.batteryCare else { return .failure(SettingsRefusal(field: "battery_care", reason: .nothingToChange)) }
            switch BatteryCareRules.merge(stored, c.patch) {
            case .failure(let refusal): return .failure(refusal)
            case .success(let group): next.batteryCare = group
            }
        case .transcripts(let on):
            guard let stored = s.transcripts else { return .failure(SettingsRefusal(field: TranscriptRules.field, reason: .nothingToChange)) }
            switch TranscriptRules.merge(stored, TranscriptsPatch(enabled: on)) {
            case .failure(let refusal): return .failure(refusal)
            case .success(let group): next.transcripts = group
            }
        case .receptionist(let c):
            guard let stored = s.receptionist else { return .failure(SettingsRefusal(field: ReceptionistRules.field, reason: .nothingToChange)) }
            // A Link that doesn't send it would refuse the field (`400`): never sent there.
            if case .spamToAssistant = c, stored.spamToAssistant == nil {
                return .failure(SettingsRefusal(field: SpamRules.field, reason: .nothingToChange))
            }
            switch ReceptionistRules.merge(stored, c.patch) {
            case .failure(let refusal): return .failure(refusal)
            case .success(let group): next.receptionist = group
            }
        case .ai(let c):
            guard let stored = s.ai else { return .failure(SettingsRefusal(field: AIRules.field, reason: .nothingToChange)) }
            switch AIRules.merge(stored, c.patch(on: stored)) {
            case .failure(let refusal): return .failure(refusal)
            case .success(let group): next.ai = group
            }
        }
        return .success(next)
    }

    /// The change sends nothing on `s`: what it sets is set already.
    public func unchanged(on s: SettingsResponse) -> Bool {
        switch self {
        case .quietHours(let c):
            if case .success(let g) = SettingsRules.merge(s.quietHours.group, c.patch) { return g == s.quietHours.group }
        case .batteryCare(let c):
            if let stored = s.batteryCare, case .success(let g) = BatteryCareRules.merge(stored, c.patch) { return g == stored }
        case .transcripts(let on):
            if let stored = s.transcripts { return stored.enabled == on }
        case .receptionist(let c):
            if let stored = s.receptionist, case .success(let g) = ReceptionistRules.merge(stored, c.patch) { return g == stored }
        case .ai(let c):
            if let stored = s.ai, case .success(let g) = AIRules.merge(stored, c.patch(on: stored)) { return g == stored }
        }
        return false
    }
}

/// The battery care rules both apps share with the server (contract `MergeBatteryCare`,
/// `BatteryCareNotice`; vectors server/callsvc/contract/testdata/battery_care_rules.json),
/// and the words the Settings row and Status show.
public enum BatteryCareRules {
    public static let minPercent = 60
    public static let maxPercent = 95
    public static let stepPercent = 5
    /// A server that never stored the group: on at 80.
    public static let defaultCare = BatteryCare(enabled: true, limitPercent: 80)
    /// Every level the person can pick: 60, 65, … 95.
    public static let levels = Array(stride(from: minPercent, through: maxPercent, by: stepPercent))
    public static let limitRefused = "Choose a level from 60% to 95%."

    public static func validLimit(_ p: Int) -> Bool {
        p >= minPercent && p <= maxPercent && p % stepPercent == 0
    }

    /// A patch merged into the stored group, or the field it fails on. A field present in
    /// the patch replaces the stored one, an absent one is kept (the limit while off too).
    public static func merge(_ stored: BatteryCare, _ patch: BatteryCarePatch?) -> Result<BatteryCare, SettingsRefusal> {
        guard let patch, !patch.isEmpty else { return .failure(SettingsRefusal(field: "battery_care", reason: .nothingToChange)) }
        if let limit = patch.limitPercent, !validLimit(limit) {
            return .failure(SettingsRefusal(field: "battery_care.limit_percent", reason: .limit))
        }
        return .success(BatteryCare(enabled: patch.enabled ?? stored.enabled, limitPercent: patch.limitPercent ?? stored.limitPercent))
    }

    /// What the other phones are told: turned on, or a new limit while on, `battery_care_on`;
    /// turned off `battery_care_off`; nothing else (no change, a new limit while off).
    public static func notice(_ before: BatteryCare, _ after: BatteryCare) -> ServerChange? {
        if before.enabled != after.enabled { return after.enabled ? .batteryCareOn : .batteryCareOff }
        if after.enabled && before.limitPercent != after.limitPercent { return .batteryCareOn }
        return nil
    }

    // MARK: Words

    /// Settings' row: "Limited to 80%" or "Off: charges to 100%".
    public static func summary(_ care: BatteryCare) -> String {
        care.enabled ? "Limited to \(care.limitPercent)%" : "Off: charges to 100%"
    }

    /// The one line under the controls.
    public static let why = "Stops charging at this level to protect the Pixel's battery, which is always plugged in."
}
