import Foundation
import XCTest
@testable import LinkKit

/// Follow up on a call: the call-back number, the dates read from a summary and the drafts, on
/// the examples both phones share (server/callsvc/contract/testdata/ai_follow_up.json) and more
/// edge cases. The clock is fixed in December 2026, before the examples' 2030 dates.
final class FollowUpTests: XCTestCase {
    static let amsterdam = TimeZone(identifier: "Europe/Amsterdam")!
    /// Thursday 10 December 2026, 21:30 in Amsterdam.
    static let now = date("2026-12-10T20:30:00Z")

    struct Shared: Decodable {
        struct Callback: Decodable {
            var caller: String?
            var message: String?
            var number: String?
            var source: String?
        }

        struct Rate: Decodable {
            var input: String
            var cents: Int?
        }

        struct Appointment: Decodable {
            var summary: String
            var local: String?
        }

        var callbacks: [Callback]
        var rates: [Rate]
        var appointments: [Appointment]
    }

    func shared() throws -> Shared {
        try JSONDecoder().decode(Shared.self, from: Repo.data("server/callsvc/contract/testdata/ai_follow_up.json"))
    }

    func read(_ summary: String, now: Date = FollowUpTests.now, zone: TimeZone = FollowUpTests.amsterdam) -> Appointment {
        FollowUpRules.appointment(in: summary, now: now, zone: zone)
    }

    // MARK: The shared examples

    func testTheSharedCallBacks() throws {
        let cases = try shared().callbacks
        XCTAssertFalse(cases.isEmpty)
        for c in cases {
            let got = FollowUpRules.suggestedCallBack(message: c.message, caller: c.caller)
            XCTAssertEqual(got?.number, c.number, "\(c.message ?? "-") / \(c.caller ?? "-")")
            XCTAssertEqual(got?.source.rawValue, c.source, "\(c.message ?? "-") / \(c.caller ?? "-")")
        }
    }

    func testTheSharedRates() throws {
        let cases = try shared().rates
        XCTAssertFalse(cases.isEmpty)
        for c in cases {
            let got = try? AIRules.rateChange(c.input).get()
            XCTAssertEqual(got, c.cents.map(AIChange.rateCentsPerMinute), c.input.debugDescription)
            // The budget editor reads dollars the same way.
            if let cents = c.cents { XCTAssertEqual(try? AIRules.budgetChange(c.input).get(), .budgetCents(cents), c.input) }
        }
    }

    func testTheSharedAppointments() throws {
        let cases = try shared().appointments
        XCTAssertFalse(cases.isEmpty)
        for c in cases {
            XCTAssertEqual(read(c.summary).local?.description, c.local, c.summary)
        }
    }

    // MARK: Call back

    /// Only an assistant's message gives a call-back number, and only a shown caller counts;
    /// nothing is taken from the reason or the summary.
    func testTheCallBackOfACall() throws {
        let fixture = try LinkJSON.decode(HistoryResponse.self, from: Repo.fixture("history_response_assistant.json")).entries
        XCTAssertEqual(FollowUpRules.suggestedCallBack(fixture[0]), FollowUpRules.CallBack(number: "+31612345678", source: .message))
        XCTAssertEqual(FollowUpRules.suggestedCallBack(fixture[1]), FollowUpRules.CallBack(number: "+31201234567", source: .caller), "put through: no message")
        let unanswered = try LinkJSON.decode(HistoryResponse.self, from: Repo.fixture("history_response_assistant_unanswered.json")).entries
        XCTAssertNil(FollowUpRules.suggestedCallBack(unanswered[0]), "a withheld caller and no message")

        func entry(_ remote: RemoteParty, outcome: String = "message", callback: String? = nil, reason: String? = nil) -> HistoryEntry {
            HistoryEntry(
                callId: "c", direction: "inbound", outcome: "assistant", remote: remote, startedAt: "2026-12-10T20:00:00Z", endedAt: "2026-12-10T20:01:00Z",
                assistant: HistoryAssistant(
                    answeredAt: "2026-12-10T20:00:15Z", outcome: outcome,
                    message: AssistantMessage(callerName: "Jan de Vries", reason: reason, callbackNumber: callback, urgent: false)
                )
            )
        }
        let shown = RemoteParty(number: "+31201234567", presentation: "allowed")
        // A withheld or unavailable caller's number is never used, even when the history has it.
        XCTAssertNil(FollowUpRules.suggestedCallBack(entry(RemoteParty(number: "+31201234567", presentation: "restricted"))))
        XCTAssertNil(FollowUpRules.suggestedCallBack(entry(RemoteParty(number: "+31201234567", presentation: "unavailable"))))
        XCTAssertEqual(
            FollowUpRules.suggestedCallBack(entry(RemoteParty(number: "+31201234567", presentation: "restricted"), callback: "0612345678")),
            FollowUpRules.CallBack(number: "+31612345678", source: .message), "the message's number still counts"
        )
        // A number in the reason is free text: never dialled.
        XCTAssertNil(FollowUpRules.suggestedCallBack(entry(RemoteParty(presentation: "restricted"), reason: "Bel me terug op 06 12345678")))
        // A refused message number falls back to the caller; a message field outside a message
        // outcome doesn't count.
        XCTAssertEqual(FollowUpRules.suggestedCallBack(entry(shown, callback: "0900 1234567"))?.source, .caller)
        XCTAssertEqual(FollowUpRules.suggestedCallBack(entry(shown, callback: "112"))?.source, .caller)
        XCTAssertEqual(FollowUpRules.suggestedCallBack(entry(shown, outcome: "no_message", callback: "0612345678"))?.source, .caller)
        XCTAssertEqual(FollowUpRules.suggestedCallBack(entry(shown, callback: "  "))?.source, .caller)
        // Neither allowed: no suggestion.
        XCTAssertNil(FollowUpRules.suggestedCallBack(entry(RemoteParty(number: "+4930123456", presentation: "allowed"), callback: "0900 1234567")))
        XCTAssertNil(FollowUpRules.suggestedCallBack(message: nil, caller: nil))
        XCTAssertNil(FollowUpRules.suggestedCallBack(message: "", caller: ""))
    }

    /// The message's Call back offers the same suggestion as Follow up's. When Link won't call
    /// the message's number and it uses the number the call came from, its button names that
    /// number and says where it came from; it still asks first.
    func testAMessageCallBackThatUsesTheCallerSaysSo() throws {
        let shown = "+31201234567"
        let refused = FollowUpRules.suggestedCallBack(message: "0900 1234567", caller: shown)
        XCTAssertEqual(refused, FollowUpRules.CallBack(number: shown, source: .caller))
        XCTAssertTrue(FollowUpRules.fallsBack(message: "0900 1234567", callBack: refused))
        XCTAssertEqual(FollowUpRules.refusal(message: "0900 1234567"), .premium)
        XCTAssertEqual(FollowUpRules.refusal(message: "112"), .emergency)
        XCTAssertEqual(FollowUpRules.fallbackButton(try XCTUnwrap(refused)), "Call 020 123 4567 instead")
        XCTAssertEqual(FollowUpRules.fallbackNote, "The number this call came from, not the one in the message.")
        XCTAssertEqual(FollowUpRules.callBackTitle(try XCTUnwrap(refused), caller: "Sanne Visser"), "Call Sanne Visser back?")
        XCTAssertEqual(
            FollowUpRules.callBackMessage(try XCTUnwrap(refused)), "020 123 4567 is the number this call came from. Link calls it from your home number."
        )
        // The message's own number, or a message without one, is a plain Call back.
        let own = FollowUpRules.suggestedCallBack(message: "0612345678", caller: shown)
        XCTAssertFalse(FollowUpRules.fallsBack(message: "0612345678", callBack: own))
        XCTAssertNil(FollowUpRules.refusal(message: "0612345678"))
        XCTAssertFalse(FollowUpRules.fallsBack(message: nil, callBack: FollowUpRules.suggestedCallBack(message: nil, caller: shown)))
        XCTAssertFalse(FollowUpRules.fallsBack(message: "  ", callBack: FollowUpRules.CallBack(number: shown, source: .caller)))
        XCTAssertNil(FollowUpRules.refusal(message: "  "))
        XCTAssertNil(FollowUpRules.refusal(message: nil))
        // A withheld caller: nothing to call, so no button at all.
        let withheld = FollowUpRules.suggestedCallBack(message: "0900 1234567", caller: nil)
        XCTAssertNil(withheld)
        XCTAssertFalse(FollowUpRules.fallsBack(message: "0900 1234567", callBack: withheld))
    }

    /// The question names the number and where it came from; a number left in a message is
    /// never named after the caller or a contact.
    func testTheCallBackWords() {
        let message = FollowUpRules.CallBack(number: "+31612345678", source: .message)
        let caller = FollowUpRules.CallBack(number: "+31201234567", source: .caller)
        XCTAssertEqual(FollowUpRules.callBackTitle(message, caller: "Sanne Visser"), "Call 06 1234 5678?")
        XCTAssertEqual(FollowUpRules.callBackTitle(caller, caller: "Sanne Visser"), "Call Sanne Visser back?")
        XCTAssertEqual(
            FollowUpRules.callBackMessage(message), "06 1234 5678 is the number the caller left with the assistant. Link calls it from your home number."
        )
        XCTAssertEqual(FollowUpRules.callBackMessage(caller), "020 123 4567 is the number this call came from. Link calls it from your home number.")
        XCTAssertEqual(FollowUpRules.callBackLine(message), "Call back uses 06 1234 5678, left with the assistant.")
        XCTAssertEqual(FollowUpRules.callBackLine(caller), "Call back uses 020 123 4567, the number that called.")
        XCTAssertFalse(message.description.contains("612"), "never the number in a description")
    }

    // MARK: Dates in a summary

    func testClearDatesAndTimes() {
        let found: [(String, String)] = [
            ("Afspraak op maandag 18 maart 2030 om 14:30 uur.", "2030-03-18T14:30"),
            ("Meeting on Monday, March 18th, 2030 at 2:30 pm.", "2030-03-18T14:30"),
            ("Meeting on the 18th of March 2030 at 2.30 p.m.", "2030-03-18T14:30"),
            ("Afspraak 2030-03-18 om 14:30.", "2030-03-18T14:30"),
            ("Afspraak op 18-03-2030 om 14.30 uur.", "2030-03-18T14:30"),
            ("Afspraak op 18/3/2030 om 14:30.", "2030-03-18T14:30"),
            ("Afspraak op 18 mrt. 2030 om 9:15.", "2030-03-18T09:15"),
            ("Afspraak op 18 maart 2030 om 08:00.", "2030-03-18T08:00"),
            ("Afspraak op 18 maart 2030 om 3 uur 's middags.", "2030-03-18T15:00"),
            ("Afspraak op 18 maart 2030 om 7 uur 's ochtends.", "2030-03-18T07:00"),
            ("Afspraak op 18 maart 2030 om 14 uur.", "2030-03-18T14:00"),
            ("Afspraak op 18 maart 2030 om 14u30.", "2030-03-18T14:30"),
            ("Appointment on 18 March 2030 at 12 pm.", "2030-03-18T12:00"),
            ("Appointment on 18 March 2030 at 12:15 am.", "2030-03-18T00:15"),
            ("Afspraak op 29 februari 2028 om 10:00.", "2028-02-29T10:00"),
            ("Afspraak op 18 mei 2030 om 10:00.", "2030-05-18T10:00"),
            // Words that look like doubts but aren't.
            ("Bel zo snel mogelijk terug. Afspraak op 18 maart 2030 om 14:30.", "2030-03-18T14:30"),
            ("Jan belt over de afspraak op 18 maart 2030 om 14:30.", "2030-03-18T14:30"),
            ("Bel Jan 18 maart 2030 om 14:30.", "2030-03-18T14:30"),
            ("Sanne heeft de afspraak op 18 maart 2030 om 14:30 bevestigd.", "2030-03-18T14:30"),
            ("Bel terug op 06-12345678 of +31 6 12345678 over de afspraak op 18 maart 2030 om 14:30.", "2030-03-18T14:30"),
            // The same day said twice, once without its year.
            ("Afspraak op 18 maart 2030 om 14:30. Sanne noemde 18 maart nog een keer.", "2030-03-18T14:30"),
        ]
        for (summary, local) in found {
            XCTAssertEqual(read(summary).local?.description, local, summary)
        }
    }

    /// A Dutch hour from 1 to 7 needs its part of the day (with either apostrophe); a cancelled or
    /// postponed appointment gives no date. As the shared examples read them: the local time, or
    /// none.
    func testHoursNeedThePartOfTheDayAndPostponedHasNoDate() {
        let cases: [(String, String?)] = [
            ("Afspraak op 18 maart 2030 om 3 uur.", nil),
            ("Afspraak op 18 maart 2030 om 2:30 uur.", nil),
            ("Afspraak op 18 maart 2030 om 3 uur ’s middags.", "2030-03-18T15:00"),
            ("Afspraak op 18 maart 2030 om 7 uur 's avonds.", "2030-03-18T19:00"),
            ("Uitgesteld: 18 maart 2030 om 14:30.", nil),
            ("Postponed: 18 March 2030 at 14:30.", nil),
        ]
        for (summary, local) in cases {
            XCTAssertEqual(read(summary).local?.description, local, summary)
        }
        XCTAssertEqual(read("Afspraak op 18 maart 2030 om 2:30 uur."), .doubt(.ambiguous))
        XCTAssertEqual(read("Afspraak op 18 maart 2030 om 3 uur."), .doubt(.ambiguous))
        XCTAssertEqual(read("Uitgesteld: 18 maart 2030 om 14:30."), .doubt(.cancelled))
        XCTAssertEqual(read("Postponed: 18 March 2030 at 14:30."), .doubt(.cancelled))
        let afternoon = LocalDateTime(year: 2030, month: 3, day: 18, hour: 15, minute: 0)
        XCTAssertEqual(read("Afspraak op 18 maart 2030 om 3 uur ’s middags."), .at(afternoon, end: nil))
        let evening = LocalDateTime(year: 2030, month: 3, day: 18, hour: 19, minute: 0)
        XCTAssertEqual(read("Afspraak op 18 maart 2030 om 7 uur 's avonds."), .at(evening, end: nil))
    }

    /// An hour from 1 to 12 at night: 11:00 or 23:00? Noon, or the midnight before or after the
    /// 18th? Checked, never picked. The first three are shared in ai_follow_up.json. A
    /// leading zero, 0 and 13 and later stay the 24-hour clock, am/pm and the other parts of the
    /// day still give the hour, and night in another word or elsewhere isn't the time's.
    func testAnHourAtNightIsNeverReadAsTheMorningNoonOrAMidnight() {
        for summary in [
            "Afspraak op 18 maart 2030 om 11 uur 's nachts.",
            "Afspraak op 18 maart 2030 om 12 uur ’s nachts.",
            "Appointment on 18 March 2030 at 11:00 at night.",
            "Afspraak op 18 maart 2030 om 8 uur 's nachts.",
            "Afspraak op 18 maart 2030 om 10:30 s nachts.",
            "Afspraak op 18 maart 2030 om 11 uur nachts.",
            "Afspraak op 18 maart 2030 om 11 uur in de nacht.",
            "Afspraak op 18 maart 2030 om 12:00 's nachts.",
            "Appointment on 18 March 2030 at 12:15 at night.",
            "Appointment on 18 March 2030 at 11:00 in the night.",
            "Afspraak op 18 maart 2030 om 3 uur 's nachts.",
            // A range that ends at night is unsure too.
            "Afspraak op 18 maart 2030 van 10 uur tot 11 uur 's nachts.",
        ] {
            XCTAssertEqual(read(summary), .doubt(.ambiguous), summary)
        }
        let sure: [(String, String)] = [
            ("Afspraak op 18 maart 2030 om 03:00 's nachts.", "2030-03-18T03:00"),
            ("Afspraak op 18 maart 2030 om 00:30 's nachts.", "2030-03-18T00:30"),
            ("Afspraak op 18 maart 2030 om 23 uur 's nachts.", "2030-03-18T23:00"),
            ("Appointment on 18 March 2030 at 23:00 at night.", "2030-03-18T23:00"),
            ("Appointment on 18 March 2030 at 11 pm.", "2030-03-18T23:00"),
            ("Afspraak op 18 maart 2030 om 11 uur 's avonds.", "2030-03-18T23:00"),
            ("Afspraak op 18 maart 2030 om 11 uur 's ochtends.", "2030-03-18T11:00"),
            ("Afspraak op 18 maart 2030 om 12 uur 's middags.", "2030-03-18T12:00"),
            ("Appointment on 18 March 2030 at 11:00 in the morning.", "2030-03-18T11:00"),
            ("Afspraak op 18 maart 2030 om 11:00.", "2030-03-18T11:00"),
            ("Afspraak op 18 maart 2030 om 11:00 in de nachtclub.", "2030-03-18T11:00"),
            ("Afspraak op 18 maart 2030 om 11:00 na haar nachtdienst.", "2030-03-18T11:00"),
            ("Afspraak op 18 maart 2030 om 11:00. Sanne werkt 's nachts.", "2030-03-18T11:00"),
            ("Appointment on 18 March 2030 at 11:00, after a night shift.", "2030-03-18T11:00"),
        ]
        for (summary, local) in sure {
            XCTAssertEqual(read(summary).local?.description, local, summary)
        }
    }

    /// Said before the hour, the night is still 11:00 or 23:00, and 12 in the evening (before or
    /// after the hour) is noon or midnight: checked, never picked. The evening, afternoon or
    /// morning just before the hour gives it, as after it does. The first three, with the two
    /// read as 20:00, are shared in ai_follow_up.json.
    func testTheNightOrEveningBeforeAnHourIsNeverDropped() {
        for summary in [
            "Afspraak op 18 maart 2030 ’s nachts om 11 uur.",
            "Afspraak op 18 maart 2030 om 12 uur 's avonds.",
            "Appointment on 18 March 2030 at 12:30 in the evening.",
            "Afspraak op 18 maart 2030 's avonds om 12 uur.",
            "Appointment on 18 March 2030 in the evening at 12:30.",
            "Afspraak op 18 maart 2030 's nachts om 12 uur.",
            "Afspraak op 18 maart 2030 in de nacht om 10:30.",
            "Appointment on 18 March 2030 at night at 11:00.",
        ] {
            XCTAssertEqual(read(summary), .doubt(.ambiguous), summary)
        }
        let sure: [(String, String)] = [
            ("Afspraak op 18 maart 2030 's avonds om 8 uur.", "2030-03-18T20:00"),
            ("Appointment on 18 March 2030 in the evening at 8:00.", "2030-03-18T20:00"),
            ("Afspraak op 18 maart 2030 ’s middags om 3 uur.", "2030-03-18T15:00"),
            ("Afspraak op 18 maart 2030 's ochtends om 7 uur.", "2030-03-18T07:00"),
            ("Appointment on 18 March 2030 in the evening at 8 pm.", "2030-03-18T20:00"),
            // Noon and midnight as said.
            ("Afspraak op 18 maart 2030 's middags om 12 uur.", "2030-03-18T12:00"),
            ("Afspraak op 18 maart 2030 om 12 uur 's middags.", "2030-03-18T12:00"),
            ("Appointment on 18 March 2030 at 12 pm.", "2030-03-18T12:00"),
            ("Appointment on 18 March 2030 at 12 am.", "2030-03-18T00:00"),
            // The 24-hour clock stays as written.
            ("Afspraak op 18 maart 2030 's avonds om 20:00.", "2030-03-18T20:00"),
            ("Afspraak op 18 maart 2030 's nachts om 03:00.", "2030-03-18T03:00"),
            ("Afspraak op 18 maart 2030 's nachts om 23 uur.", "2030-03-18T23:00"),
            // The evening in another sentence isn't the time's.
            ("Sanne werkt 's avonds. Afspraak op 18 maart 2030 om 08:00.", "2030-03-18T08:00"),
        ]
        for (summary, local) in sure {
            XCTAssertEqual(read(summary).local?.description, local, summary)
        }
    }

    func testARangeGivesTheEnd() {
        let end = LocalDateTime(year: 2030, month: 3, day: 18, hour: 15, minute: 30)
        let start = LocalDateTime(year: 2030, month: 3, day: 18, hour: 14, minute: 0)
        for summary in [
            "Afspraak op 18 maart 2030 van 14:00 tot 15:30.", "Appointment on 18 March 2030, 14:00–15:30.", "Afspraak op 18 maart 2030 om 14:00-15:30.",
            "Afspraak op 18 maart 2030 tussen 14:00 en 15:30.", "Meeting on 18 March 2030 from 2:00 pm to 3:30 pm.",
        ] {
            XCTAssertEqual(read(summary), .at(start, end: end), summary)
        }
        // An end before the start needs confirmation, even when the start looks clear.
        XCTAssertEqual(read("Afspraak op 18 maart 2030 van 14:00 tot 13:00."), .doubt(.conflicting))
    }

    func testDoubtsAreNeverGuessed() {
        let doubts: [(String, DateDoubt)] = [
            ("Misschien op 18 maart 2030 om 14:30.", .tentative),
            ("Afspraak op 18 maart 2030 om 14:30, onder voorbehoud.", .tentative),
            ("Afspraak op 18 maart 2030 om 14:30, maar dat is nog niet zeker.", .tentative),
            ("Afspraak op 18 maart 2030 om 14:30, moet nog bevestigd worden.", .tentative),
            ("Appointment on 18 March 2030 at 14:30, to be confirmed.", .tentative),
            ("She may come on 18 March 2030 at 14:30.", .tentative),
            ("Afspraak rond 14:30 op 18 maart 2030.", .tentative),
            ("Kan het op 18 maart 2030 om 14:30?", .tentative),
            ("De afspraak van 18 maart 2030 om 14:30 gaat niet door.", .cancelled),
            ("Sanne zegt de afspraak van 18 maart 2030 om 14:30 af.", .cancelled),
            ("The meeting on 18 March 2030 at 14:30 was called off.", .cancelled),
            ("Uitgesteld: 18 maart 2030 om 14:30.", .cancelled),
            ("Postponed: 18 March 2030 at 14:30.", .cancelled),
            ("Afspraak op 18 of 19 maart 2030 om 14:30.", .conflicting),
            ("Afspraak op 18 maart 2030 om 14:30 of 15:00.", .conflicting),
            ("Afspraak op dinsdag 18 maart 2030 om 14:30.", .conflicting),
            ("Verzet van 18 maart 2030 naar 20 maart 2030 om 14:30.", .conflicting),
            ("Afspraak op 31 februari 2030 om 10:00.", .invalid),
            ("Afspraak op 29 februari 2030 om 10:00.", .invalid),
            ("Afspraak op 18 maart 2030 om 25:00.", .invalid),
            ("Afspraak op 18 maart 2030 om 14:75.", .invalid),
            ("Appointment on 18 March 2030 at 13 pm.", .invalid),
            ("Afspraak op 31-13-2030 om 10:00.", .invalid),
            // Amsterdam's clocks skip 02:00–03:00 on 31 March 2030.
            ("Afspraak op 31 maart 2030 om 02:30.", .invalid),
            ("Afspraak op 03-04-2030 om 10:00.", .ambiguous),
            ("Appointment on 18 March 2030 at 3:00.", .ambiguous),
            ("Afspraak op 18 maart 2030 om 3 uur.", .ambiguous),
            ("Afspraak op 18 maart om 14:30.", .noYear),
            ("Meeting on March 18 at 14:30.", .noYear),
            ("Afspraak op 1 december 2026 om 10:00.", .past),
            ("Afspraak op 10 december 2026 om 21:00.", .past),
            ("Afspraak op 1 december 2026.", .past),
            ("Afspraak op 18 maart 2030.", .noTime),
            ("Afspraak: zondag om 18:00 uur bij Sanne.", .relative),
            ("Call back tomorrow at 10:00.", .relative),
            ("Morgenochtend om 09:30 terugbellen.", .relative),
            ("Volgende week om 10:00 langskomen.", .relative),
            ("Bel om 14:30 terug.", .noDate),
        ]
        for (summary, doubt) in doubts {
            XCTAssertEqual(read(summary), .doubt(doubt), summary)
        }
    }

    /// Clock changes, another day beside the date and negations leave no firm date. The first
    /// five are the examples both phones share.
    func testClockChangesOtherDaysAndNegations() {
        let doubts: [(String, DateDoubt)] = [
            // Amsterdam's clocks skip 02:00–03:00 on 31 March 2030 and pass it twice on 27 October 2030.
            ("Afspraak op 31 maart 2030 om 02:30.", .invalid),
            ("Afspraak op 27 oktober 2030 om 02:30.", .repeated),
            ("Afspraak op 18 maart 2030 om 14:30 of morgen.", .conflicting),
            ("Geen afspraak op 18 maart 2030 om 14:30.", .negated),
            ("No appointment on 18 March 2030 at 14:30.", .negated),
            // A range's end the clocks skip or pass twice, and a start that happens twice.
            ("Afspraak op 31 maart 2030 van 01:30 tot 02:30.", .invalid),
            ("Afspraak op 27 oktober 2030 van 01:30 tot 02:30.", .repeated),
            ("Afspraak op 27 oktober 2030 van 02:00 tot 03:30.", .repeated),
            ("Appointment on 27 October 2030 at 2:30 am.", .repeated),
            // Another day beside the date.
            ("Afspraak op 18 maart 2030 om 14:30 of dinsdag.", .conflicting),
            ("Appointment on 18 March 2030 at 14:30 or tomorrow.", .conflicting),
            ("Afspraak op 18 maart 2030 om 14:30, anders volgende week.", .conflicting),
            ("Sanne belde vandaag: afspraak op 18 maart 2030 om 14:30.", .conflicting),
            ("Sanne belde zaterdag over de afspraak op 18 maart 2030 om 14:30.", .conflicting),
            // Said not to be.
            ("De afspraak is niet op 18 maart 2030 om 14:30.", .negated),
            ("The appointment isn't on 18 March 2030 at 14:30.", .negated),
            ("There is not a meeting on 18 March 2030 at 14:30.", .negated),
            ("Er is geen nieuwe afspraak op 18 maart 2030 om 14:30.", .negated),
            ("Sanne komt zonder afspraak op 18 maart 2030 om 14:30.", .negated),
        ]
        for (summary, doubt) in doubts {
            XCTAssertEqual(read(summary), .doubt(doubt), summary)
            XCTAssertNil(read(summary).local, summary)
        }

        // A weekday written with its date is part of it, and a time that happens once on those
        // nights is still read.
        let found: [(String, String)] = [
            ("Afspraak op maandag 18 maart 2030 om 14:30.", "2030-03-18T14:30"),
            ("Afspraak op maandag, 18 maart 2030 om 14:30.", "2030-03-18T14:30"),
            ("Meeting on Monday, March 18th, 2030 at 2:30 pm.", "2030-03-18T14:30"),
            ("Meeting on Monday the 18th of March 2030 at 14:30.", "2030-03-18T14:30"),
            ("Afspraak op zondag 27 oktober 2030 om 01:30.", "2030-10-27T01:30"),
            ("Afspraak op 27 oktober 2030 om 03:30.", "2030-10-27T03:30"),
            ("Afspraak op 31 maart 2030 om 03:30.", "2030-03-31T03:30"),
            ("Afspraak op 18 maart 2030 om 14:30. Geen probleem, zegt Sanne.", "2030-03-18T14:30"),
        ]
        for (summary, local) in found {
            XCTAssertEqual(read(summary).local?.description, local, summary)
        }
        XCTAssertEqual(
            read("Afspraak op 27 oktober 2030 van 01:00 tot 01:45."),
            .at(LocalDateTime(year: 2030, month: 10, day: 27, hour: 1, minute: 0), end: LocalDateTime(year: 2030, month: 10, day: 27, hour: 1, minute: 45))
        )
    }

    /// The moments a date and time has: none when the clocks skip it, two when they pass it twice,
    /// and never one picked of two.
    func testClockChangeMoments() {
        let z = Self.amsterdam
        let skipped = LocalDateTime(year: 2030, month: 3, day: 31, hour: 2, minute: 30)
        XCTAssertEqual(skipped.moments(in: z), [])
        XCTAssertNil(skipped.date(in: z))
        let twice = LocalDateTime(year: 2030, month: 10, day: 27, hour: 2, minute: 30)
        XCTAssertEqual(twice.moments(in: z), [date("2030-10-27T00:30:00Z"), date("2030-10-27T01:30:00Z")])
        XCTAssertNil(twice.date(in: z), "never the first of two")
        XCTAssertEqual(LocalDateTime(year: 2030, month: 10, day: 27, hour: 2, minute: 0).moments(in: z).count, 2)
        XCTAssertEqual(LocalDateTime(year: 2030, month: 10, day: 27, hour: 3, minute: 0).moments(in: z), [date("2030-10-27T02:00:00Z")])
        XCTAssertEqual(LocalDateTime(year: 2030, month: 3, day: 31, hour: 3, minute: 0).date(in: z), date("2030-03-31T01:00:00Z"))
        XCTAssertEqual(LocalDateTime(year: 2030, month: 2, day: 31, hour: 10, minute: 0).moments(in: z), [], "no such day")
        // Each zone's own night: New York goes back on 3 November 2030.
        let newYork = TimeZone(identifier: "America/New_York")!
        XCTAssertEqual(LocalDateTime(year: 2030, month: 11, day: 3, hour: 1, minute: 30).moments(in: newYork).count, 2)
        XCTAssertEqual(twice.moments(in: newYork).count, 1)
        XCTAssertEqual(LocalDateTime(date("2030-10-27T01:30:00Z"), in: z), twice)
    }

    /// A start or end the sheet shows at a time that happens twice is refused on Add, never saved
    /// as one of the two moments.
    func testATimeThatHappensTwiceIsRefused() {
        let z = Self.amsterdam
        let draft = FollowUpRules.draft(.event, caller: "Sanne", summary: "Afspraak op 27 oktober 2030 om 02:30.", when: nil, now: Self.now, zone: z)
        XCTAssertEqual(draft.suggestion, .doubt(.repeated))
        XCTAssertEqual(draft.start, date("2026-12-11T08:00:00Z"), "tomorrow at 09:00, not 02:30")
        XCTAssertNil(FollowUpRules.check(draft, zone: z))

        for first in [date("2030-10-27T00:30:00Z"), date("2030-10-27T01:30:00Z")] {
            var event = draft
            event.start = first
            event.end = date("2030-10-27T03:00:00Z")
            XCTAssertEqual(FollowUpRules.check(event, zone: z), "That time happens twice on this day: the clocks go back. Pick another time.")
            var reminder = event
            reminder.kind = .reminder
            XCTAssertEqual(FollowUpRules.check(reminder, zone: z), FollowUpRules.repeatedStart)
        }
        var end = draft
        end.start = date("2030-10-26T23:00:00Z")
        end.end = date("2030-10-27T00:30:00Z")
        XCTAssertEqual(FollowUpRules.check(end, zone: z), "The end happens twice on this day: the clocks go back. Pick another end.")
        end.kind = .reminder
        XCTAssertNil(FollowUpRules.check(end, zone: z), "a reminder has no end")
        var once = draft
        once.start = date("2030-10-27T02:30:00Z")
        once.end = date("2030-10-27T03:00:00Z")
        XCTAssertNil(FollowUpRules.check(once, zone: z), "03:30 happens once")
        XCTAssertTrue(FollowUpRules.happensTwice(date("2030-10-27T01:59:00Z"), zone: z))
        XCTAssertFalse(FollowUpRules.happensTwice(date("2030-10-27T02:00:00Z"), zone: z))
        XCTAssertEqual(FollowUpRules.doubtLine(.repeated), "The time in the summary happens twice that night, when the clocks go back.")
        XCTAssertEqual(FollowUpRules.doubtLine(.negated), "The summary says there's no appointment.")
    }

    func testNothingAboutWhen() {
        for summary in [
            "", "Bel terug over de afspraak.", "Sanne belde zaterdag over het etentje.", "De offerte kost € 14,50 per maand.",
            "Bel terug op 06-12345678.", "In maart 2030 wil Jan verbouwen.", "Hij belde 3 keer.",
        ] {
            XCTAssertEqual(read(summary), .none, summary.debugDescription)
        }
    }

    /// The time is the phone's own: the same words are a different moment in another zone.
    func testTheTimeIsThePhones() throws {
        let summary = "Afspraak op 18 maart 2030 om 14:30."
        let local = try XCTUnwrap(read(summary).local)
        XCTAssertEqual(local.date(in: Self.amsterdam), date("2030-03-18T13:30:00Z"))
        let newYork = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        XCTAssertEqual(read(summary, zone: newYork).local?.date(in: newYork), date("2030-03-18T18:30:00Z"))
        // Just before it, still to come; just after, past.
        XCTAssertEqual(read(summary, now: date("2030-03-18T13:29:00Z")).local, local)
        XCTAssertEqual(read(summary, now: date("2030-03-18T13:30:00Z")), .doubt(.past))
    }

    // MARK: Drafts

    func testDraftsLeaveTheSummaryOutUntilItIsAdded() {
        let summary = "Sanne belde om het etentje van zaterdag te verzetten naar zondag.\n\nAfspraak: zondag om 18:00 uur bij Sanne."
        let r = FollowUpRules.draft(.reminder, caller: "Sanne Visser", summary: summary, when: "Today, 19:47", now: Self.now, zone: Self.amsterdam)
        XCTAssertEqual(r.title, "Follow up with Sanne Visser")
        XCTAssertEqual(r.notes, "Call with Sanne Visser, Today, 19:47 (Link)")
        XCTAssertEqual(r.summary, summary)
        XCTAssertFalse(r.includeSummary, "off for every new draft")
        XCTAssertEqual(r.savedNotes, "Call with Sanne Visser, Today, 19:47 (Link)", "nothing of the summary unless added")
        XCTAssertEqual(r.start, date("2026-12-11T08:00:00Z"), "09:00 the next day in Amsterdam")
        XCTAssertEqual(r.suggestion, .doubt(.relative), "“zondag” is the call's Sunday, not a date")
        XCTAssertNil(FollowUpRules.check(r))

        var added = r
        added.includeSummary = true
        XCTAssertEqual(added.savedNotes, "\(summary)\n\nCall with Sanne Visser, Today, 19:47 (Link)")
        added.notes = "  "
        XCTAssertEqual(added.savedNotes, summary)
        var empty = FollowUpRules.draft(.reminder, caller: "Sanne", summary: "  ", when: nil, now: Self.now, zone: Self.amsterdam)
        empty.includeSummary = true
        XCTAssertEqual(empty.savedNotes, "Call with Sanne (Link)")
        XCTAssertEqual(empty.suggestion, .none)

        // An event takes the summary's date and time, and its end; the title still isn't the summary.
        let clear = "Sanne en Alex spreken af op zondag 13 december 2026 van 18:00 tot 20:00 uur bij Sanne."
        let e = FollowUpRules.draft(.event, caller: "Sanne Visser", summary: clear, when: nil, now: Self.now, zone: Self.amsterdam)
        XCTAssertEqual(e.title, "Follow up with Sanne Visser")
        XCTAssertEqual(e.suggestion, .fromSummary)
        XCTAssertEqual(e.start, date("2026-12-13T17:00:00Z"))
        XCTAssertEqual(e.end, date("2026-12-13T19:00:00Z"))
        XCTAssertEqual(e.notes, "Call with Sanne Visser (Link)")
        let plain = FollowUpRules.draft(.event, caller: "Sanne", summary: "Afspraak op 18 maart 2030 om 14:30.", when: nil, now: Self.now, zone: Self.amsterdam)
        XCTAssertEqual(plain.end, plain.start.addingTimeInterval(30 * 60))

        // A doubt never moves the start.
        let cancelled = FollowUpRules.draft(.event, caller: "Sanne", summary: "Afspraak op 18 maart 2030 om 14:30 geannuleerd.", when: nil, now: Self.now, zone: Self.amsterdam)
        XCTAssertEqual(cancelled.suggestion, .doubt(.cancelled))
        XCTAssertEqual(cancelled.start, date("2026-12-11T08:00:00Z"))

        XCTAssertFalse(added.redacted.contains("Sanne"), "the summary stays out of logs")
        XCTAssertEqual(added.redacted, "reminder(title=27 notes=2 summary=added)")

        var bad = e
        bad.title = "  "
        XCTAssertEqual(FollowUpRules.check(bad), "Add a title.")
        bad = e
        bad.end = bad.start
        XCTAssertEqual(FollowUpRules.check(bad), "The end has to be after the start.")
        bad.kind = .reminder
        XCTAssertNil(FollowUpRules.check(bad), "a reminder has no end")
        XCTAssertEqual(FollowUpRules.clip(String(repeating: "a", count: 80)).count, 80)
        XCTAssertEqual(FollowUpRules.clip(String(repeating: "a", count: 81)), String(repeating: "a", count: 79) + "…")
        XCTAssertEqual(FollowUpRules.draft(.reminder, caller: String(repeating: "a", count: 90), summary: "", when: nil, now: Self.now, zone: Self.amsterdam).title.count, 80)
    }

    func testTheSheetsWords() {
        XCTAssertEqual(
            FollowUpRules.whereLine(.reminder, includeSummary: false),
            "Saved in Reminders on this iPhone and in every account your reminders sync with, such as iCloud. "
                + "The summary stays out unless you add it. Link's server doesn't get it."
        )
        XCTAssertTrue(FollowUpRules.whereLine(.event, includeSummary: true).contains("such as iCloud, Google or Exchange. The summary goes with it."))
        XCTAssertEqual(FollowUpRules.suggestionLine(.fromSummary), "Date and time from the summary. Check them before you add it.")
        XCTAssertEqual(
            FollowUpRules.suggestionLine(.doubt(.cancelled)),
            "The summary says it was cancelled or put off. It's set to tomorrow at 09:00 until you change it."
        )
        for d in DateDoubt.allCases { XCTAssertTrue(FollowUpRules.doubtLine(d).hasSuffix("."), d.rawValue) }
    }
}
