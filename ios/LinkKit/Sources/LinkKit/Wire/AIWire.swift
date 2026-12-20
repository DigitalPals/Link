import Foundation

// Link AI (docs/ios-app.md section "Link AI"): the shared `ai` settings group, the month's
// OpenAI use (`GET /v1/ai/status`) and conversation search (`POST /v1/history/search`). Each
// is optional on the server: an older Link has none of them, and the app hides what it lacks.

/// What happens to a call from a group of callers (`ai.*_rule`): `normal` rings and lets the
/// assistant answer as usual, `ring` rings without the assistant answering by itself,
/// `assistant` sends the call to the assistant at once. Quiet hours come first.
public enum AIRule: String, Sendable, CaseIterable {
    case normal, ring, assistant, unknown

    /// The rules a phone may choose, in the order Settings shows them.
    public static let choices: [AIRule] = [.normal, .ring, .assistant]
}

/// The shared `ai` settings group (`GET /v1/settings`). A field a server leaves out reads as
/// the default (`AIRules.defaults`), so a partial group from a newer server still shows.
public struct AISettings: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case favouritesBreakQuiet = "favourites_break_quiet"
        case knownNumbers = "known_numbers"
        case favouritesRule = "favourites_rule"
        case knownRule = "known_rule"
        case unknownRule = "unknown_rule"
        case retentionDays = "retention_days"
        case budgetCents = "budget_cents"
        case rateCentsPerMinute = "rate_cents_per_minute"
    }

    /// Favourites ring through quiet hours (opt-in).
    public var favouritesBreakQuiet: Bool
    /// Numbers the owner chose one by one, canonical (E.164), at most 128. Never the address book.
    public var knownNumbers: [String]
    public var favouritesRule: String
    public var knownRule: String
    public var unknownRule: String
    /// Days Link keeps transcripts, summaries and the assistant's messages: 7, 30 or 90.
    public var retentionDays: Int
    /// The month's OpenAI budget in US cents; 0 is off.
    public var budgetCents: Int
    /// The blended estimated OpenAI rate in US cents per minute; 0 is unknown.
    public var rateCentsPerMinute: Int

    public init(
        favouritesBreakQuiet: Bool = false, knownNumbers: [String] = [], favouritesRule: String = "normal", knownRule: String = "normal",
        unknownRule: String = "normal", retentionDays: Int = 90, budgetCents: Int = 0, rateCentsPerMinute: Int = 0
    ) {
        self.favouritesBreakQuiet = favouritesBreakQuiet
        self.knownNumbers = knownNumbers
        self.favouritesRule = favouritesRule
        self.knownRule = knownRule
        self.unknownRule = unknownRule
        self.retentionDays = retentionDays
        self.budgetCents = budgetCents
        self.rateCentsPerMinute = rateCentsPerMinute
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let d = AISettings()
        favouritesBreakQuiet = try c.decodeIfPresent(Bool.self, forKey: .favouritesBreakQuiet) ?? d.favouritesBreakQuiet
        knownNumbers = try c.decodeIfPresent([String].self, forKey: .knownNumbers) ?? d.knownNumbers
        favouritesRule = try c.decodeIfPresent(String.self, forKey: .favouritesRule) ?? d.favouritesRule
        knownRule = try c.decodeIfPresent(String.self, forKey: .knownRule) ?? d.knownRule
        unknownRule = try c.decodeIfPresent(String.self, forKey: .unknownRule) ?? d.unknownRule
        retentionDays = try c.decodeIfPresent(Int.self, forKey: .retentionDays) ?? d.retentionDays
        budgetCents = try c.decodeIfPresent(Int.self, forKey: .budgetCents) ?? d.budgetCents
        rateCentsPerMinute = try c.decodeIfPresent(Int.self, forKey: .rateCentsPerMinute) ?? d.rateCentsPerMinute
    }

    public var favouritesRuleValue: AIRule { wire(favouritesRule, AIRule.unknown) }
    public var knownRuleValue: AIRule { wire(knownRule, AIRule.unknown) }
    public var unknownRuleValue: AIRule { wire(unknownRule, AIRule.unknown) }

    /// Never the known numbers: they are private.
    public var redacted: String {
        "ai(rules=\(favouritesRule)/\(knownRule)/\(unknownRule) break_quiet=\(favouritesBreakQuiet) known=\(knownNumbers.count) "
            + "retention=\(retentionDays) budget=\(budgetCents) rate=\(rateCentsPerMinute))"
    }
}

/// The fields of the `ai` group a `PATCH` changes: only those present are sent.
public struct AISettingsPatch: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case favouritesBreakQuiet = "favourites_break_quiet"
        case knownNumbers = "known_numbers"
        case favouritesRule = "favourites_rule"
        case knownRule = "known_rule"
        case unknownRule = "unknown_rule"
        case retentionDays = "retention_days"
        case budgetCents = "budget_cents"
        case rateCentsPerMinute = "rate_cents_per_minute"
    }

    public var favouritesBreakQuiet: Bool?
    public var knownNumbers: [String]?
    public var favouritesRule: String?
    public var knownRule: String?
    public var unknownRule: String?
    public var retentionDays: Int?
    public var budgetCents: Int?
    public var rateCentsPerMinute: Int?

    public init(
        favouritesBreakQuiet: Bool? = nil, knownNumbers: [String]? = nil, favouritesRule: String? = nil, knownRule: String? = nil,
        unknownRule: String? = nil, retentionDays: Int? = nil, budgetCents: Int? = nil, rateCentsPerMinute: Int? = nil
    ) {
        self.favouritesBreakQuiet = favouritesBreakQuiet
        self.knownNumbers = knownNumbers
        self.favouritesRule = favouritesRule
        self.knownRule = knownRule
        self.unknownRule = unknownRule
        self.retentionDays = retentionDays
        self.budgetCents = budgetCents
        self.rateCentsPerMinute = rateCentsPerMinute
    }

    public var isEmpty: Bool { self == AISettingsPatch() }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(favouritesBreakQuiet, forKey: .favouritesBreakQuiet)
        try c.encodeIfPresent(knownNumbers, forKey: .knownNumbers)
        try c.encodeIfPresent(favouritesRule, forKey: .favouritesRule)
        try c.encodeIfPresent(knownRule, forKey: .knownRule)
        try c.encodeIfPresent(unknownRule, forKey: .unknownRule)
        try c.encodeIfPresent(retentionDays, forKey: .retentionDays)
        try c.encodeIfPresent(budgetCents, forKey: .budgetCents)
        try c.encodeIfPresent(rateCentsPerMinute, forKey: .rateCentsPerMinute)
    }
}

/// Something about Link AI that needs a look (`GET /v1/ai/status` `issues`).
public enum AIIssue: String, Sendable, CaseIterable {
    case openaiUnavailable = "openai_unavailable"
    case transcriptionStalled = "transcription_stalled"
    case summariesFailing = "summaries_failing"
    case budgetWarning = "budget_warning"
    case unknown
}

/// `GET /v1/ai/status`: this month's OpenAI use on Link's clock. Every field is required;
/// `issues` may be empty. An older Link answers `404`.
public struct AIStatus: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case month, seconds, issues
        case estimatedCents = "estimated_cents"
    }

    /// `YYYY-MM`.
    public var month: String
    /// Seconds of OpenAI audio this month (the assistant's calls).
    public var seconds: Int
    /// The estimated cost this month in US cents, from the rate in the `ai` settings.
    public var estimatedCents: Int
    public var issues: [String]

    public init(month: String, seconds: Int, estimatedCents: Int, issues: [String] = []) {
        self.month = month
        self.seconds = seconds
        self.estimatedCents = estimatedCents
        self.issues = issues
    }

    /// The issues this app knows, in the server's order, each once.
    public var issueValues: [AIIssue] {
        var seen = Set<AIIssue>()
        return issues.map { wire($0, AIIssue.unknown) }.filter { $0 != .unknown && seen.insert($0).inserted }
    }
}

/// `POST /v1/history/search`: calls whose transcript, summary or assistant message has
/// `query` (1 to 120 characters, trimmed), newest first, paged like `GET /v1/history` with the
/// opaque `before` of the previous page's `next_before`. The answer is a `HistoryResponse`.
public struct HistorySearchRequest: Codable, Sendable, Equatable {
    public var query: String
    public var before: String?

    public init(query: String, before: String? = nil) {
        self.query = query
        self.before = before
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(query, forKey: .query)
        try c.encodeIfPresent(before, forKey: .before)
    }

    /// Never the query: it is what was said.
    public var redacted: String { "search(chars=\(query.count) paged=\(before != nil))" }
}
