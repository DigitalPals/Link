import Foundation

// Settings (docs/server-settings.md A and B): one document on the Link server, shared by
// every enabled phone and changed from either app. This app knows five groups: quiet hours,
// the Pixel's battery care, transcripts, the receptionist and Link AI (`ai`); groups added
// later are ignored here until the app knows them.

/// Quiet hours' `mode`: off (the default), on until turned off, or every day from `from`
/// until `until`.
public enum QuietHoursMode: String, Sendable, CaseIterable {
    case off, on, scheduled, unknown
}

/// The quiet hours group as `GET /v1/settings` gives it. `from` and `until` are `HH:MM`
/// wall-clock times in the document's `time_zone`. `active` (quiet hours apply now) and
/// `changes_at` (the next instant `active` changes, only while scheduled) are the server's.
public struct QuietHours: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case mode, from, until, active
        case changesAt = "changes_at"
    }

    public var mode: String
    public var from: String
    public var until: String
    public var active: Bool
    public var changesAt: String?

    public init(mode: String, from: String = "22:00", until: String = "07:00", active: Bool = false, changesAt: String? = nil) {
        self.mode = mode
        self.from = from
        self.until = until
        self.active = active
        self.changesAt = changesAt
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        mode = try c.decode(String.self, forKey: .mode)
        from = try c.decode(String.self, forKey: .from)
        until = try c.decode(String.self, forKey: .until)
        active = try c.decodeIfPresent(Bool.self, forKey: .active) ?? false
        changesAt = try c.decodeIfPresent(String.self, forKey: .changesAt)
    }

    public var modeValue: QuietHoursMode { wire(mode, QuietHoursMode.unknown) }

    /// The stored part, as a patch merges into it.
    public var group: QuietHoursGroup { QuietHoursGroup(mode: mode, from: from, until: until) }
}

/// The Pixel Gateway's battery care (docs/server-settings.md B): while `enabled` it stops
/// charging at `limitPercent` (60 to 95 in steps of 5, kept while off) and starts again 5
/// points lower, because a battery kept full while always plugged in wears out. A server
/// that never stored it answers on at 80.
public struct BatteryCare: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case enabled
        case limitPercent = "limit_percent"
    }

    public var enabled: Bool
    public var limitPercent: Int

    public init(enabled: Bool, limitPercent: Int) {
        self.enabled = enabled
        self.limitPercent = limitPercent
    }
}

/// `GET /v1/settings`, and the answer to a `PATCH` that worked. Read-only: `time_zone`
/// (the contract's `SettingsTimeZone`), `active` and `changes_at`.
public struct SettingsResponse: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case version
        case timeZone = "time_zone"
        case quietHours = "quiet_hours"
        case batteryCare = "battery_care"
        case transcripts
        case receptionist
        case ai
    }

    /// The zone the server uses when a document leaves it out.
    public static let defaultTimeZone = "Europe/Amsterdam"

    public var version: Int64
    public var timeZone: String
    public var quietHours: QuietHours
    /// Nil from a server from before battery care: the Pixel battery row hides.
    public var batteryCare: BatteryCare?
    /// Nil from a server from before transcripts: the Transcripts switch hides.
    public var transcripts: Transcripts?
    /// Nil from a server from before the receptionist: the Assistant section hides.
    public var receptionist: Receptionist?
    /// Nil from a server from before Link AI's settings: Settings › Link AI shows only the status.
    public var ai: AISettings?
    /// Link has the hand-off (contract 4.14 and 4.16): it takes a Transcribe choice per call and
    /// hands calls over. Every such Link sends `receptionist.available` (a required field); an
    /// older Link doesn't, and answers those routes `404`. Not sent: read from `receptionist`.
    public var handoff: Bool

    /// `handoff`: nil for "as `receptionist` says" (a group from a Link that has it).
    public init(
        version: Int64, timeZone: String = SettingsResponse.defaultTimeZone, quietHours: QuietHours, batteryCare: BatteryCare? = nil,
        transcripts: Transcripts? = nil, receptionist: Receptionist? = nil, handoff: Bool? = nil, ai: AISettings? = nil
    ) {
        self.version = version
        self.timeZone = timeZone
        self.quietHours = quietHours
        self.batteryCare = batteryCare
        self.transcripts = transcripts
        self.receptionist = receptionist
        self.handoff = handoff ?? (receptionist != nil)
        self.ai = ai
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decode(Int64.self, forKey: .version)
        timeZone = try c.decodeIfPresent(String.self, forKey: .timeZone) ?? Self.defaultTimeZone
        quietHours = try c.decode(QuietHours.self, forKey: .quietHours)
        batteryCare = try c.decodeIfPresent(BatteryCare.self, forKey: .batteryCare)
        transcripts = try c.decodeIfPresent(Transcripts.self, forKey: .transcripts)
        receptionist = try c.decodeIfPresent(Receptionist.self, forKey: .receptionist)
        ai = try c.decodeIfPresent(AISettings.self, forKey: .ai)
        let group = receptionist == nil ? nil : try? c.nestedContainer(keyedBy: Receptionist.CodingKeys.self, forKey: .receptionist)
        handoff = group?.contains(.available) == true
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(version, forKey: .version)
        try c.encode(timeZone, forKey: .timeZone)
        try c.encode(quietHours, forKey: .quietHours)
        try c.encodeIfPresent(batteryCare, forKey: .batteryCare)
        try c.encodeIfPresent(transcripts, forKey: .transcripts)
        try c.encodeIfPresent(receptionist, forKey: .receptionist)
        try c.encodeIfPresent(ai, forKey: .ai)
    }

    /// The document's zone; Amsterdam when this phone doesn't know it.
    public var zone: TimeZone {
        TimeZone(identifier: timeZone) ?? TimeZone(identifier: Self.defaultTimeZone) ?? .current
    }
}

/// The fields of the quiet hours group a `PATCH` changes: only those present are sent.
public struct QuietHoursPatch: Codable, Sendable, Equatable {
    public var mode: String?
    public var from: String?
    public var until: String?

    public init(mode: String? = nil, from: String? = nil, until: String? = nil) {
        self.mode = mode
        self.from = from
        self.until = until
    }

    public var isEmpty: Bool { mode == nil && from == nil && until == nil }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(mode, forKey: .mode)
        try c.encodeIfPresent(from, forKey: .from)
        try c.encodeIfPresent(until, forKey: .until)
    }
}

/// The fields of the battery care group a `PATCH` changes: only those present are sent.
public struct BatteryCarePatch: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case enabled
        case limitPercent = "limit_percent"
    }

    public var enabled: Bool?
    public var limitPercent: Int?

    public init(enabled: Bool? = nil, limitPercent: Int? = nil) {
        self.enabled = enabled
        self.limitPercent = limitPercent
    }

    public var isEmpty: Bool { enabled == nil && limitPercent == nil }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(enabled, forKey: .enabled)
        try c.encodeIfPresent(limitPercent, forKey: .limitPercent)
    }
}

/// `PATCH /v1/settings`: the version the change was made from, and the fields changed, in
/// one group. A document changed meanwhile answers `409 settings_changed`; a field it
/// refuses `422 invalid_field` with that field.
public struct SettingsPatchRequest: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case version
        case quietHours = "quiet_hours"
        case batteryCare = "battery_care"
        case transcripts
        case receptionist
        case ai
    }

    public var version: Int64
    public var quietHours: QuietHoursPatch?
    public var batteryCare: BatteryCarePatch?
    public var transcripts: TranscriptsPatch?
    public var receptionist: ReceptionistPatch?
    public var ai: AISettingsPatch?

    public init(
        version: Int64, quietHours: QuietHoursPatch? = nil, batteryCare: BatteryCarePatch? = nil, transcripts: TranscriptsPatch? = nil,
        receptionist: ReceptionistPatch? = nil, ai: AISettingsPatch? = nil
    ) {
        self.version = version
        self.quietHours = quietHours
        self.batteryCare = batteryCare
        self.transcripts = transcripts
        self.receptionist = receptionist
        self.ai = ai
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(version, forKey: .version)
        try c.encodeIfPresent(quietHours, forKey: .quietHours)
        try c.encodeIfPresent(batteryCare, forKey: .batteryCare)
        try c.encodeIfPresent(transcripts, forKey: .transcripts)
        try c.encodeIfPresent(receptionist, forKey: .receptionist)
        try c.encodeIfPresent(ai, forKey: .ai)
    }
}

/// The event stream's `settings` event: the document is at `version` now.
public struct SettingsEvent: Codable, Sendable, Equatable {
    public var version: Int64

    public init(version: Int64) {
        self.version = version
    }
}

/// What a `server.changed` alert push announces (`server_change`, contract 5.5): a shared
/// setting changed on another phone (quiet hours, the Pixel's battery care, transcripts, the
/// assistant), or the phones
/// changed (one added, disabled, enabled or removed, or a code made to add one).
public enum ServerChange: String, Sendable, CaseIterable {
    case quietHoursOn = "quiet_hours_on"
    case quietHoursOff = "quiet_hours_off"
    case quietHoursScheduled = "quiet_hours_scheduled"
    case batteryCareOn = "battery_care_on"
    case batteryCareOff = "battery_care_off"
    case transcriptsOn = "transcripts_on"
    case transcriptsOff = "transcripts_off"
    case receptionistOn = "receptionist_on"
    case receptionistOff = "receptionist_off"
    case phoneAdded = "phone_added"
    case phoneDisabled = "phone_disabled"
    case phoneEnabled = "phone_enabled"
    case phoneRemoved = "phone_removed"
    case enrollmentCodeCreated = "enrollment_code_created"
    case serverRestart = "server_restart"
    case openaiUnavailable = "openai_unavailable"
    case transcriptionStalled = "transcription_stalled"
    case summariesFailing = "summaries_failing"
    case budgetWarning = "budget_warning"
    case aiSettings = "ai_settings"
    case unknown

    public var aboutAI: Bool {
        switch self {
        case .openaiUnavailable, .transcriptionStalled, .summariesFailing, .budgetWarning, .aiSettings: true
        default: false
        }
    }

    /// About the phones (Settings › Phones), rather than the settings document.
    public var aboutPhones: Bool {
        switch self {
        case .phoneAdded, .phoneDisabled, .phoneEnabled, .phoneRemoved, .enrollmentCodeCreated: true
        default: false
        }
    }

    /// The notification's words (contract.ServerAlertText; server/callsvc/contract/testdata/
    /// server_alerts.json). The APNs alert brings the server's own; these are the same, and
    /// are checked against that file. Nil for a change this app doesn't know.
    public var alertText: (title: String, body: String)? {
        switch self {
        case .quietHoursOn:
            ("Quiet hours on", "Changed on another phone. Calls are silenced unless you allow Favourites.")
        case .quietHoursOff:
            ("Quiet hours off", "Changed on another phone. Your phones ring again.")
        case .quietHoursScheduled:
            ("Quiet hours scheduled", "Changed on another phone. During quiet hours, only allowed Favourites can ring.")
        case .batteryCareOn:
            ("Battery care on", "Changed on another phone. The Pixel gateway stops charging at the set level to keep its battery healthy.")
        case .batteryCareOff:
            ("Battery care off", "Changed on another phone. The Pixel gateway charges to 100% again.")
        case .transcriptsOn:
            ("Transcripts on", "Changed on another phone. Calls are now recorded, transcribed and summarised at home, and the audio is deleted afterwards.")
        case .transcriptsOff:
            ("Transcripts off", "Changed on another phone. Calls are no longer recorded or transcribed.")
        case .receptionistOn:
            ("Assistant on", "Changed on another phone. The assistant answers calls you don't pick up and takes a message.")
        case .receptionistOff:
            ("Assistant off", "Changed on another phone. Calls you don't pick up go to voicemail again.")
        case .phoneAdded:
            ("Phone added", "A new phone can now use Link. If you didn't add it, remove it in Settings › Phones.")
        case .phoneDisabled:
            ("Phone disabled", "Changed on another phone. A phone was disabled and can't use Link until it is enabled again.")
        case .phoneEnabled:
            ("Phone enabled", "Changed on another phone. A disabled phone can use Link again.")
        case .phoneRemoved:
            ("Phone removed", "Changed on another phone. A removed phone must pair again to use Link.")
        case .enrollmentCodeCreated:
            ("Code to add a phone", "Made on another phone. For the next 10 minutes it can add a phone to Link at home.")
        case .openaiUnavailable:
            ("Assistant unavailable", "Link could not reach OpenAI. Check the assistant in Link.")
        case .transcriptionStalled:
            ("Check transcription", "The AI worker may be offline or falling behind. Check Link AI.")
        case .summariesFailing:
            ("Summaries delayed", "Several attempts to summarise a call failed. Check the AI worker.")
        case .budgetWarning:
            ("OpenAI budget warning", "Estimated usage has reached 80% of your monthly budget.")
        case .aiSettings:
            ("Assistant settings changed", "Another phone changed call rules, retention or cost settings.")
        case .serverRestart:
            ("Link server restarting", "Restarted from another phone. Calls and texts can pause for up to a minute.")
        case .unknown:
            nil
        }
    }
}
