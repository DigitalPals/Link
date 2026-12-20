import Foundation
import XCTest
@testable import LinkKit

final class RecentsTests: XCTestCase {
    let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T12:00:00Z"))
    let me = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"

    func entry(
        _ outcome: String, direction: String = "inbound", reason: String? = nil, device: String? = nil, handledBy: HandledBy? = nil,
        number: String? = "+31201234567", presentation: String = "allowed", start: String = "2026-12-10T18:30:00Z",
        answered: String? = nil, end: String = "2026-12-10T18:33:00Z"
    ) -> HistoryEntry {
        HistoryEntry(
            callId: "id-\(outcome)-\(start)", direction: direction, outcome: outcome, endReason: reason, device: device, handledBy: handledBy,
            remote: RemoteParty(number: number, presentation: presentation), startedAt: start, answeredAt: answered, endedAt: end
        )
    }

    func row(_ e: HistoryEntry, seenUpTo: Date? = nil) -> RecentRow {
        RecentsRules.row(e, selfDeviceId: me, seenUpTo: seenUpTo, calendar: cal)
    }

    /// The same rows as Android's RecentsTest (and the design's mockups).
    func testRowsReadLikeTheMockups() {
        let other = row(entry("answered", reason: "completed", device: "answered_elsewhere", handledBy: HandledBy(deviceId: "x", name: "iPhone Duo"), answered: "2026-12-10T18:30:10Z"))
        XCTAssertEqual(other.title, "020 123 4567")
        XCTAssertEqual(other.subtitle, "Answered on iPhone Duo · 19:30 · 3 min")
        XCTAssertEqual(other.icon, .incoming)

        let mine = row(entry("completed", direction: "outbound", reason: "completed", device: "originator", handledBy: HandledBy(deviceId: me, name: "Galaxy Z Fold8"),
                             start: "2026-12-10T19:51:00Z", answered: "2026-12-10T19:51:20Z", end: "2026-12-10T20:03:20Z"))
        XCTAssertEqual(mine.subtitle, "This phone · 20:51 · 12 min")
        XCTAssertEqual(mine.icon, .outgoing)

        let missed = row(entry("missed", reason: "no_devices", start: "2026-12-10T07:02:00Z", end: "2026-12-10T07:02:00Z"))
        XCTAssertEqual(missed.subtitle, "Missed · 08:02 · no phone reachable")
        XCTAssertTrue(missed.missed)
        XCTAssertEqual(missed.icon, .missed)

        // Quiet hours: no phone rang; the caller went to voicemail.
        let quiet = entry("missed", reason: "quiet_hours", device: "cleared", start: "2026-12-10T22:10:00Z", end: "2026-12-10T22:10:00Z")
        let rq = row(quiet)
        XCTAssertEqual(rq.subtitle, "Missed · 23:10 · quiet hours")
        XCTAssertEqual(rq.detail, "Didn't ring · quiet hours")
        XCTAssertEqual(RecentsRules.callLine(quiet, cal), "23:10 · didn't ring · quiet hours")
        XCTAssertTrue(rq.missed)
        XCTAssertEqual(rq.icon, .missed)

        let declinedHere = row(entry("missed", reason: "caller_cancelled", device: "declined", start: "2026-12-10T16:45:00Z"))
        XCTAssertEqual(declinedHere.subtitle, "Declined on this phone · 17:45")
        XCTAssertFalse(declinedHere.missed)
        XCTAssertEqual(declinedHere.icon, .declined)

        let cancelled = row(entry("missed", reason: "caller_cancelled", device: "cleared", start: "2026-12-10T21:04:05Z", end: "2026-12-10T21:04:29Z"))
        XCTAssertEqual(cancelled.detail, "Rang 24 s · the caller hung up")

        let noAnswer = row(entry("not_connected", direction: "outbound", reason: "timeout", handledBy: HandledBy(deviceId: "x", name: "iPhone Duo"), start: "2026-12-10T08:12:00Z"))
        XCTAssertEqual(noAnswer.subtitle, "iPhone Duo · 09:12 · no answer")
        XCTAssertEqual(noAnswer.icon, .outgoingMissed)
    }

    /// The shared call the assistant couldn't answer (`assistant_failed` with no assistant part,
    /// history_response_assistant_unanswered.json): the phones may never have rung, so nothing
    /// says they rang. The row says why once; opened, it adds only when (as Android's
    /// AssistantUnansweredTest).
    func testAnAssistantThatCouldntAnswerClaimsNoRing() throws {
        let history = try LinkJSON.decode(HistoryResponse.self, from: Repo.fixture("history_response_assistant_unanswered.json"))
        XCTAssertEqual(history.entries.count, 1)
        let e = try XCTUnwrap(history.entries.first)
        XCTAssertEqual(e.endReasonValue, .assistantFailed)
        XCTAssertNil(e.assistant)
        let r = row(e)
        XCTAssertTrue(r.missed)
        XCTAssertEqual(r.icon, .missed)
        XCTAssertEqual(r.title, "Withheld number")
        XCTAssertNil(r.callBack)
        XCTAssertEqual(r.subtitle, "Missed · 22:04 · assistant couldn't answer")
        XCTAssertEqual(r.summary, "Missed · assistant couldn't answer")
        XCTAssertTrue(r.wrapsSummary)
        XCTAssertEqual(r.detail, "Today, 22:04")
        XCTAssertEqual(r.calls.map(\.line), ["22:04 · the assistant couldn't answer"])
        XCTAssertEqual(RecentsRules.callLine(e, cal), "22:04 · the assistant couldn't answer")
        // The opened row shows the summary and the detail: the reason once.
        XCTAssertEqual("\(r.summary) \(r.detail)".components(separatedBy: "couldn't answer").count - 1, 1)
        for text in [r.subtitle, r.summary, r.detail] + r.calls.map(\.line) {
            for word in ["rang", "ring", "declined", "voicemail"] {
                XCTAssertFalse(text.localizedCaseInsensitiveContains(word), "\(word) in \(text)")
            }
        }

        // From a shown number, two in a row fold: each call's line is its time and the reason.
        var shown = e
        shown.remote = RemoteParty(number: "+31201234567", presentation: "allowed")
        var earlier = shown
        earlier.callId = "earlier"
        earlier.startedAt = "2026-12-10T20:58:00Z"
        earlier.endedAt = "2026-12-10T20:58:12Z"
        let folded = RecentsRules.sections([shown, earlier], selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: false, fold: true)
        let f = try XCTUnwrap(folded.first?.rows.first)
        XCTAssertEqual(f.count, 2)
        XCTAssertEqual(f.calls.map(\.line), ["22:04 · the assistant couldn't answer", "21:58 · the assistant couldn't answer"])
        XCTAssertEqual(f.detail, "Today, 22:04")
        XCTAssertEqual(f.summary, "Missed · assistant couldn't answer")

        // Unchanged: a missed ring says how long it rang, also when it ended another way.
        var rang = e
        rang.endReason = "caller_cancelled"
        XCTAssertEqual(row(rang).detail, "Rang 14 s · the caller hung up")
        XCTAssertEqual(RecentsRules.callLine(rang, cal), "22:04 · rang 14 s · the caller hung up")
        // A decline on this phone stays a decline.
        var declined = e
        declined.device = "declined"
        let d = row(declined)
        XCTAssertEqual(d.icon, .declined)
        XCTAssertFalse(d.missed)
        XCTAssertEqual(d.subtitle, "Declined on this phone · 22:04")
        XCTAssertFalse(d.wrapsSummary)
        // With the assistant's part it answered, then stopped working: the assistant's row, and
        // a missed one keeps its ring.
        var after = e
        after.outcome = "assistant"
        after.device = "assistant"
        after.assistant = HistoryAssistant(answeredAt: "2026-12-10T21:04:10Z", outcome: "failed")
        let a = row(after)
        XCTAssertEqual(a.icon, .assistant)
        XCTAssertFalse(a.missed)
        XCTAssertEqual(a.subtitle, "Assistant failed · 22:04")
        XCTAssertEqual(a.detail, "Today, 22:04 · the assistant stopped working")
        XCTAssertEqual(RecentsRules.callLine(after, cal), "22:04 · the assistant stopped working")
        var missedAfter = e
        missedAfter.assistant = HistoryAssistant(answeredAt: "2026-12-10T21:04:10Z", outcome: "failed")
        XCTAssertEqual(row(missedAfter).detail, "Rang 14 s · the assistant stopped working")
        XCTAssertFalse(row(missedAfter).wrapsSummary)
    }

    /// A number in the phone's contacts shows the name, with the number and its label under it.
    func testContactsGiveNames() {
        let names = ContactNames([
            ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("020-1234567", label: "Work")]),
            ContactCard(id: "2", name: "Odido voicemail", phones: [ContactPhone("1233")]),
        ])
        let named = RecentsRules.row(entry("missed"), selfDeviceId: me, seenUpTo: nil, calendar: cal, names: names)
        XCTAssertEqual(named.title, "Sanne Visser")
        XCTAssertEqual(named.numberLine, "020 123 4567 · Work")
        XCTAssertEqual(named.callBack, "+31201234567")
        // Withheld stays withheld; a number without a contact has no second line.
        let withheld = RecentsRules.row(entry("missed", number: nil, presentation: "restricted"), selfDeviceId: me, seenUpTo: nil, calendar: cal, names: names)
        XCTAssertEqual(withheld.title, "Withheld number")
        XCTAssertNil(withheld.numberLine)
        XCTAssertNil(row(entry("missed")).numberLine)
        // Voicemail reads as such, with or without a contact for it.
        let voicemail = entry("completed", direction: "outbound", reason: "completed", device: "originator", number: "1233")
        XCTAssertEqual(row(voicemail).title, "Voicemail")
        XCTAssertEqual(RecentsRules.row(voicemail, selfDeviceId: me, seenUpTo: nil, calendar: cal, names: names).numberLine, "Voicemail")
        let sections = RecentsRules.sections([entry("missed")], selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: false, names: names)
        XCTAssertEqual(sections.first?.rows.first?.title, "Sanne Visser")
    }

    func testWithheldAndUnknown() {
        XCTAssertEqual(row(entry("missed", number: nil, presentation: "restricted")).title, "Withheld number")
        XCTAssertEqual(row(entry("missed", number: nil, presentation: "unavailable")).title, "Unknown number")
        XCTAssertNil(row(entry("missed", number: "+31201234567", presentation: "restricted")).callBack)
        XCTAssertEqual(row(entry("missed")).callBack, "+31201234567")
    }

    func testUnseenMissedCalls() {
        let list = [
            entry("missed", end: "2026-12-10T10:00:00Z"),
            entry("missed", start: "2026-12-10T11:30:00Z", end: "2026-12-10T12:00:00Z"),
            entry("missed", device: "declined", start: "2026-12-10T12:30:00Z", end: "2026-12-10T13:00:00Z"),
            entry("answered", start: "2026-12-10T13:30:00Z", end: "2026-12-10T14:00:00Z"),
        ]
        XCTAssertEqual(RecentsRules.unseenCount(list, seenUpTo: nil), 2)
        XCTAssertEqual(RecentsRules.unseenCount(list, seenUpTo: date("2026-12-10T11:00:00Z")), 1)
        XCTAssertEqual(RecentsRules.unseenCount(list, seenUpTo: date("2026-12-10T12:00:00Z")), 0)
        XCTAssertTrue(row(list[1], seenUpTo: date("2026-12-10T11:00:00Z")).unseen)
        XCTAssertFalse(row(list[0], seenUpTo: date("2026-12-10T11:00:00Z")).unseen)
    }

    func testSectionsAndLabels() {
        let list = [
            entry("answered", start: "2026-12-10T18:30:00Z"),
            entry("missed", start: "2026-12-09T18:30:00Z"),
            entry("completed", direction: "outbound", start: "2026-12-01T18:30:00Z"),
        ]
        let sections = RecentsRules.sections(list, selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: false)
        XCTAssertEqual(sections.map(\.label), ["Today", "Yesterday", "1 Dec"])
        XCTAssertEqual(RecentsRules.sections(list, selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: true).map(\.rows.count).reduce(0, +), 1)
        XCTAssertEqual(cal.dayLabel(date("2026-12-07T12:00:00Z")), "Monday")
        // Midnight in Amsterdam, not UTC: 23:30 UTC on the 9th is already the 10th there.
        XCTAssertEqual(cal.dayLabel(date("2026-12-09T23:30:00Z")), "Today")
        XCTAssertEqual(cal.dayLabel(date("2025-12-10T12:00:00Z")), "10 Dec 2025")
        XCTAssertEqual(RecentsRules.duration(45), "45 s")
        XCTAssertEqual(RecentsRules.duration(65 * 60), "1 h 05 min")
        XCTAssertEqual(RecentsRules.duration(150), "3 min")
        XCTAssertEqual(RecentsRules.duration(3570), "1 h 00 min")
        XCTAssertEqual(RecentsRules.duration(3599), "1 h 00 min")
    }

    func testFixtureRendersWithoutUnknowns() throws {
        let history = try LinkJSON.decode(HistoryResponse.self, from: try Repo.fixture("history_response.json"))
        XCTAssertFalse(history.entries.isEmpty)
        let rows = RecentsRules.sections(history.entries, selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: false).flatMap(\.rows)
        XCTAssertEqual(rows.count, history.entries.count)
        for r in rows {
            XCTAssertFalse(r.subtitle.trimmingCharacters(in: .whitespaces).isEmpty, r.callId)
            XCTAssertFalse(r.title.isEmpty, r.callId)
        }
    }
}
