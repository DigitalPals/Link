import Foundation
import XCTest
@testable import LinkKit

/// The same examples used by the call service and Android.
final class LinkAIWireTests: XCTestCase {
    static func olderSettings() throws -> Data {
        var older = try XCTUnwrap(JSONSerialization.jsonObject(with: Repo.fixture("settings_response_default.json")) as? [String: Any])
        older.removeValue(forKey: "ai")
        return try JSONSerialization.data(withJSONObject: older)
    }

    func testTheStatus() throws {
        let shared = try Repo.fixture("ai_status.json")
        let s = try LinkJSON.decode(AIStatus.self, from: shared)
        XCTAssertEqual(s, AIStatus(month: "2026-12", seconds: 120, estimatedCents: 10, issues: [
            "openai_unavailable", "transcription_stalled", "summaries_failing", "budget_warning",
        ]))
        XCTAssertEqual(s.issueValues, [.openaiUnavailable, .transcriptionStalled, .summariesFailing, .budgetWarning])
        try assertSameJSON(try LinkJSON.encode(s), shared, "status round trip")
        // Every field is required; issues may be empty; issues this app doesn't know are left out.
        for missing in ["month", "seconds", "estimated_cents", "issues"] {
            var o = try XCTUnwrap(JSONSerialization.jsonObject(with: shared) as? [String: Any])
            o[missing] = nil
            XCTAssertThrowsError(try LinkJSON.decode(AIStatus.self, from: try JSONSerialization.data(withJSONObject: o)), missing)
        }
        let quiet = try LinkJSON.decode(AIStatus.self, from: Data(#"{"month":"2026-12","seconds":0,"estimated_cents":0,"issues":[]}"#.utf8))
        XCTAssertEqual(quiet.issueValues, [])
        let later = try LinkJSON.decode(AIStatus.self, from: Data(#"{"month":"2026-12","seconds":0,"estimated_cents":0,"issues":["new_thing","budget_warning","budget_warning"]}"#.utf8))
        XCTAssertEqual(later.issueValues, [.budgetWarning])
    }

    func testTheSettingsGroup() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        XCTAssertEqual(s.ai, AISettings())
        XCTAssertEqual(s.ai, AIRules.defaults)
        XCTAssertEqual(s.ai?.favouritesRuleValue, .normal)
        XCTAssertEqual(s.ai?.retentionDays, 90)
        let whole = try XCTUnwrap(JSONSerialization.jsonObject(with: try Repo.fixture("settings_response_default.json")) as? [String: Any])
        let group = try JSONSerialization.data(withJSONObject: try XCTUnwrap(whole["ai"]))
        try assertSameJSON(try LinkJSON.encode(try XCTUnwrap(s.ai)), group, "the group round trip")
        XCTAssertEqual(try LinkJSON.decode(SettingsResponse.self, from: try LinkJSON.encode(s)), s)
        let custom = try LinkJSON.decode(SettingsResponse.self, from: Repo.fixture("settings_response_ai.json"))
        XCTAssertEqual(custom.version, 5)
        XCTAssertEqual(custom.ai, AISettings(
            favouritesBreakQuiet: true, knownNumbers: ["+31612345678"], favouritesRule: "normal", knownRule: "ring",
            unknownRule: "assistant", retentionDays: 30, budgetCents: 1000, rateCentsPerMinute: 5
        ))
        // An older Link: no group; the default response is the same apart from it.
        let older = try LinkJSON.decode(SettingsResponse.self, from: try Self.olderSettings())
        XCTAssertNil(older.ai)
        var withAI = older
        withAI.ai = AISettings()
        XCTAssertEqual(withAI, s)
        // A whole group as Link sends it.
        let full = try LinkJSON.decode(AISettings.self, from: Data(#"""
            {"favourites_break_quiet":true,"known_numbers":["+31612345678"],"favourites_rule":"ring","known_rule":"assistant","unknown_rule":"assistant",
             "retention_days":7,"budget_cents":1000000,"rate_cents_per_minute":10000}
            """#.utf8))
        XCTAssertEqual(full, AISettings(
            favouritesBreakQuiet: true, knownNumbers: ["+31612345678"], favouritesRule: "ring", knownRule: "assistant", unknownRule: "assistant",
            retentionDays: 7, budgetCents: 1_000_000, rateCentsPerMinute: 10_000
        ))
        XCTAssertFalse(full.redacted.contains("3161"), "known numbers stay out of logs")
        // A rule a newer Link adds is unknown here.
        XCTAssertEqual(try LinkJSON.decode(AISettings.self, from: Data(#"{"unknown_rule":"voicemail"}"#.utf8)).unknownRuleValue, .unknown)
    }

    func testThePatch() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        // Only the field changed, with the version.
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.ai(.rule(.unknown, .assistant)).request(on: s)),
            Data(#"{"version":0,"ai":{"unknown_rule":"assistant"}}"#.utf8), "rule"
        )
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.ai(.budgetCents(2500)).request(on: s)), Data(#"{"version":0,"ai":{"budget_cents":2500}}"#.utf8), "budget"
        )
        // A known number goes as the whole list after the change, made on the document.
        var two = s
        two.ai?.knownNumbers = ["+31612345678"]
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.ai(.addKnown("+31201234567")).request(on: two)),
            Data(#"{"version":0,"ai":{"known_numbers":["+31612345678","+31201234567"]}}"#.utf8), "add known"
        )
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.ai(.removeKnown("+31612345678")).request(on: two)), Data(#"{"version":0,"ai":{"known_numbers":[]}}"#.utf8),
            "remove known"
        )
        XCTAssertTrue(SettingsChange.ai(.addKnown("+31612345678")).unchanged(on: two), "there already: nothing to send")
        XCTAssertTrue(SettingsChange.ai(.removeKnown("+31201234567")).unchanged(on: two))
        XCTAssertFalse(SettingsChange.ai(.retentionDays(30)).unchanged(on: two))
        // A Link without the group refuses it as unreachable would.
        let older = try LinkJSON.decode(SettingsResponse.self, from: try Self.olderSettings())
        guard case .failure(let refusal) = SettingsChange.ai(.retentionDays(30)).merged(into: older) else { return XCTFail("merged without the group") }
        XCTAssertEqual(refusal, SettingsRefusal(field: "ai", reason: .nothingToChange))
        // Other groups' requests leave `ai` out.
        let qh = try JSONSerialization.jsonObject(with: try LinkJSON.encode(SettingsChange.quietHours(.mode(.on)).request(on: s))) as? [String: Any]
        XCTAssertNil(qh?["ai"])
    }

    func testTheSearchRequest() throws {
        try assertSameJSON(try LinkJSON.encode(HistorySearchRequest(query: "afspraak")), try Repo.fixture("history_search_request.json"), "search")
        try assertSameJSON(
            try LinkJSON.encode(HistorySearchRequest(query: "afspraak", before: "MTc5Ng")), Data(#"{"query":"afspraak","before":"MTc5Ng"}"#.utf8), "paged"
        )
        XCTAssertEqual(HistorySearchRequest(query: "afspraak").redacted, "search(chars=8 paged=false)")
    }
}

final class LinkAIRulesTests: XCTestCase {
    func testTheMergeChecksEachField() {
        let d = AIRules.defaults
        func refused(_ p: AISettingsPatch) -> String? {
            if case .failure(let r) = AIRules.merge(d, p) { return r.field }
            return nil
        }
        XCTAssertEqual(refused(AISettingsPatch()), "ai")
        XCTAssertEqual(refused(AISettingsPatch(favouritesRule: "voicemail")), "ai.favourites_rule")
        XCTAssertEqual(refused(AISettingsPatch(knownRule: "")), "ai.known_rule")
        XCTAssertEqual(refused(AISettingsPatch(unknownRule: "unknown")), "ai.unknown_rule")
        XCTAssertEqual(refused(AISettingsPatch(knownNumbers: ["0612345678"])), "ai.known_numbers", "not canonical")
        XCTAssertEqual(refused(AISettingsPatch(knownNumbers: ["+31612345678", "+31612345678"])), "ai.known_numbers", "twice")
        XCTAssertEqual(refused(AISettingsPatch(knownNumbers: ["+31909123456"])), "ai.known_numbers", "a number Link may not call")
        let many = (0..<129).map { "+316\(String(format: "%08d", 10_000_000 + $0))" }
        XCTAssertNil(refused(AISettingsPatch(knownNumbers: Array(many.prefix(128)))))
        XCTAssertEqual(refused(AISettingsPatch(knownNumbers: many)), "ai.known_numbers", "at most 128")
        for days in [7, 30, 90] { XCTAssertNil(refused(AISettingsPatch(retentionDays: days)), "\(days)") }
        for days in [0, 1, 14, 31, 365] { XCTAssertEqual(refused(AISettingsPatch(retentionDays: days)), "ai.retention_days", "\(days)") }
        XCTAssertNil(refused(AISettingsPatch(budgetCents: 0)))
        XCTAssertNil(refused(AISettingsPatch(budgetCents: 1_000_000)))
        XCTAssertEqual(refused(AISettingsPatch(budgetCents: 1_000_001)), "ai.budget_cents")
        XCTAssertEqual(refused(AISettingsPatch(budgetCents: -1)), "ai.budget_cents")
        XCTAssertNil(refused(AISettingsPatch(rateCentsPerMinute: 10_000)))
        XCTAssertEqual(refused(AISettingsPatch(rateCentsPerMinute: 10_001)), "ai.rate_cents_per_minute")
        XCTAssertEqual(refused(AISettingsPatch(rateCentsPerMinute: -1)), "ai.rate_cents_per_minute")

        // A field present replaces the stored one; the rest stay.
        let merged = try? AIRules.merge(d, AISettingsPatch(favouritesBreakQuiet: true, knownRule: "ring")).get()
        XCTAssertEqual(merged, AISettings(favouritesBreakQuiet: true, knownRule: "ring"))
    }

    func testProfileChangePreservesOldCallersButRejectsNewOnes() throws {
        let old = DialingProfile.current.isDutch ? ["+32470123456", "+32470123457"] : ["+31612345678", "1233"]
        let stored = AISettings(knownNumbers: old, retentionDays: 7, budgetCents: 1250)
        let kept = try AIRules.merge(stored, AISettingsPatch(knownNumbers: [old[0]])).get()
        XCTAssertEqual(kept, AISettings(knownNumbers: [old[0]], retentionDays: 7, budgetCents: 1250))
        XCTAssertThrowsError(try AIRules.merge(kept, AISettingsPatch(knownNumbers: old)).get())
        XCTAssertThrowsError(try AIRules.add(old[0], to: []).get())
        guard case .refused = NumberRules.normalizeOutbound(old[0]) else { return XCTFail("call") }
        guard case .refused = SMSRules.recipient(old[0]) else { return XCTFail("text") }
        XCTAssertFalse(AIRules.validKnown(["112"], keeping: ["112"]))
    }

    func testKnownNumbers() {
        XCTAssertEqual(try? AIRules.knownNumber("06 12 34 56 78").get(), "+31612345678")
        XCTAssertEqual(try? AIRules.knownNumber("+31 (0)6 1234 5678").get(), "+31612345678")
        guard case .failure(.number) = AIRules.knownNumber("abc") else { return XCTFail("letters") }
        XCTAssertEqual(try? AIRules.add("0612345678", to: []).get(), .addKnown("+31612345678"))
        guard case .failure(.duplicate) = AIRules.add("06-12345678", to: ["+31612345678"]) else { return XCTFail("duplicate") }
        let full = (0..<128).map { "+316\(String(format: "%08d", 10_000_000 + $0))" }
        guard case .failure(.full) = AIRules.add("0201234567", to: full) else { return XCTFail("full") }
        XCTAssertEqual(AIRules.KnownRefusal.full.message, "Up to 128 known numbers.")
    }

    func testRetentionAsksBeforeShortening() {
        let ninety = AISettings(retentionDays: 90)
        XCTAssertTrue(AIChange.retentionDays(30).shortensRetention(from: ninety))
        XCTAssertTrue(AIChange.retentionDays(7).shortensRetention(from: AISettings(retentionDays: 30)))
        XCTAssertFalse(AIChange.retentionDays(90).shortensRetention(from: AISettings(retentionDays: 30)))
        XCTAssertFalse(AIChange.retentionDays(90).shortensRetention(from: ninety))
        XCTAssertFalse(AIChange.budgetCents(0).shortensRetention(from: ninety))
        XCTAssertEqual(AIRules.shortenTitle(7), "Keep for 7\u{00A0}days?")
        XCTAssertTrue(AIRules.shortenMessage(30).contains("can't be undone"))
    }

    func testMoney() {
        XCTAssertEqual(AIRules.dollars(0), "$0.00")
        XCTAssertEqual(AIRules.dollars(10), "$0.10")
        XCTAssertEqual(AIRules.dollars(168), "$1.68")
        XCTAssertEqual(AIRules.dollars(1_000_000), "$10,000.00")
        XCTAssertEqual(AIRules.dollars(123_456_789), "$1,234,567.89")
        XCTAssertEqual(AIRules.budgetText(0), "Off")
        XCTAssertEqual(AIRules.budgetText(1000), "$10.00 a month")
        // The rate in US dollars a minute, from the whole cents Link keeps: 4 cents is $0.04,
        // never $4.00.
        XCTAssertEqual(AIRules.rateText(0), "Unknown")
        XCTAssertEqual(AIRules.rateText(4), "$0.04 a minute")
        XCTAssertEqual(AIRules.rateText(500), "$5.00 a minute")
        XCTAssertEqual(AIRules.rateText(10_000), "$100.00 a minute")

        // Both editors take dollars with a decimal point or comma and at most two decimals.
        let dollars: [(String, Int?)] = [
            ("10", 1000), ("10.5", 1050), ("10,5", 1050), ("10.05", 1005), ("$10", 1000), (" $ 7,50 ", 750), ("0,50", 50), ("0", 0),
            ("0012", 1200), ("", nil), ("  ", nil), ("$", nil), ("abc", nil), ("1.234", nil), ("1,234", nil), ("1,000", nil),
            ("1.000,00", nil), ("1,000.25", nil), ("1..2", nil), ("1.2.3", nil), ("-5", nil), ("+5", nil), ("5-", nil), ("10.", nil),
            (".5", nil), ("1e3", nil), ("٣", nil), ("10000000", nil), ("5 cents", nil), ("4¢", nil),
        ]
        for (text, want) in dollars { XCTAssertEqual(AIRules.parseDollars(text), want, text) }
        XCTAssertEqual(try? AIRules.budgetChange("10000").get(), .budgetCents(1_000_000))
        XCTAssertNil(try? AIRules.budgetChange("10000.01").get())
        XCTAssertEqual(try? AIRules.rateChange("0.04").get(), .rateCentsPerMinute(4))
        XCTAssertEqual(try? AIRules.rateChange("100").get(), .rateCentsPerMinute(10_000))
        XCTAssertEqual(try? AIRules.rateChange("4").get(), .rateCentsPerMinute(400))

        // What the dialogs show reads back as the same cents, whatever Link had saved.
        XCTAssertEqual(AIRules.editText(0), "")
        XCTAssertEqual(AIRules.editText(4), "0.04")
        XCTAssertEqual(AIRules.editText(50), "0.50")
        XCTAssertEqual(AIRules.editText(1000), "10.00")
        XCTAssertEqual(AIRules.editText(1_000_000), "10000.00")
        for cents in [1, 4, 9, 10, 99, 100, 101, 168, 999, 1000, 10_000, 123_456, 1_000_000] {
            XCTAssertEqual(AIRules.parseDollars(AIRules.editText(cents)), cents, "\(cents)")
        }

        // The warning at 80%, only while a budget is set.
        XCTAssertFalse(AIRules.budgetAlert(estimatedCents: 799, budgetCents: 1000))
        XCTAssertTrue(AIRules.budgetAlert(estimatedCents: 800, budgetCents: 1000))
        XCTAssertTrue(AIRules.budgetAlert(estimatedCents: 1500, budgetCents: 1000))
        XCTAssertFalse(AIRules.budgetAlert(estimatedCents: 1_000_000, budgetCents: 0))
        XCTAssertTrue(AIRules.budgetAlert(estimatedCents: 1, budgetCents: 1))
        XCTAssertNil(AIRules.budgetUsed(estimatedCents: 5, budgetCents: 0))
        XCTAssertEqual(AIRules.budgetUsed(estimatedCents: 250, budgetCents: 1000), 0.25)
        XCTAssertEqual(AIRules.budgetLine(estimatedCents: 810, budgetCents: 1000), "$8.10 of $10.00 · 81%")
        XCTAssertNil(AIRules.budgetLine(estimatedCents: 810, budgetCents: 0))

        // A budget with no rate counts nothing: the editor and the page say so.
        XCTAssertTrue(AIRules.budgetWithoutRate(AISettings(budgetCents: 1000)))
        XCTAssertFalse(AIRules.budgetWithoutRate(AISettings(budgetCents: 1000, rateCentsPerMinute: 4)))
        XCTAssertFalse(AIRules.budgetWithoutRate(AISettings(budgetCents: 0)))
        XCTAssertFalse(AIRules.budgetWithoutRate(AISettings(rateCentsPerMinute: 4)))
    }

    func testStatusWords() {
        let s = AIStatus(month: "2026-12", seconds: 120, estimatedCents: 10, issues: [])
        XCTAssertEqual(AIRules.month("2026-12"), "December 2026")
        XCTAssertEqual(AIRules.month("2027-01"), "January 2027")
        XCTAssertEqual(AIRules.month("soon"), "soon")
        XCTAssertEqual(AIRules.minutes(0), "0\u{00A0}min")
        XCTAssertEqual(AIRules.minutes(1), "1\u{00A0}min")
        XCTAssertEqual(AIRules.minutes(120), "2\u{00A0}min")
        XCTAssertEqual(AIRules.minutes(121), "3\u{00A0}min")
        XCTAssertEqual(AIRules.usageLine(s, rateCents: 5), "2\u{00A0}min · about $0.10")
        XCTAssertEqual(AIRules.usageLine(AIStatus(month: "2026-12", seconds: 60, estimatedCents: 0), rateCents: 0), "1\u{00A0}min · cost unknown")
        XCTAssertEqual(AIRules.usageLine(s, rateCents: nil), "2\u{00A0}min · about $0.10", "an older Link without the group")
        // Once the rate is 0, an earlier answer's estimate has no price either.
        XCTAssertEqual(AIRules.usageLine(s, rateCents: 0), "2\u{00A0}min · cost unknown")

        // The budget warning from the phone's own sum when the answer doesn't say it (yet), only
        // with a rate (contract 4.12).
        XCTAssertEqual(AIRules.warnings(s, settings: AISettings(budgetCents: 12, rateCentsPerMinute: 5)), [.budgetWarning])
        XCTAssertEqual(AIRules.warnings(s, settings: AISettings(budgetCents: 13, rateCentsPerMinute: 5)), [])
        XCTAssertEqual(AIRules.warnings(s, settings: AISettings(budgetCents: 12)), [], "no rate: nothing to warn with")
        XCTAssertEqual(AIRules.warnings(s, settings: nil), [])
        var all = s
        all.issues = ["openai_unavailable", "budget_warning"]
        XCTAssertEqual(AIRules.warnings(all, settings: AISettings(budgetCents: 12, rateCentsPerMinute: 5)), [.openaiUnavailable, .budgetWarning], "once")
        XCTAssertEqual(AIRules.rowSummary(status: all, settings: nil), "OpenAI can't be reached and 1 more")

        // An earlier answer's warning, with a high estimate, after the rate went to 0 or the
        // budget was turned off: the warning needs both, so it goes; the other issues stay.
        var cached = AIStatus(month: "2026-12", seconds: 6000, estimatedCents: 2400, issues: ["budget_warning", "openai_unavailable"])
        XCTAssertEqual(AIRules.warnings(cached, settings: AISettings(budgetCents: 2500)), [.openaiUnavailable], "no rate")
        XCTAssertEqual(AIRules.warnings(cached, settings: AISettings(rateCentsPerMinute: 40)), [.openaiUnavailable], "budget off")
        XCTAssertEqual(AIRules.warnings(cached, settings: AISettings()), [.openaiUnavailable], "neither")
        XCTAssertEqual(AIRules.rowSummary(status: cached, settings: AISettings(budgetCents: 2500)), "OpenAI can't be reached and 1 more")
        cached.issues = ["budget_warning"]
        XCTAssertEqual(AIRules.warnings(cached, settings: AISettings(budgetCents: 2500)), [])
        // Without a rate its $24.00 has no price: cost unknown, as on Link AI's page. With a rate
        // (the budget off) the estimate stays.
        let noRateRow = AIRules.row(status: cached, settings: AISettings(budgetCents: 2500))
        XCTAssertEqual(noRateRow.summary, "The budget needs a rate")
        XCTAssertTrue(noRateRow.attention)
        XCTAssertTrue(AIRules.row(status: nil, settings: AISettings(budgetCents: 2500)).attention)
        XCTAssertFalse(AIRules.row(status: cached, settings: AISettings()).attention)
        XCTAssertEqual(AIRules.usageLine(cached, rateCents: 0), "100\u{00A0}min · cost unknown")
        XCTAssertEqual(AIRules.rowSummary(status: cached, settings: AISettings()), "100\u{00A0}min · cost unknown")
        XCTAssertEqual(AIRules.rowSummary(status: cached, settings: AISettings(rateCentsPerMinute: 40)), "100\u{00A0}min · about $24.00")
        // Valid warnings stay: with a budget and a rate, Link's warning stands even when the
        // phone's own sum is below 80% (Link counts it), and without the settings nothing is
        // dropped.
        XCTAssertEqual(AIRules.warnings(cached, settings: AISettings(budgetCents: 2500, rateCentsPerMinute: 40)), [.budgetWarning])
        XCTAssertEqual(AIRules.warnings(cached, settings: AISettings(budgetCents: 100_000, rateCentsPerMinute: 40)), [.budgetWarning])
        XCTAssertEqual(AIRules.warnings(cached, settings: nil), [.budgetWarning], "an older Link without the group")
        XCTAssertEqual(AIRules.rowSummary(status: cached, settings: nil), "Close to the monthly budget")
        XCTAssertEqual(AIRules.rowSummary(status: s, settings: AISettings(rateCentsPerMinute: 5)), "2\u{00A0}min · about $0.10")
        XCTAssertEqual(AIRules.rowSummary(status: nil, settings: AISettings()), AIRules.rowLine)
        for issue in AIIssue.allCases {
            XCTAssertFalse(AIRules.issueTitle(issue).isEmpty)
            XCTAssertFalse(AIRules.issueLine(issue).isEmpty)
        }
        // OpenAI runs only the assistant: transcripts and summaries are made at home and go on.
        let openai = AIRules.issueLine(.openaiUnavailable)
        XCTAssertTrue(openai.contains("transcripts and summaries are still made at home"), openai)
        XCTAssertFalse(openai.contains("summaries wait"), openai)
        // OpenAI may be back already, and a call that goes straight to the assistant never rings:
        // nothing unconditional, and no voicemail promised.
        XCTAssertTrue(openai.hasPrefix("The assistant may not answer calls for now."), openai)
        XCTAssertTrue(openai.contains("calls that go straight to it (Assistant answers, suspected spam or sent from a phone) are missed"), openai)
        XCTAssertTrue(openai.contains("other calls go on as if it were off"), openai)
        for unconditional in ["Calls still ring", "can't answer calls until", "voicemail"] {
            XCTAssertFalse(openai.contains(unconditional), openai)
        }
    }

    func testAStalledWorkerNeverSaysCallsAreWaiting() throws {
        // Link also reports it for a worker gone with nothing queued (worker_health_test.go).
        let idle = AIStatus(month: "2026-12", seconds: 0, estimatedCents: 0, issues: ["transcription_stalled"])
        let title = AIRules.issueTitle(.transcriptionStalled), line = AIRules.issueLine(.transcriptionStalled)
        XCTAssertEqual(title, "Transcription needs a look")
        XCTAssertEqual(line, "The AI worker at home may be offline or falling behind.")
        for claim in ["wait", "recorded calls", "stuck"] {
            XCTAssertFalse((title + " " + line).lowercased().contains(claim), claim)
        }
        // The same as the push (server_alerts.json): the worker may be offline or falling behind.
        XCTAssertTrue(try XCTUnwrap(ServerChange.transcriptionStalled.alertText).body.contains("offline or falling behind"))
        XCTAssertEqual(AIRules.rowSummary(status: idle, settings: nil), title)
    }

    func testSearchQueries() {
        XCTAssertEqual(ConversationSearchRules.query(""), .empty)
        XCTAssertEqual(ConversationSearchRules.query("  \n "), .empty)
        XCTAssertEqual(ConversationSearchRules.query("  afspraak "), .ok("afspraak"))
        XCTAssertEqual(ConversationSearchRules.query(String(repeating: "a", count: 120)), .ok(String(repeating: "a", count: 120)))
        XCTAssertEqual(ConversationSearchRules.query(String(repeating: "a", count: 121)), .tooLong)
        XCTAssertEqual(ConversationSearchRules.query("  " + String(repeating: "é", count: 120) + "  "), .ok(String(repeating: "é", count: 120)))
        // Counted as the server counts: Unicode scalars (Go runes), so a flag is two.
        XCTAssertEqual(ConversationSearchRules.query(String(repeating: "🇳🇱", count: 61)), .tooLong)
        XCTAssertEqual(ConversationSearchRules.query(String(repeating: "🇳🇱", count: 60)), .ok(String(repeating: "🇳🇱", count: 60)))
    }
}

/// The models: conversation search's pause, stale answers and pages; the status; and Link AI
/// changes through the shared settings, with their conflicts.
@MainActor
final class LinkAIModelTests: XCTestCase {
    private static let page = #"""
        {"entries":[
          {"call_id":"3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70","direction":"inbound","outcome":"answered","remote":{"number":"+31612345678","presentation":"allowed"},
           "started_at":"2026-12-10T18:47:02Z","ended_at":"2026-12-10T18:59:31Z","transcript":"ready"}
        ],"next_before":"PAGE2"}
        """#
    private static let page2 = #"""
        {"entries":[
          {"call_id":"3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70","direction":"inbound","outcome":"answered","remote":{"number":"+31612345678","presentation":"allowed"},
           "started_at":"2026-12-10T18:47:02Z","ended_at":"2026-12-10T18:59:31Z","transcript":"ready"},
          {"call_id":"5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d","direction":"outbound","outcome":"completed","remote":{"number":"+31201234567","presentation":"allowed"},
           "started_at":"2026-12-09T10:00:00Z","ended_at":"2026-12-09T10:05:00Z","transcript":"ready"}
        ]}
        """#

    private func searches(_ r: ModelRig) throws -> [HistorySearchRequest] {
        try r.transport.requests.filter { $0.method == "POST" && $0.url.path == "/v1/history/search" }
            .map { try LinkJSON.decode(HistorySearchRequest.self, from: $0.body ?? Data()) }
    }

    private func pause(_ r: ModelRig) async {
        await r.settle()
        let end = r.clock.now.addingTimeInterval(ConversationSearchRules.debounce)
        while r.clock.fireNext(until: end) { await r.settle() }
        await r.settle()
    }

    func testEmptySearchPagesCanStillLeadToResults() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.conversationSearch
        r.transport.answer("POST /v1/history/search", body: #"{"entries":[],"next_before":"PAGE2"}"#)
        s.setQuery("afspraak")
        await pause(r)
        XCTAssertEqual(s.nextBefore, "PAGE2")
        r.transport.answer("POST /v1/history/search", body: #"{"entries":[],"next_before":"PAGE3"}"#)
        s.loadMore()
        await s.settle()
        XCTAssertEqual(s.nextBefore, "PAGE3")
        r.transport.answer("POST /v1/history/search", body: Self.page2)
        s.loadMore()
        await s.settle()
        XCTAssertEqual(try searches(r).last?.before, "PAGE3")
        XCTAssertEqual(s.results.count, 2)
        XCTAssertNil(s.nextBefore)
    }

    func testSearchWaitsForTypingToPause() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.conversationSearch
        s.setQuery("a")
        s.setQuery("af")
        s.setQuery(" afspraak ")
        await r.settle()
        XCTAssertTrue(s.searching)
        XCTAssertEqual(try searches(r), [], "nothing while typing")
        r.transport.answer("POST /v1/history/search", body: Self.page)
        await pause(r)
        XCTAssertEqual(try searches(r), [HistorySearchRequest(query: "afspraak")], "one search, trimmed")
        XCTAssertFalse(s.searching)
        XCTAssertTrue(s.answered)
        XCTAssertEqual(s.query, "afspraak")
        XCTAssertEqual(s.results.map(\.callId), ["3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"])
        XCTAssertEqual(s.nextBefore, "PAGE2")
        XCTAssertFalse(r.logs.all.joined().contains("afspraak"), "the query stays out of the log")

        // The same query again (a space added) sends nothing.
        s.setQuery("afspraak  ")
        await pause(r)
        XCTAssertEqual(try searches(r).count, 1)

        // Show more: the same query with the cursor; a call on both pages shows once, and a
        // page without a cursor ends it.
        r.transport.answer("POST /v1/history/search", body: Self.page2)
        s.loadMore()
        await r.settle()
        XCTAssertEqual(try searches(r).last, HistorySearchRequest(query: "afspraak", before: "PAGE2"))
        XCTAssertEqual(s.results.count, 2)
        XCTAssertNil(s.nextBefore)
        s.loadMore()
        await r.settle()
        XCTAssertEqual(try searches(r).count, 2, "nothing more to load")

        // Cleared: everything goes.
        s.setQuery("  ")
        XCTAssertEqual(s.results, [])
        XCTAssertFalse(s.active)
    }

    func testAnOlderAnswerIsDropped() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.conversationSearch
        let gate = Gate()
        r.transport.hold("POST /v1/history/search", until: gate)
        s.setQuery("tandarts")
        // Not `pause`: settling would wait for the held search.
        for _ in 0..<50 { await Task.yield() }
        XCTAssertTrue(r.clock.fireNext(until: r.clock.now.addingTimeInterval(ConversationSearchRules.debounce)))
        for _ in 0..<50 { await Task.yield() }
        XCTAssertEqual(try searches(r).map(\.query), ["tandarts"])
        XCTAssertTrue(s.searching, "the first search is on its way")
        // A new query while it is: the older answer must not show under it.
        r.transport.answer("POST /v1/history/search", body: Self.page)
        s.setQuery("afspraak")
        await pause(r)
        XCTAssertEqual(s.results.count, 1)
        // The held search is answered only now, with two calls.
        r.transport.answer("POST /v1/history/search", body: Self.page2)
        gate.release()
        await r.settle()
        XCTAssertEqual(s.query, "afspraak")
        XCTAssertEqual(s.results.map(\.callId), ["3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"], "the older answer was dropped")
        XCTAssertEqual(try searches(r).map(\.query), ["tandarts", "afspraak"])
    }

    func testSearchFailures() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.conversationSearch
        // Too long: nothing is sent.
        s.setQuery(String(repeating: "x", count: 121))
        await pause(r)
        XCTAssertTrue(s.tooLong)
        XCTAssertTrue(s.active)
        XCTAssertEqual(try searches(r), [])

        // Unreachable, then Try again.
        r.transport.fail("POST /v1/history/search", TransportError.unreachable("offline"))
        s.setQuery("afspraak")
        await pause(r)
        XCTAssertEqual(s.error, ConversationSearchRules.unreachable)
        XCTAssertFalse(s.searching)
        r.transport.answer("POST /v1/history/search", body: Self.page)
        s.retry()
        await r.settle()
        XCTAssertNil(s.error)
        XCTAssertEqual(s.results.count, 1)

        // A refusal and a server problem say so.
        r.transport.answer("POST /v1/history/search", status: 422, body: #"{"error":{"code":"invalid_field","field":"query","message":"x"}}"#)
        s.setQuery("iets anders")
        await pause(r)
        XCTAssertEqual(s.error, ConversationSearchRules.refused)
        r.transport.answer("POST /v1/history/search", status: 503, body: "")
        s.setQuery("nog iets")
        await pause(r)
        XCTAssertEqual(s.error, ConversationSearchRules.serverProblem)

        // An older Link: the section hides, and nothing more is sent until sign-out.
        r.transport.answer("POST /v1/history/search", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        s.setQuery("afspraak bij de tandarts")
        await pause(r)
        XCTAssertTrue(s.notFound)
        XCTAssertFalse(s.active)
        let sent = try searches(r).count
        s.setQuery("weer iets")
        await pause(r)
        XCTAssertEqual(try searches(r).count, sent)
        s.clear()
        XCTAssertFalse(s.notFound)
    }

    func testDeletedCallsLeaveTheResults() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.conversationSearch
        r.transport.answer("POST /v1/history/search", body: Self.page2)
        s.setQuery("afspraak")
        await pause(r)
        XCTAssertEqual(s.results.count, 2)
        XCTAssertNotNil(s.entry("5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"))
        s.remove(["5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"])
        XCTAssertEqual(s.results.map(\.callId), ["3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"])
    }

    func testTheStatus() async {
        let r = ModelRig(enrolled: true)
        let a = r.model.aiStatus
        r.transport.answer("GET /v1/ai/status", fixture: "ai_status.json")
        await a.reload()
        XCTAssertEqual(a.status?.seconds, 120)
        XCTAssertEqual(a.status?.issueValues.count, 4)
        XCTAssertFalse(a.failed)
        // Unreachable: the last answer stays.
        r.transport.fail("GET /v1/ai/status", TransportError.unreachable("offline"))
        await a.reload()
        XCTAssertTrue(a.failed)
        XCTAssertEqual(a.status?.seconds, 120)
        // An older Link: hidden.
        r.transport.answer("GET /v1/ai/status", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await a.reload()
        XCTAssertTrue(a.notFound)
        XCTAssertNil(a.status)
        XCTAssertFalse(a.failed)
    }

    func testAIAlertsOpenLinkAI() async {
        let r = ModelRig(enrolled: true)
        for change in [ServerChange.openaiUnavailable, .transcriptionStalled, .summariesFailing, .budgetWarning, .aiSettings] {
            r.transport.answer("GET /v1/settings", fixture: "settings_response_ai.json")
            await r.model.alertOpened(.server(change: change))
            XCTAssertEqual(r.model.route, .linkAI)
            r.model.routeHandled()
        }
    }

    func testShorterRetentionReloadsCachedContent() async {
        let r = ModelRig(enrolled: true)
        let s = r.model.settings
        r.transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        await s.reload()
        r.transport.answer("GET /v1/settings", fixture: "settings_response_ai.json")
        r.transport.answer("GET /v1/history", body: #"{"entries":[]}"#)
        await s.reload()
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0 == "GET /v1/history" }.count, 1)
    }

    func testRetentionConflictRequiresANewChoice() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.settings
        var short = try LinkJSON.decode(SettingsResponse.self, from: Repo.fixture("settings_response_default.json"))
        short.ai?.retentionDays = 7
        r.transport.answer("GET /v1/settings", body: String(decoding: try LinkJSON.encode(short), as: UTF8.self))
        await s.reload()
        var long = short
        long.version += 1
        long.ai?.retentionDays = 90
        r.transport.answer("PATCH /v1/settings", status: 409, body: #"{"error":{"code":"settings_changed","message":"x"}}"#)
        r.transport.answer("GET /v1/settings", body: String(decoding: try LinkJSON.encode(long), as: UTF8.self))
        XCTAssertNil(s.change(AIChange.retentionDays(30)))
        await r.settle()
        XCTAssertEqual(s.ai?.retentionDays, 90)
        XCTAssertEqual(s.aiError, SettingsModel.changedElsewhere)
        XCTAssertEqual(r.transport.requests.filter { $0.method == "PATCH" }.count, 1)
    }

    func testAChangeAfterAConflictKeepsTheOtherPhonesNumber() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.settings
        r.transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        await s.reload()
        XCTAssertEqual(s.ai, AISettings())
        // Another phone added a number meanwhile: 409, read again, and only this phone's
        // number added to that list.
        var newer = try LinkJSON.decode(SettingsResponse.self, from: Repo.fixture("settings_response_default.json"))
        newer.version = 1
        newer.ai?.knownNumbers = ["+31201234567"]
        var after = newer
        after.version = 2
        after.ai?.knownNumbers = ["+31201234567", "+31612345678"]
        r.transport.answer("PATCH /v1/settings", status: 409, body: #"{"error":{"code":"settings_changed","message":"x"}}"#)
        r.transport.answer("GET /v1/settings", body: String(decoding: try LinkJSON.encode(newer), as: UTF8.self))
        r.transport.answer("PATCH /v1/settings", body: String(decoding: try LinkJSON.encode(after), as: UTF8.self))
        XCTAssertNil(s.change(AIChange.addKnown("+31612345678")))
        XCTAssertEqual(s.shownAI?.knownNumbers, ["+31612345678"], "shown at once")
        XCTAssertNotNil(s.pendingAI)
        await r.settle()
        let patches = try r.transport.requests.filter { $0.method == "PATCH" }.map { try LinkJSON.decode(SettingsPatchRequest.self, from: $0.body ?? Data()) }
        XCTAssertEqual(patches, [
            SettingsPatchRequest(version: 0, ai: AISettingsPatch(knownNumbers: ["+31612345678"])),
            SettingsPatchRequest(version: 1, ai: AISettingsPatch(knownNumbers: ["+31201234567", "+31612345678"])),
        ])
        XCTAssertEqual(s.ai?.knownNumbers, ["+31201234567", "+31612345678"])
        XCTAssertNil(s.aiError)
        XCTAssertFalse(r.logs.all.joined().contains("612345678"), "known numbers stay out of the log")

        // A value Link would refuse isn't sent, and says why.
        XCTAssertEqual(s.change(AIChange.retentionDays(14)), AIRules.retentionRefused)
        XCTAssertEqual(s.aiError, AIRules.retentionRefused)
        XCTAssertNil(s.quietHoursError, "about Link AI, not quiet hours")
        XCTAssertEqual(r.transport.requests.filter { $0.method == "PATCH" }.count, 2)
    }

    func testAnOlderLinkHasNoAIGroup() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.settings
        r.transport.answer("GET /v1/settings", body: String(decoding: try LinkAIWireTests.olderSettings(), as: UTF8.self))
        await s.reload()
        XCTAssertNil(s.ai)
        XCTAssertNil(s.shownAI)
        XCTAssertEqual(s.change(AIChange.budgetCents(1000)), SettingsModel.unreachable)
        XCTAssertEqual(r.transport.requests.filter { $0.method == "PATCH" }.count, 0)
    }
}
