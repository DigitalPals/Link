import Foundation

/// Which callers a Link AI rule is for. Favourites come first: a number that is a favourite
/// and a known number follows the favourites rule.
public enum AIRuleGroup: String, Sendable, CaseIterable {
    case favourites, known, unknown
}

/// One change the person makes in Settings › Link AI: sent as that one field, and made again
/// on the newer document after a `409`. Known numbers are added and removed one at a time, so
/// a number another phone added meanwhile stays.
public enum AIChange: Sendable, Equatable {
    case favouritesBreakQuiet(Bool)
    case rule(AIRuleGroup, AIRule)
    /// A canonical number (`AIRules.knownNumber`).
    case addKnown(String)
    case removeKnown(String)
    case retentionDays(Int)
    case budgetCents(Int)
    case rateCentsPerMinute(Int)

    /// The request's `ai` for this change alone, made on `stored` (the known numbers are sent
    /// whole, as the list after the change).
    public func patch(on stored: AISettings) -> AISettingsPatch {
        switch self {
        case .favouritesBreakQuiet(let on): return AISettingsPatch(favouritesBreakQuiet: on)
        case .rule(.favourites, let r): return AISettingsPatch(favouritesRule: r.rawValue)
        case .rule(.known, let r): return AISettingsPatch(knownRule: r.rawValue)
        case .rule(.unknown, let r): return AISettingsPatch(unknownRule: r.rawValue)
        case .addKnown(let n):
            return AISettingsPatch(knownNumbers: stored.knownNumbers.contains(n) ? stored.knownNumbers : stored.knownNumbers + [n])
        case .removeKnown(let n): return AISettingsPatch(knownNumbers: stored.knownNumbers.filter { $0 != n })
        case .retentionDays(let d): return AISettingsPatch(retentionDays: d)
        case .budgetCents(let c): return AISettingsPatch(budgetCents: c)
        case .rateCentsPerMinute(let c): return AISettingsPatch(rateCentsPerMinute: c)
        }
    }

    /// The change shortens how long Link keeps transcripts: it asks first.
    public func shortensRetention(from stored: AISettings) -> Bool {
        if case .retentionDays(let d) = self { return d < stored.retentionDays }
        return false
    }
}

/// Link AI's rules and words (Settings › Link AI): who rings and who reaches the assistant,
/// the known numbers, how long transcripts stay, and OpenAI's estimated cost. Pure: known
/// numbers pass through and are never logged.
public enum AIRules {
    public static let field = "ai"
    public static let maxKnownNumbers = 128
    public static let retentionChoices = [7, 30, 90]
    public static let maxBudgetCents = 1_000_000
    public static let maxRateCentsPerMinute = 10_000
    /// The share of the budget at which Link warns: 80%.
    public static let alertPercent = 80
    /// A server that never stored the group.
    public static let defaults = AISettings()

    // MARK: Merge

    /// A patch merged into the stored group, or the field it fails on, in this order: an empty
    /// patch on `ai`, then each rule, the known numbers, the retention, the budget and the rate.
    public static func merge(_ stored: AISettings, _ patch: AISettingsPatch?) -> Result<AISettings, SettingsRefusal> {
        guard let patch, !patch.isEmpty else { return .failure(SettingsRefusal(field: field, reason: .nothingToChange)) }
        for (name, value) in [("favourites_rule", patch.favouritesRule), ("known_rule", patch.knownRule), ("unknown_rule", patch.unknownRule)] {
            if let value, !AIRule.choices.map(\.rawValue).contains(value) {
                return .failure(SettingsRefusal(field: "ai.\(name)", reason: .aiRule))
            }
        }
        if let numbers = patch.knownNumbers, !validKnown(numbers, keeping: stored.knownNumbers) {
            return .failure(SettingsRefusal(field: "ai.known_numbers", reason: .knownNumbers))
        }
        if let d = patch.retentionDays, !retentionChoices.contains(d) {
            return .failure(SettingsRefusal(field: "ai.retention_days", reason: .retention))
        }
        if let c = patch.budgetCents, !(0...maxBudgetCents).contains(c) {
            return .failure(SettingsRefusal(field: "ai.budget_cents", reason: .budget))
        }
        if let c = patch.rateCentsPerMinute, !(0...maxRateCentsPerMinute).contains(c) {
            return .failure(SettingsRefusal(field: "ai.rate_cents_per_minute", reason: .rate))
        }
        return .success(AISettings(
            favouritesBreakQuiet: patch.favouritesBreakQuiet ?? stored.favouritesBreakQuiet,
            knownNumbers: patch.knownNumbers ?? stored.knownNumbers,
            favouritesRule: patch.favouritesRule ?? stored.favouritesRule,
            knownRule: patch.knownRule ?? stored.knownRule,
            unknownRule: patch.unknownRule ?? stored.unknownRule,
            retentionDays: patch.retentionDays ?? stored.retentionDays,
            budgetCents: patch.budgetCents ?? stored.budgetCents,
            rateCentsPerMinute: patch.rateCentsPerMinute ?? stored.rateCentsPerMinute
        ))
    }

    /// At most 128 numbers, each canonical (as `knownNumber` gives it) and listed once.
    public static func validKnown(_ numbers: [String], keeping previous: [String] = []) -> Bool {
        guard numbers.count <= maxKnownNumbers else { return false }
        var seen = Set<String>()
        for n in numbers {
            guard seen.insert(n).inserted else { return false }
            if case .success(let canonical) = knownNumber(n), canonical == n { continue }
            // Only already stored caller IDs may survive a change of dialing profile.
            guard previous.contains(n), [DialingProfile.nlOdido, .nlGeneric, .beGeneric].contains(where: {
                NumberRules.normalizeOutbound(n, profile: $0) == .allowed(e164: n)
            }) else { return false }
        }
        return true
    }

    // MARK: Known numbers

    public enum KnownRefusal: Error, Sendable, Equatable {
        case number(NumberRefusal)
        case duplicate
        case full

        public var message: String {
            switch self {
            case .number(let refusal): refusal.message
            case .duplicate: "That number is on the list already."
            case .full: "Up to \(AIRules.maxKnownNumbers) known numbers."
            }
        }
    }

    /// A number as Link keeps it (E.164, as a call to it would be), from anywhere: typed, or
    /// one number picked from a contact. Only that number goes to Link, never the contact.
    public static func knownNumber(_ raw: String) -> Result<String, KnownRefusal> {
        switch NumberRules.normalizeOutbound(ContactNumber.dialable(raw)) {
        case .allowed(let e164): .success(e164)
        case .refused(let refusal): .failure(.number(refusal))
        }
    }

    /// The change that adds `raw` to `list`, or why not.
    public static func add(_ raw: String, to list: [String]) -> Result<AIChange, KnownRefusal> {
        switch knownNumber(raw) {
        case .failure(let refusal): return .failure(refusal)
        case .success(let n):
            if list.contains(n) { return .failure(.duplicate) }
            if list.count >= maxKnownNumbers { return .failure(.full) }
            return .success(.addKnown(n))
        }
    }

    // MARK: Words

    public static let title = "Link AI"
    public static let ruleRefused = "Link can't use that rule."
    public static let knownRefused = "Link can't use that list of numbers."
    public static let retentionRefused = "Choose 7, 30 or 90 days."
    public static let budgetRefused = "Choose a budget from $0 to $10,000."
    public static let rateRefused = "Choose a rate from $0 to $100 a minute."

    /// Settings' row under Assistant.
    public static let rowLine = "Who reaches the assistant, transcripts and cost"

    public static let rulesSection = "Who rings"
    public static func groupTitle(_ g: AIRuleGroup) -> String {
        switch g {
        case .favourites: "Favourites"
        case .known: "Known numbers"
        case .unknown: "Everyone else"
        }
    }

    public static func ruleTitle(_ r: AIRule) -> String {
        switch r {
        case .normal: "As usual"
        case .ring: "Ring only"
        case .assistant: "Assistant answers"
        case .unknown: "Unknown"
        }
    }

    public static func ruleLine(_ r: AIRule) -> String {
        switch r {
        case .normal: "Rings; the assistant answers if you don't"
        case .ring: "Rings; the assistant doesn't answer by itself"
        case .assistant: "The assistant answers at once"
        case .unknown: "A rule this app doesn't know"
        }
    }

    public static let rulesFooter =
        "Favourites come first: a number in both follows the favourites rule. "
        + "“As usual” follows the Assistant switch and its delay. "
        + "A suspected spam label never sends a favourite's call, or a call set to Ring only, to the assistant."

    public static let quietTitle = "Favourites ring in quiet hours"
    public static func quietLine(_ on: Bool) -> String {
        on ? "Favourites ring even while quiet hours apply" : "Quiet hours apply to everyone"
    }
    public static let quietFooter =
        "Quiet hours come before these rules: while they apply, nobody rings and calls go to voicemail "
        + "or the assistant, as Quiet hours and the Assistant say. Only favourites can ring through, and only with this on. "
        + "A message the assistant takes then waits in Recents without a notification."

    public static let knownSection = "Known numbers"
    public static let knownEmpty = "No known numbers yet"
    public static let addNumber = "Add number"
    public static let chooseContact = "Choose from Contacts"
    public static let knownFavourite = "A favourite: the favourites rule applies"
    public static let knownFooter =
        "Only the numbers you add here, one at a time. Link never uploads your contacts. Up to 128."

    public static let retentionSection = "Transcripts"
    public static let retentionTitle = "Keep transcripts"
    public static func days(_ d: Int) -> String { "\(d)\u{00A0}days" }
    public static let retentionFooter =
        "How long Link keeps transcripts, summaries and the assistant's messages, for every phone. The call history stays."
    public static func shortenTitle(_ d: Int) -> String { "Keep for \(days(d))?" }
    public static func shortenMessage(_ d: Int) -> String {
        "Transcripts, summaries and the assistant's messages older than \(days(d)) are deleted from Link for every phone. This can't be undone."
    }
    public static func shortenButton(_ d: Int) -> String { "Keep \(days(d))" }

    public static let costSection = "OpenAI cost"
    public static let budgetTitle = "Monthly budget"
    public static let rateTitle = "Estimated rate"
    public static let budgetOff = "Off"
    public static let rateUnknown = "Unknown"
    public static let budgetPlaceholder = "0 for off"
    public static let ratePlaceholder = "0 for unknown"
    public static let costFooter =
        "An estimate in US dollars: the minutes OpenAI spends on calls times the rate you set, which mixes its audio and text prices. "
        + "With a rate set, Link warns you at 80% of the budget."
    public static let budgetInputRefused = "Enter US dollars from 0 to 10,000, with at most 2 decimals."
    public static let rateInputRefused = "Enter US dollars a minute from 0 to 100, with at most 2 decimals."
    /// The budget dialog's line.
    public static let budgetHelp = "US dollars a month, such as 10 or 12.50. 0 turns the budget off."
    /// The rate dialog's line.
    public static let rateHelp = "US dollars a minute of a call with OpenAI, such as 0.05. 0 if you don't know."
    /// A budget with no rate: nothing to count it with.
    public static let noRateTitle = "The budget needs a rate"
    public static let noRateLine = "Without an estimated rate, Link can't count the cost or warn you about the budget. Set the rate below."
    /// The same in the budget and rate dialogs.
    public static let noRateHelp = "Without a rate, Link can't track the budget."

    // MARK: Money

    /// "$1,234.05": US cents as dollars.
    public static func dollars(_ cents: Int) -> String {
        let sign = cents < 0 ? "-" : ""
        let c = abs(cents)
        return "\(sign)$\(grouped(c / 100)).\(c % 100 < 10 ? "0" : "")\(c % 100)"
    }

    /// The budget as Settings shows it: "Off" or "$10.00 a month".
    public static func budgetText(_ cents: Int) -> String { cents == 0 ? budgetOff : "\(dollars(cents)) a month" }

    /// The rate as Settings shows it: "Unknown" or "$0.04 a minute" (Link keeps whole cents).
    public static func rateText(_ cents: Int) -> String { cents == 0 ? rateUnknown : "\(dollars(cents)) a minute" }

    /// Whole cents as the dialogs show them to change: "0.04", "10.00", "10000.00" (no group
    /// separators, so the same text reads back as the same cents); empty for 0.
    public static func editText(_ cents: Int) -> String {
        guard cents > 0 else { return "" }
        return "\(cents / 100).\(cents % 100 < 10 ? "0" : "")\(cents % 100)"
    }

    /// US dollars typed, for the budget and the rate alike, as whole cents: digits with a decimal
    /// point or comma and at most two decimals, a "$" allowed in front ("10", "12.5", "0,05",
    /// "$7.50"). Nothing else: no minus, no thousands separators ("1,000" could be either), no
    /// third decimal. Nil when it can't be read.
    public static func parseDollars(_ text: String) -> Int? {
        var t = text.trimmingCharacters(in: .whitespaces)
        if t.hasPrefix("$") { t.removeFirst() }
        t = t.trimmingCharacters(in: .whitespaces)
        let parts = t.split(omittingEmptySubsequences: false) { $0 == "." || $0 == "," }
        guard (1...2).contains(parts.count), let whole = parts.first, (1...7).contains(whole.count),
              whole.allSatisfy({ $0.isASCII && $0.isNumber }), let units = Int(whole)
        else { return nil }
        guard parts.count == 2 else { return units * 100 }
        let frac = parts[1]
        guard (1...2).contains(frac.count), frac.allSatisfy({ $0.isASCII && $0.isNumber }), let f = Int(frac) else { return nil }
        return units * 100 + f * (frac.count == 1 ? 10 : 1)
    }

    /// The typed budget as a change, or why not.
    public static func budgetChange(_ text: String) -> Result<AIChange, SettingsRefusal> {
        guard let c = parseDollars(text), (0...maxBudgetCents).contains(c) else {
            return .failure(SettingsRefusal(field: "ai.budget_cents", reason: .budget))
        }
        return .success(.budgetCents(c))
    }

    /// The typed rate (US dollars a minute) as a change, or why not.
    public static func rateChange(_ text: String) -> Result<AIChange, SettingsRefusal> {
        guard let c = parseDollars(text), (0...maxRateCentsPerMinute).contains(c) else {
            return .failure(SettingsRefusal(field: "ai.rate_cents_per_minute", reason: .rate))
        }
        return .success(.rateCentsPerMinute(c))
    }

    /// The estimate has reached 80% of a budget that is on.
    public static func budgetAlert(estimatedCents: Int, budgetCents: Int) -> Bool {
        budgetCents > 0 && estimatedCents * 100 >= budgetCents * alertPercent
    }

    /// A budget is set but no rate, so nothing counts towards it (contract 4.12: the warning
    /// needs both).
    public static func budgetWithoutRate(_ ai: AISettings) -> Bool {
        ai.budgetCents > 0 && ai.rateCentsPerMinute == 0
    }

    /// The share of the budget used, 0 to 1 (more than 1 past it); nil while it is off.
    public static func budgetUsed(estimatedCents: Int, budgetCents: Int) -> Double? {
        budgetCents > 0 ? Double(estimatedCents) / Double(budgetCents) : nil
    }

    /// "$8.10 of $10.00 · 81%".
    public static func budgetLine(estimatedCents: Int, budgetCents: Int) -> String? {
        guard budgetCents > 0 else { return nil }
        let percent = estimatedCents * 100 / budgetCents
        return "\(dollars(estimatedCents)) of \(dollars(budgetCents)) · \(percent)%"
    }

    // MARK: Status

    public static let statusSection = "This month"
    public static let statusUnavailable = "This Link doesn't report OpenAI's use yet."
    public static let statusUnreachable = "Can't read Link AI's status."
    /// A Link that has the status but not the `ai` settings group.
    public static let settingsUnavailable = "This Link doesn't have Link AI's settings yet. Update the Link server to choose them here."
    public static let allWell = "Everything works"

    /// "2 min": whole minutes, rounded up (a few seconds count as 1 min).
    public static func minutes(_ seconds: Int) -> String {
        "\((max(0, seconds) + 59) / 60)\u{00A0}min"
    }

    /// "December 2026" for `2026-12`; the text itself when it isn't a month.
    public static func month(_ text: String) -> String {
        let names = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"]
        let p = text.split(separator: "-")
        guard p.count == 2, p[0].count == 4, let y = Int(p[0]), let m = Int(p[1]), (1...12).contains(m) else { return text }
        return "\(names[m - 1]) \(y)"
    }

    /// "2 min · about $0.10", or "2 min · cost unknown" while the rate is 0, whatever an earlier
    /// answer from Link still estimates. Without the settings (an older Link) the estimate stays.
    public static func usageLine(_ s: AIStatus, rateCents: Int?) -> String {
        if let rate = rateCents, rate <= 0 { return "\(minutes(s.seconds)) · cost unknown" }
        return "\(minutes(s.seconds)) · about \(dollars(s.estimatedCents))"
    }

    /// What needs a look: the server's issues, and the budget warning when the estimate has
    /// reached 80% of the budget this phone knows, with a rate set (an older answer may not say
    /// it yet). The warning needs a budget and a rate (contract 4.12): when the settings this
    /// phone knows lack either, an earlier answer's warning goes, however high its estimate.
    public static func warnings(_ s: AIStatus, settings: AISettings?) -> [AIIssue] {
        var out = s.issueValues
        if let ai = settings, ai.budgetCents <= 0 || ai.rateCentsPerMinute <= 0 {
            out.removeAll { $0 == .budgetWarning }
        }
        if !out.contains(.budgetWarning), let ai = settings, ai.rateCentsPerMinute > 0,
           budgetAlert(estimatedCents: s.estimatedCents, budgetCents: ai.budgetCents) {
            out.append(.budgetWarning)
        }
        return out
    }

    public static func issueTitle(_ i: AIIssue) -> String {
        switch i {
        case .openaiUnavailable: "OpenAI can't be reached"
        case .transcriptionStalled: "Transcription needs a look"
        case .summariesFailing: "Summaries are failing"
        case .budgetWarning: "Close to the monthly budget"
        case .unknown: "Link AI needs a look"
        }
    }

    public static func issueLine(_ i: AIIssue) -> String {
        switch i {
        // OpenAI may be back before this clears, and some calls never ring: say what can happen,
        // not what will (docs/receptionist.md, "Failures before answering").
        case .openaiUnavailable:
            "The assistant may not answer calls for now. If it can't, calls that go straight to it (Assistant answers, suspected spam "
                + "or sent from a phone) are missed, and other calls go on as if it were off. "
                + "This clears once Link reaches OpenAI again, and transcripts and summaries are still made at home."
        // Link also says so for a worker gone with nothing queued: never claim calls are waiting.
        case .transcriptionStalled: "The AI worker at home may be offline or falling behind."
        case .summariesFailing: "Recent calls have a transcript but no summary."
        case .budgetWarning: "OpenAI's estimated cost this month has reached 80% of your budget."
        case .unknown: "Check Link AI on the server."
        }
    }

    /// Settings' Link AI row: what needs a look first, else this month's use.
    public static func row(status: AIStatus?, settings: AISettings?) -> (summary: String, attention: Bool) {
        var titles = status.map { warnings($0, settings: settings).map(issueTitle) } ?? []
        if settings.map(budgetWithoutRate) == true { titles.append(noRateTitle) }
        if let first = titles.first {
            return (titles.count == 1 ? first : "\(first) and \(titles.count - 1) more", true)
        }
        let usage = status.map { usageLine($0, rateCents: settings?.rateCentsPerMinute) }
        return (usage ?? rowLine, false)
    }

    public static func rowSummary(status: AIStatus?, settings: AISettings?) -> String {
        row(status: status, settings: settings).summary
    }

    // MARK: Plumbing

    static func grouped(_ n: Int) -> String {
        let s = String(n)
        var out = ""
        for (i, ch) in s.enumerated() {
            if i > 0 && (s.count - i) % 3 == 0 { out.append(",") }
            out.append(ch)
        }
        return out
    }
}
