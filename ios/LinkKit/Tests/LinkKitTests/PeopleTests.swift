import Foundation
import XCTest
@testable import LinkKit

// The contract's vector files for the apps' own rules: the Go tests, Android and these run
// the same JSON.

final class FavouritesVectorTests: XCTestCase {
    struct File: Decodable {
        var description: String
        var cases: [Case]
    }

    struct Case: Decodable {
        var about: String
        var `in`: [String]
        var want: [String]?
        var error: Failure?
    }

    struct Failure: Decodable {
        var status: Int
        var code: String
        var field: String
    }

    func testValidatesLikeTheServer() throws {
        let file = try JSONDecoder().decode(File.self, from: try Repo.data("server/callsvc/contract/testdata/favourites_rules.json"))
        XCTAssertGreaterThanOrEqual(file.cases.count, 30, "expected the shared vectors")
        for c in file.cases {
            let got = FavouritesRules.validate(c.in)
            if let want = c.want {
                XCTAssertEqual(try? got.get(), want, c.about)
                // A stored list is its own normal form.
                XCTAssertNil(FavouritesRules.check(want), c.about)
            } else if let e = c.error {
                XCTAssertEqual(e.status, 422, c.about)
                guard case .failure(let failure) = got else {
                    XCTFail("\(c.about): accepted \(got)")
                    continue
                }
                XCTAssertEqual(failure, FavouritesError(code: e.code, field: e.field), c.about)
            } else {
                XCTFail("\(c.about): neither want nor error")
            }
        }
    }

    /// The server's 422 read as this phone says it.
    func testRefusalsInWords() {
        XCTAssertEqual(FavouritesError(code: "invalid_field", field: "favourites").refusal, .full)
        XCTAssertEqual(FavouritesError(code: "invalid_field", field: "favourites[3].number").refusal, .duplicate)
        XCTAssertEqual(FavouritesError(code: "number_premium_blocked", field: "favourites[0].number").refusal, .number(.premium))
        XCTAssertEqual(FavouriteRefusal.full.message, "Favourites are full: 24 numbers at most.")
        XCTAssertEqual(FavouriteRefusal.number(.emergency).message, "Emergency numbers can't be called from Link.")
    }
}

final class ContactSearchVectorTests: XCTestCase {
    struct File: Decodable {
        var description: String
        var name: [NameCase]
        var number: [NumberCase]
    }

    struct NameCase: Decodable {
        var query: String
        var name: String
        var match: Bool
    }

    struct NumberCase: Decodable {
        var query: String
        var number: String
        var match: Bool
    }

    func file() throws -> File {
        try JSONDecoder().decode(File.self, from: try Repo.data("server/callsvc/contract/testdata/contact_search.json"))
    }

    func testNamesMatchLikeTheContract() throws {
        let vectors = try file().name
        XCTAssertGreaterThanOrEqual(vectors.count, 40, "expected the shared vectors")
        for v in vectors {
            XCTAssertEqual(ContactSearch.searchName(v.query, v.name), v.match, "\(v.query.debugDescription) in \(v.name.debugDescription)")
        }
    }

    func testNumbersMatchLikeTheContract() throws {
        let vectors = try file().number
        XCTAssertGreaterThanOrEqual(vectors.count, 30, "expected the shared vectors")
        for v in vectors {
            XCTAssertEqual(ContactSearch.searchNumber(v.query, v.number), v.match, "\(v.query.debugDescription) in \(v.number.debugDescription)")
        }
    }

    /// Beyond the shared vectors: decomposed input folds like composed input, and case
    /// folding is the simple one (İ and ı are i).
    func testFoldingDetails() {
        XCTAssertTrue(ContactSearch.searchName("amel", "Ame\u{301}lie"))
        XCTAssertTrue(ContactSearch.searchName("ame\u{301}", "Amélie"))
        XCTAssertTrue(ContactSearch.searchName("istanbul", "İstanbul Kebab"))
        XCTAssertTrue(ContactSearch.searchName("kim", "  Kim\t\tde  Vries "))
        XCTAssertTrue(ContactSearch.searchName("kim de v", "Kim   de\nVries"))
        XCTAssertFalse(ContactSearch.searchName("   ", "Anna"))
        XCTAssertEqual(SearchFold.fold("  Søren   STRAẞE  "), "soren strasse", "ẞ folds to ß, then to ss")
        XCTAssertEqual(SearchFold.fold("Œuvre Ĳs"), "oeuvre ijs")
    }

    func testMatchesShowInBold() throws {
        let name = "Anna de Vries"
        XCTAssertEqual(ContactSearch.highlight("de v", in: name, isNumber: false).map { String(name[$0]) }, "de V")
        let accent = "Ånne Bakker"
        XCTAssertEqual(ContactSearch.highlight("an", in: accent, isNumber: false).map { String(accent[$0]) }, "Ån")
        let number = "06 1234 5678"
        XCTAssertEqual(ContactSearch.highlight("0612", in: number, isNumber: true).map { String(number[$0]) }, "06 12")
        XCTAssertEqual(ContactSearch.highlight("31612", in: number, isNumber: true).map { String(number[$0]) }, "06 12")
        XCTAssertEqual(ContactSearch.highlight("345", in: number, isNumber: true).map { String(number[$0]) }, "34 5")
        XCTAssertNil(ContactSearch.highlight("9", in: number, isNumber: true))
    }
}

final class RecentsFoldingVectorTests: XCTestCase {
    struct File: Decodable {
        var description: String
        var timeZone: String
        var cases: [Case]

        // LinkJSON spells every key out (it no longer converts snake_case).
        enum CodingKeys: String, CodingKey { case description, timeZone = "time_zone", cases }
    }

    struct Case: Decodable {
        var about: String
        var entries: [HistoryEntry]
        var groups: [[String]]
    }

    func testFoldsLikeTheContract() throws {
        let file = try LinkJSON.decode(File.self, from: try Repo.data("server/callsvc/contract/testdata/recents_folding.json"))
        let zone = try XCTUnwrap(TimeZone(identifier: file.timeZone))
        XCTAssertGreaterThanOrEqual(file.cases.count, 20, "expected the shared vectors")
        for c in file.cases {
            let groups = RecentsRules.foldHistory(c.entries, timeZone: zone).map { $0.map(\.callId) }
            XCTAssertEqual(groups, c.groups, c.about)
        }
    }
}

// MARK: - Rules around the vectors

final class PeopleRulesTests: XCTestCase {
    let zone = TimeZone(identifier: "Europe/Amsterdam")!
    let me = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
    var cal: RecentsCalendar { RecentsCalendar(timeZone: zone, today: date("2026-12-10T20:30:00Z")) }

    let book = ContactNames([
        ContactCard(id: "a", name: "Anna de Vries", givenName: "Anna", phones: [ContactPhone("06 12 34 56 78", label: "Mobile"), ContactPhone("020 123 4567", label: "Work")]),
        ContactCard(id: "b", name: "Bram Jansen", givenName: "Bram", phones: [ContactPhone("+31 6 12884410", label: "Mobile")]),
        ContactCard(id: "h", name: "Huisarts De Linde", phones: [ContactPhone("+31 (0)10 123 4567")]),
        ContactCard(id: "z", name: "Zoë Smit", givenName: "Zoë", phones: [ContactPhone("*21#", label: "Code")]),
        ContactCard(id: "e", name: "Élise Bakker", givenName: "Élise", phones: [ContactPhone("0612999999")]),
        ContactCard(id: "x", name: "123 Taxi", phones: [ContactPhone("0201112222")]),
        ContactCard(id: "n", name: "No Number", phones: []),
    ])

    func entry(_ id: String, _ outcome: String = "missed", direction: String = "inbound", number: String? = "+31612345678",
               device: String? = nil, start: String, answered: String? = nil, end: String? = nil, by: HandledBy? = nil) -> HistoryEntry {
        HistoryEntry(
            callId: id, direction: direction, outcome: outcome, endReason: outcome == "missed" ? "caller_cancelled" : "completed", device: device,
            handledBy: by, remote: RemoteParty(number: number, presentation: number == nil ? "restricted" : "allowed"),
            startedAt: start, answeredAt: answered, endedAt: end ?? start
        )
    }

    func text(_ id: String, _ direction: String = "inbound", peer: String = "+31612345678", body: String = "Hi", at: String) -> SMSMessage {
        SMSMessage(messageId: id, direction: direction, status: direction == "inbound" ? "received" : "sent", peer: peer, body: body,
                   sentBy: direction == "outbound" ? HandledBy(deviceId: me, name: "iPhone") : nil, createdAt: at, updatedAt: at)
    }

    func testThePeopleListIsSortedAToZWithSections() {
        XCTAssertEqual(book.people.map(\.name), ["Anna de Vries", "Bram Jansen", "Élise Bakker", "Huisarts De Linde", "Zoë Smit", "123 Taxi"])
        XCTAssertEqual(book.people.map(\.section), ["A", "B", "E", "H", "Z", "#"])
        XCTAssertEqual(book.person(for: "+31201234567")?.id, "a")
        XCTAssertEqual(book.person(for: "0101234567")?.name, "Huisarts De Linde")
        XCTAssertNil(book.person(for: "0699999999"))
        XCTAssertEqual(book.person(id: "b")?.shortName, "Bram")
        XCTAssertEqual(book.person(id: "h")?.shortName, "Huisarts De Linde")
        XCTAssertNil(book.person(id: "n"), "a contact without a number isn't listed")
        XCTAssertNotEqual(book, ContactNames(book.people.dropLast().map { ContactCard(id: $0.id, name: $0.name, phones: $0.phones) }))
    }

    func testAvatars() {
        XCTAssertEqual(Avatar.initials("Anna de Vries"), "AV")
        XCTAssertEqual(Avatar.initials("Mam"), "M")
        XCTAssertEqual(Avatar.initials("Bakkerij Anker"), "BA")
        XCTAssertEqual(Avatar.initials("élise   bakker "), "ÉB")
        XCTAssertEqual(Avatar.initials("(Work) Kim"), "WK")
        XCTAssertEqual(Avatar.initials(""), "")
        for name in ["Anna de Vries", "Mam", "Bram Jansen", "Sanne Visser", "Huisarts"] {
            XCTAssertTrue((0..<5).contains(Avatar.tint(name)))
            XCTAssertEqual(Avatar.tint(name), Avatar.tint(" \(name) "), "the same tint everywhere")
        }
        // The sum of the scalars, modulo 5: "AB" is 65 + 66 = 131.
        XCTAssertEqual(Avatar.tint("AB"), 1)
    }

    func testFavouriteTilesNameTheNumber() {
        let tiles = FavouritesRules.tiles(["+31612345678", "+31612884410", "+31201234567", "+31699999999", "1233"], names: book)
        XCTAssertEqual(tiles.map(\.label), ["Anna · Mobile", "Bram", "Anna · Work", "06 9999 9999", "Voicemail"])
        XCTAssertEqual(tiles[0].name, "Anna de Vries")
        XCTAssertEqual(tiles[0].contactId, "a")
        XCTAssertNil(tiles[3].contactId)
        XCTAssertEqual(FavouritesRules.tiles(["+31101234567"], names: book).first?.label, "Huisarts De Linde", "no first name: the whole name")
        XCTAssertEqual(FavouritesRules.tiles(["+31612345678"], names: .none).first?.label, "06 1234 5678", "without contacts: numbers")
    }

    func testChangesAndTheirReapplying() throws {
        let list = ["+31612345678", "+31201234567"]
        XCTAssertEqual(try FavouritesRules.apply(.add("06 1288 4410"), to: list).get(), list + ["+31612884410"])
        XCTAssertEqual(try FavouritesRules.apply(.add("+31 (0)6 12884410"), to: list).get(), list + ["+31612884410"], "a contact's number in its dialable form")
        XCTAssertEqual(try FavouritesRules.apply(.add("0612345678"), to: list).get(), list, "already there: nothing to do")
        XCTAssertEqual(FavouritesRules.apply(.add("0900 1234567"), to: list), .failure(.number(.premium)))
        XCTAssertEqual(FavouritesRules.apply(.add("Odido"), to: list), .failure(.number(.invalid)))
        let full = (0..<24).map { String(format: "+316123456%02d", $0) }
        XCTAssertEqual(FavouritesRules.apply(.add("0201234567"), to: full), .failure(.full))
        XCTAssertEqual(try FavouritesRules.apply(.remove("+31201234567"), to: list).get(), ["+31612345678"])
        XCTAssertEqual(try FavouritesRules.apply(.remove("020 123 4567"), to: list).get(), ["+31612345678"])
        XCTAssertEqual(try FavouritesRules.apply(.remove("+31699999999"), to: list).get(), list, "gone already")
        XCTAssertEqual(try FavouritesRules.apply(.move("+31201234567", to: 0), to: list).get(), list.reversed())
        XCTAssertEqual(try FavouritesRules.apply(.move("+31201234567", to: 9), to: ["+31201234567", "+31612345678", "1233"]).get(), ["+31612345678", "1233", "+31201234567"])
        XCTAssertEqual(try FavouritesRules.apply(.move("+31699999999", to: 0), to: list).get(), list, "moved away meanwhile")
        // SwiftUI's onMove: the second row dragged above the first, the first below the last.
        XCTAssertEqual(FavouritesRules.move(list, fromOffsets: [1], toOffset: 0), .move("+31201234567", to: 0))
        XCTAssertEqual(FavouritesRules.move(["a", "b", "c"], fromOffsets: [0], toOffset: 3), .move("a", to: 2))
        XCTAssertNil(FavouritesRules.move(list, fromOffsets: [0], toOffset: 1), "dropped where it was")
        XCTAssertTrue(FavouritesRules.canStar("06 1234 5678"))
        XCTAssertTrue(FavouritesRules.canStar("1233"))
        XCTAssertFalse(FavouritesRules.canStar("112"))
        XCTAssertFalse(FavouritesRules.canStar("+49 30 123456"))
    }

    func testSearchOrderAndRows() {
        let recent = [
            RecentNumber(number: "+31687654321", at: date("2026-12-10T20:00:00Z")),
            RecentNumber(number: "+31612345678", at: date("2026-12-10T19:00:00Z")),
            RecentNumber(number: "+31612000000", at: date("2026-12-09T19:00:00Z")),
        ]
        let favourites = ["+31612884410"]
        // Contacts' search: favourites, contacts A–Z (one row each), then other numbers, newest first.
        let byDigits = ContactSearch.search("0612", favourites: favourites, names: book, recent: recent)
        XCTAssertEqual(byDigits.map(\.kind), [.favourite, .contact, .contact, .number])
        XCTAssertEqual(byDigits.map(\.title), ["Bram Jansen", "Anna de Vries", "Élise Bakker", "06 1200 0000"])
        XCTAssertEqual(byDigits[1].subtitle, "06 1234 5678 · Mobile")
        let byName = ContactSearch.search("an", favourites: favourites, names: book, recent: recent)
        XCTAssertEqual(byName.map(\.title), ["Anna de Vries"])
        XCTAssertEqual(byName.first?.number, "06 12 34 56 78", "a name match shows the first number")
        XCTAssertEqual(ContactSearch.search("bram", favourites: favourites, names: book, recent: recent).map(\.kind), [.favourite])
        XCTAssertEqual(ContactSearch.search("", favourites: favourites, names: book, recent: recent), [])
        // The keypad: digits only, a row per number.
        let keypad = ContactSearch.search("020", favourites: [], names: book, recent: recent, byName: false, perNumber: true)
        XCTAssertEqual(keypad.map(\.title), ["Anna de Vries", "123 Taxi"])
        XCTAssertEqual(keypad.first?.label, "Work")
        XCTAssertEqual(ContactSearch.search("123", favourites: [], names: book, recent: [], byName: false, perNumber: true).map(\.title),
                       ["Anna de Vries", "Anna de Vries", "Huisarts De Linde"], "a contact with two matching numbers: two rows")
        // New message's "To": names too, a row per number.
        XCTAssertEqual(ContactSearch.search("anna", favourites: [], names: book, recent: [], perNumber: true).map(\.label), ["Mobile", "Work"])
        // Without contacts only numbers are found.
        XCTAssertEqual(ContactSearch.search("06", favourites: [], names: .none, recent: recent).map(\.kind), [.number, .number, .number])
    }

    func testRecentNumbersAreNewestFirstAndOnce() {
        let history = [
            entry("c1", start: "2026-12-10T19:00:00Z"),
            entry("c2", number: nil, start: "2026-12-10T19:30:00Z"),
            entry("c3", number: "+31201234567", start: "2026-12-08T10:00:00Z"),
        ]
        let messages = [text("m1", peer: "+31612345678", at: "2026-12-10T20:00:00Z"), text("m2", peer: "Odido", at: "2026-12-10T21:00:00Z")]
        let recent = ContactSearch.recentNumbers(history: history, messages: messages)
        XCTAssertEqual(recent.map(\.number), ["+31612345678", "+31201234567"])
        XCTAssertEqual(recent.first?.at, date("2026-12-10T20:00:00Z"))
    }

    func testSuggestedFavourites() {
        let now = date("2026-12-10T20:30:00Z")
        let history = [
            entry("c1", start: "2026-12-10T19:00:00Z"),
            entry("c2", start: "2026-12-09T19:00:00Z"),
            entry("c3", number: "+31201234567", start: "2026-12-09T10:00:00Z"),
            entry("c4", number: "+31201234567", start: "2026-12-08T10:00:00Z"),
            entry("c5", number: "+31301234567", start: "2026-12-07T10:00:00Z"),
            entry("old", number: "+31401234567", start: "2026-10-01T10:00:00Z"),
            entry("w", number: nil, start: "2026-12-10T10:00:00Z"),
            entry("p", number: "+31900123456", start: "2026-12-10T09:00:00Z"),
            entry("f", number: "+31612884410", start: "2026-12-10T08:00:00Z"),
        ]
        let messages = [
            text("m1", peer: "+31612345678", at: "2026-12-10T18:00:00Z"),
            text("m2", peer: "+31301234567", at: "2026-12-10T17:00:00Z"),
            text("m3", peer: "+31301234567", at: "2026-12-10T16:00:00Z"),
            text("m4", peer: "Odido", at: "2026-12-10T15:00:00Z"),
            text("m5", "outbound", peer: "+31501234567", at: "2026-12-01T15:00:00Z"),
            text("m6", peer: "+31601234567", at: "2026-12-02T15:00:00Z"),
            text("m7", peer: "+31701234567", at: "2026-12-03T15:00:00Z"),
        ]
        let got = FavouritesRules.suggested(history: history, messages: messages, favourites: ["+31612884410"], now: now)
        // Anna: 2 calls + 1 text; 030: 1 call + 2 texts (Anna was last); 020: 2 calls; then
        // single texts, the newest first. Not: 30+ days ago, withheld, premium, a favourite, Odido.
        XCTAssertEqual(got.map(\.number), ["+31612345678", "+31301234567", "+31201234567", "+31701234567", "+31601234567"])
        XCTAssertEqual(got.map(\.activity), ["3 calls and texts", "3 calls and texts", "2 calls", "1 text", "1 text"])
    }

    func testRecentsAndMessagesSearch() {
        // One rule for a row with a name and a number: the name by word starts, the number by digits.
        XCTAssertTrue(ContactSearch.find("  ", name: nil, number: nil), "an empty search keeps every row")
        XCTAssertTrue(ContactSearch.find("vries", name: "Anna de Vries", number: "+31612345678"))
        XCTAssertFalse(ContactSearch.find("ries", name: "Anna de Vries", number: "+31612345678"), "names match at word starts")
        XCTAssertTrue(ContactSearch.find("0612 34", name: "Anna de Vries", number: "+31612345678"))
        XCTAssertTrue(ContactSearch.find("odido", name: "Odido", number: nil), "a sender's name")
        XCTAssertFalse(ContactSearch.find("06", name: "Withheld number", number: nil))

        let history = [
            entry("c1", start: "2026-12-10T20:04:00Z"),
            entry("c2", number: "+31201234567", start: "2026-12-10T19:00:00Z"),
            entry("c3", number: "+31699999999", start: "2026-12-09T10:00:00Z"),
            entry("w", number: nil, start: "2026-12-09T09:00:00Z"),
        ]
        let sections = RecentsRules.sections(history, selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: false, names: book, fold: true)
        XCTAssertEqual(RecentsRules.search(sections, ""), sections)
        let anna = RecentsRules.search(sections, "anna")
        XCTAssertEqual(anna.map(\.label), ["Today"], "a day without matches is dropped")
        XCTAssertEqual(anna.flatMap(\.rows).map(\.callId), ["c1", "c2"], "both of Anna's numbers")
        XCTAssertEqual(RecentsRules.search(sections, "06 9999").flatMap(\.rows).map(\.callId), ["c3"])
        XCTAssertEqual(RecentsRules.search(sections, "withheld").flatMap(\.rows).map(\.callId), ["w"])
    }

    func testFoldedRecentsRows() {
        let history = [
            entry("c1", start: "2026-12-10T20:04:00Z", end: "2026-12-10T20:04:24Z"),
            entry("c2", start: "2026-12-10T20:02:00Z", end: "2026-12-10T20:02:30Z"),
            entry("c3", "completed", direction: "outbound", number: "+31612884410", device: "originator",
                  start: "2026-12-10T19:51:00Z", answered: "2026-12-10T19:51:10Z", end: "2026-12-10T20:03:10Z", by: HandledBy(deviceId: me, name: "iPhone")),
        ]
        let rows = RecentsRules.sections(history, selfDeviceId: me, seenUpTo: date("2026-12-10T20:03:00Z"), calendar: cal, missedOnly: false, names: book, fold: true)
            .flatMap(\.rows)
        XCTAssertEqual(rows.count, 2)
        XCTAssertEqual(rows[0].titleWithCount, "Anna de Vries (2)")
        XCTAssertEqual(rows[0].callId, "c1")
        XCTAssertEqual(rows[0].calls.map(\.line), ["21:04 · rang 24 s · the caller hung up", "21:02 · rang 30 s · the caller hung up"])
        XCTAssertTrue(rows[0].unseen, "the newer call wasn't seen")
        XCTAssertEqual(rows[0].summary, "Missed · Mobile")
        XCTAssertEqual(rows[0].time, "21:04")
        XCTAssertEqual(rows[0].contactName, "Anna de Vries")
        XCTAssertEqual(rows[1].titleWithCount, "Bram Jansen")
        XCTAssertEqual(rows[1].summary, "This phone · 12 min · Mobile")
        XCTAssertEqual(rows[1].calls.map(\.line), ["20:51 · talked 12 min"])
        // Without folding every call is its own row, as before.
        XCTAssertEqual(RecentsRules.sections(history, selfDeviceId: me, seenUpTo: nil, calendar: cal, missedOnly: false).flatMap(\.rows).count, 3)
        // Withheld: no contact, no number, the time alone after "Missed".
        let withheld = RecentsRules.row(entry("w", number: nil, start: "2026-12-10T17:10:00Z"), selfDeviceId: me, seenUpTo: nil, calendar: cal)
        XCTAssertEqual(withheld.summary, "Missed")
        XCTAssertNil(withheld.contactName)
    }

    func testAPersonsCallsAndTexts() {
        let history = [
            entry("c1", start: "2026-12-10T20:04:00Z"),
            entry("c2", "answered", number: "+31201234567", device: "answered_elsewhere",
                  start: "2026-12-07T18:30:00Z", answered: "2026-12-07T18:30:05Z", end: "2026-12-07T18:33:05Z", by: HandledBy(deviceId: "fold", name: "Galaxy Z Fold8")),
            entry("c3", start: "2026-12-10T10:00:00Z", by: nil).withNumber("+31699999999"),
            entry("c4", "completed", direction: "outbound", device: "originator", start: "2026-12-10T19:51:00Z",
                  answered: "2026-12-10T19:51:00Z", end: "2026-12-10T20:03:00Z", by: HandledBy(deviceId: me, name: "iPhone")),
        ]
        let messages = [
            text("m1", body: "Ben er om 8 uur", at: "2026-12-10T19:58:00Z"),
            text("m2", "outbound", peer: "+31201234567", body: "Ok\nsee you", at: "2026-12-09T08:00:00Z"),
            text("m3", peer: "+31699999999", at: "2026-12-10T19:59:00Z"),
        ]
        let items = PersonRules.timeline(
            numbers: ["06 12 34 56 78", "020 123 4567"], history: history, messages: messages, selfDeviceId: me, calendar: cal,
            labels: ["+31612345678": "Mobile", "+31201234567": "Work"]
        )
        XCTAssertEqual(items.map(\.id), ["c1", "m1", "c4", "m2", "c2"])
        XCTAssertEqual(items.map(\.title), ["Missed call", "“Ben er om 8 uur”", "Outgoing call · 12 min", "“Ok see you”", "Incoming call · 3 min"])
        XCTAssertEqual(items.map(\.detail), ["Mobile", "Text received · Mobile", "This phone · Mobile", "Text sent · This phone · Work", "Answered on Galaxy Z Fold8 · Work"])
        XCTAssertEqual(items.map(\.time), ["21:04", "20:58", "20:51", "Yesterday", "Monday"])
        XCTAssertTrue(items[0].missed)
        XCTAssertEqual(items[0].kind, .call(.missed))
        XCTAssertEqual(items[1].kind, .textReceived)
        XCTAssertEqual(PersonRules.ref(for: "+31612345678", names: book), .contact("a"))
        XCTAssertEqual(PersonRules.ref(for: "+31699999999", names: book), .number("+31699999999"))
    }

    func testTheLineBanner() {
        XCTAssertEqual(LineStatus.offline.banner, "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?")
        XCTAssertEqual(LineStatus.paused.banner, "This phone is paused on the server and won't ring.")
        XCTAssertEqual(LineStatus.pushNotSetUp.banner, "Push not set up: calls won't ring on this phone.")
        XCTAssertEqual(LineStatus.pinMismatch.banner, "Server key changed. Open Settings to check the connection, or sign out and enroll again.")
        XCTAssertNil(LineStatus.ready.banner)
        XCTAssertNil(LineStatus.checking.banner)
    }
}

private extension HistoryEntry {
    func withNumber(_ number: String) -> HistoryEntry {
        var e = self
        e.remote = RemoteParty(number: number, presentation: "allowed")
        return e
    }
}
