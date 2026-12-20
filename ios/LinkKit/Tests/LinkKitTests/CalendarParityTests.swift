import Foundation
import XCTest
@testable import LinkKit

// MARK: - Calendars, Recents and Messages

/// The integer calendars against the `DateFormatter`s and `Calendar`s they replaced
/// (`LegacyCalendars.swift`): every local day of more than a year (the 23- and 25-hour days
/// too) in four zones, seen from several todays, character for character.
final class CalendarParityTests: XCTestCase {
    static let zones = ["Europe/Amsterdam", "America/New_York", "UTC", "Asia/Kathmandu"]
    /// An evening in December, the night Amsterdam's clocks go forward, a New Year's Day.
    static let todays = ["2026-12-10T20:30:00Z", "2026-03-29T01:30:00Z", "2027-01-01T00:10:00Z"]

    func testEveryDayMatchesTheFormatters() throws {
        var compared = 0
        for id in Self.zones {
            let zone = try XCTUnwrap(TimeZone(identifier: id))
            var cal = Calendar(identifier: .gregorian)
            cal.timeZone = zone
            for t in Self.todays {
                let today = date(t)
                let recents = RecentsCalendar(timeZone: zone, today: today), oldRecents = LegacyRecentsCalendar(timeZone: zone, today: today)
                let sms = SMSCalendar(timeZone: zone, today: today), oldSMS = LegacySMSCalendar(timeZone: zone, today: today)
                let f = oldSMS.formatters()
                var instants: [Date] = []
                var day = cal.startOfDay(for: today.addingTimeInterval(-380 * 86_400))
                let end = today.addingTimeInterval(3 * 86_400)
                while day < end {
                    let next = try XCTUnwrap(cal.date(byAdding: .day, value: 1, to: day))
                    let length = next.timeIntervalSince(day)
                    instants += [day, day + 1, day + 3599.5, day + length / 2, next - 60, next - 0.25]
                    day = next
                }
                // Each change of offset, and the seconds around it.
                var cursor = today.addingTimeInterval(-380 * 86_400)
                while let change = zone.nextDaylightSavingTimeTransition(after: cursor), change < end {
                    instants += [change - 3601, change - 1, change - 0.5, change, change + 1, change + 3600]
                    cursor = change
                }
                for at in instants {
                    XCTAssertEqual(recents.time(at), oldRecents.time(at), "\(id) \(at)")
                    XCTAssertEqual(recents.dayLabel(at), oldRecents.dayLabel(at), "\(id) today \(t) at \(at)")
                    XCTAssertEqual(sms.listTime(at), oldSMS.listTime(at, f), "\(id) today \(t) at \(at)")
                    XCTAssertEqual(sms.header(at), oldSMS.header(at, f), "\(id) today \(t) at \(at)")
                    XCTAssertEqual(sms.daysAgo(at), oldSMS.daysAgo(at))
                    compared += 1
                }
            }
        }
        XCTAssertGreaterThan(compared, 25_000)
    }

    func testCalendarsFollowTheirZoneAndToday() {
        let at = date("2026-12-09T23:30:00Z")
        var c = RecentsCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-10T12:00:00Z"))
        XCTAssertEqual(c.dayLabel(at), "Yesterday")
        c.timeZone = TimeZone(identifier: "Europe/Amsterdam")!
        XCTAssertEqual(c.dayLabel(at), "Today")
        c.today = date("2027-01-02T12:00:00Z")
        XCTAssertEqual(c.dayLabel(at), "10 Dec 2026")
        var s = SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-10T12:00:00Z"))
        XCTAssertEqual(s.listTime(at), "Yesterday")
        s.timeZone = TimeZone(identifier: "Europe/Amsterdam")!
        XCTAssertEqual(s.listTime(at), "00:30")
        s.today = date("2026-12-16T12:00:00Z")
        XCTAssertEqual(s.listTime(at), "Thu")
        XCTAssertEqual(s.header(at), "Thu 10 Dec")
    }

    // Generated calls and texts: a few numbers, outcomes and devices, bunched on days so rows
    // fold, over a year and across both changes of the clocks.
    static let numbers: [String?] = ["+31612345678", "+31612345678", "+31201234567", "1233", "+447911123456", nil, ""]
    static let outcomes = [
        ("inbound", "answered", nil as String?), ("inbound", "missed", nil), ("inbound", "missed", "declined"), ("inbound", "declined", nil),
        ("outbound", "completed", nil), ("outbound", "not_connected", nil), ("inbound", "weird", nil), ("outbound", "weird", nil),
    ]
    static let reasons: [String?] = ["caller_cancelled", "completed", "no_devices", "line_busy", "answer_failed", "service_restart", "remote_busy", "timeout", "cancelled", nil]

    static func history(_ rng: inout SeededRandom, count: Int, newest: Date) -> [HistoryEntry] {
        var at = newest
        return (0..<count).map { i in
            at = at.addingTimeInterval(-Double([30, 300, 3_000, 20_000, 90_000].randomElement(using: &rng)!) - Double(Int.random(in: 0...59, using: &rng)))
            let (direction, outcome, device) = outcomes.randomElement(using: &rng)!
            let number = numbers.randomElement(using: &rng)!
            let answered: Date? = ["answered", "completed"].contains(outcome) && Bool.random(using: &rng) ? at.addingTimeInterval(Double(Int.random(in: 1...40, using: &rng))) : nil
            let ended = (answered ?? at).addingTimeInterval(Double(Int.random(in: 0...4_000, using: &rng)))
            let by: HandledBy? = Bool.random(using: &rng) ? HandledBy(deviceId: Bool.random(using: &rng) ? "me" : "other", name: "Galaxy Z Fold8") : nil
            return HistoryEntry(
                callId: "call-\(i)", direction: direction, outcome: outcome, endReason: reasons.randomElement(using: &rng)!, device: device,
                handledBy: by, remote: RemoteParty(number: number, presentation: number == nil ? ["restricted", "unavailable"].randomElement(using: &rng)! : "allowed"),
                startedAt: Timestamp.format(at), answeredAt: answered.map(Timestamp.format),
                endedAt: Int.random(in: 0..<20, using: &rng) == 0 ? "garbled" : Timestamp.format(ended)
            )
        }
    }

    func testRecentsMatch() throws {
        var rng = SeededRandom(1_224)
        let names = ContactNames([ContactCard(id: "a", name: "Anna de Vries", phones: [ContactPhone("06 1234 5678", label: "Mobile")])])
        for id in Self.zones {
            let zone = try XCTUnwrap(TimeZone(identifier: id))
            for t in Self.todays {
                let today = date(t)
                let entries = Self.history(&rng, count: 250, newest: today.addingTimeInterval(3_600))
                let cal = RecentsCalendar(timeZone: zone, today: today), old = LegacyRecentsCalendar(timeZone: zone, today: today)
                let seen: Date? = [nil, today.addingTimeInterval(-86_400 * 3)].randomElement(using: &rng)!
                XCTAssertEqual(
                    RecentsRules.foldHistory(entries, timeZone: zone).map { $0.map(\.callId) },
                    LegacyRecentsRules.foldHistory(entries, timeZone: zone).map { $0.map(\.callId) }, "\(id) \(t)"
                )
                for fold in [true, false] {
                    for missedOnly in [true, false] {
                        let got = RecentsRules.sections(entries, selfDeviceId: "me", seenUpTo: seen, calendar: cal, missedOnly: missedOnly, names: names, fold: fold)
                        let want = LegacyRecentsRules.sections(entries, selfDeviceId: "me", seenUpTo: seen, calendar: old, missedOnly: missedOnly, names: names, fold: fold)
                        XCTAssertEqual(got, want, "\(id) \(t) fold \(fold) missed only \(missedOnly)")
                        for q in ["", "  ", "anna", "06", "0612", "voicemail", "with", "+44", "zz"] {
                            XCTAssertEqual(RecentsRules.search(got, q), LegacyRecentsRules.search(want, q), q)
                        }
                    }
                }
                XCTAssertEqual(RecentsRules.unseenCount(entries, seenUpTo: seen), LegacyRecentsRules.unseenCount(entries, seenUpTo: seen))
                for e in entries.prefix(60) {
                    XCTAssertEqual(RecentsRules.icon(e), RecentsRules.row(e, selfDeviceId: "me", seenUpTo: nil, calendar: cal).icon, e.callId)
                    XCTAssertEqual(PersonRules.when(date(e.startedAt), cal), {
                        let label = old.dayLabel(date(e.startedAt))
                        return label == "Today" ? old.time(date(e.startedAt)) : label
                    }())
                }
            }
        }
    }

    func testMessagesMatch() throws {
        var rng = SeededRandom(70)
        let peers = ["+31612345678", "+31612345679", "+31201234567", "Odido", "+31687654321", "1233"]
        let names = ContactNames([ContactCard(id: "a", name: "Anna de Vries", phones: [ContactPhone("06 1234 5678")])])
        for id in Self.zones {
            let zone = try XCTUnwrap(TimeZone(identifier: id))
            for t in Self.todays {
                let today = date(t)
                var at = today.addingTimeInterval(600)
                let entries = (0..<300).map { i -> SMSEntry in
                    at = at.addingTimeInterval(-Double([1, 60, 5_000, 40_000, 120_000].randomElement(using: &rng)!))
                    let outbound = Bool.random(using: &rng)
                    let status = outbound ? ["sent", "uncertain", "failed", "sending"].randomElement(using: &rng)! : "received"
                    let created = Timestamp.format(at)
                    return SMSEntry(SMSMessage(
                        messageId: "m\(i)", direction: outbound ? "outbound" : "inbound", status: status, peer: peers.randomElement(using: &rng)!,
                        body: ["Hi", "Two\nlines", "On my way!", "", "\r\nx"].randomElement(using: &rng)!,
                        sentBy: outbound && Bool.random(using: &rng) ? HandledBy(deviceId: Bool.random(using: &rng) ? "me" : "fold", name: "Galaxy Z Fold8") : nil,
                        createdAt: created, updatedAt: created
                    ))
                }
                let pending = (0..<4).map { i in
                    SMSPending(
                        key: "k\(i)", to: peers.randomElement(using: &rng)!, body: "Pending \(i)", startedAt: today.addingTimeInterval(-Double(i * 400)),
                        state: [.sending, .unsure, .notSent("Couldn't reach the Pixel.")].randomElement(using: &rng)!
                    )
                }
                let readUpTo = ["+31612345678": today.addingTimeInterval(-86_400)]
                let baseline: Date? = today.addingTimeInterval(-86_400 * 30)
                let cal = SMSCalendar(timeZone: zone, today: today), old = LegacySMSCalendar(timeZone: zone, today: today)
                XCTAssertEqual(
                    SMSRules.conversations(entries, pending: pending, readUpTo: readUpTo, baseline: baseline, calendar: cal, names: names),
                    LegacySMSRules.conversations(entries, pending: pending, readUpTo: readUpTo, baseline: baseline, calendar: old, names: names),
                    "\(id) \(t)"
                )
                let notes = ["m3": SMSNote(busy: true), "m5": SMSNote(text: "Still checking")]
                for peer in peers {
                    XCTAssertEqual(
                        SMSRules.thread(peer: peer, entries: entries, pending: pending, notes: notes, selfDeviceId: "me", calendar: cal),
                        LegacySMSRules.thread(peer: peer, entries: entries, pending: pending, notes: notes, selfDeviceId: "me", calendar: old),
                        "\(id) \(t) \(peer)"
                    )
                }
            }
        }
    }
}

// MARK: - Numbers and callers

/// The byte paths of the number rules against the character code they replaced.
final class NumberParityTests: XCTestCase {
    func testNumberRulesMatchOnGeneratedInput() {
        var rng = SeededRandom(31)
        let ascii = Array("0123456789+++***###  --..(())0000033116689 xX,;/aZ\t".unicodeScalars)
        let wide = Array("0123456789+ ٣１\u{301}\u{A0}é😀\r\n".unicodeScalars)
        var inputs = [
            "", "0", "06", "+31", "0031", "+31 6 12345678", "0031612345678", "06-1234 5678", "(020) 123 4567", "0800 1234", "0800 12345",
            "0800 1234567", "0800 12345678", "0900 1234", "0906 12345", "0909", "085 123 4567", "088 123 4567", "0111 123 456", "010 123 4567",
            "112", "911", "+31112", "0031112", "1233", "*21#", "#31#0612345678", "0612*34", "+44 20 7946 0958", "0044 20", "00", "+", "+3",
            "+310612345678", "06 1234 5678 9", "061234567890123456789012345678901", "+31 (0)6 1234 5678", "+31 6", "+316", "0031 6",
            "1\u{301}2", "06\r\n12", "٣٣", "０６",
        ]
        for _ in 0..<20_000 {
            let pool = Int.random(in: 0..<4, using: &rng) == 0 ? wide : ascii
            var s = String.UnicodeScalarView()
            for _ in 0..<Int.random(in: 0...18, using: &rng) { s.append(pool.randomElement(using: &rng)!) }
            inputs.append(String(s))
            inputs.append(["+31", "0031", "0", "06", "08", "09"].randomElement(using: &rng)! + String(s))
        }
        for s in inputs {
            XCTAssertEqual(NumberRules.normalizeOutbound(s), LegacyNumberRules.normalizeOutbound(s), s.debugDescription)
            XCTAssertEqual(PhoneFormat.format(s), LegacyPhoneFormat.format(s), s.debugDescription)
            XCTAssertEqual(PhoneFormat.kind(s), LegacyPhoneFormat.kind(s), s.debugDescription)
            XCTAssertEqual(PhoneFormat.display(s), LegacyPhoneFormat.display(s), s.debugDescription)
        }
    }

    func testCallerKeysDecodeAsBefore() {
        // The old decoder, on scalars into Data.
        func old(_ text: String, length: Int, bytes: Int) -> Data? {
            let scalars = Array(text.unicodeScalars)
            guard scalars.count == length else { return nil }
            var out = Data()
            var buffer: UInt32 = 0
            var bits = 0
            for c in scalars {
                let v: UInt32
                switch c.value {
                case 0x41...0x5A: v = c.value - 0x41
                case 0x61...0x7A: v = c.value - 0x61 + 26
                case 0x30...0x39: v = c.value - 0x30 + 52
                case 0x2D: v = 62
                case 0x5F: v = 63
                default: return nil
                }
                buffer = (buffer << 6) | v
                bits += 6
                if bits >= 8 {
                    bits -= 8
                    out.append(UInt8((buffer >> UInt32(bits)) & 0xFF))
                    buffer &= (1 << UInt32(bits)) - 1
                }
            }
            guard bits < 6, buffer == 0, out.count == bytes else { return nil }
            return out
        }
        var rng = SeededRandom(64)
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".unicodeScalars)
        let odd = Array("=+/ é😀\u{0}".unicodeScalars)
        for _ in 0..<20_000 {
            let length = [CallerSeal.keyLength, CallerSeal.sealedLength, CallerSeal.keyLength - 1, CallerSeal.sealedLength + 1].randomElement(using: &rng)!
            var s = String.UnicodeScalarView()
            for _ in 0..<length { s.append(alphabet.randomElement(using: &rng)!) }
            if Int.random(in: 0..<4, using: &rng) == 0 {
                var a = Array(s)
                a[Int.random(in: 0..<a.count, using: &rng)] = odd.randomElement(using: &rng)!
                s = String.UnicodeScalarView(a)
            }
            let text = String(s)
            for (length, bytes) in [(CallerSeal.keyLength, CallerSeal.keyBytes), (CallerSeal.sealedLength, CallerSeal.sealedBytes)] {
                XCTAssertEqual(CallerSeal.base64URL(text, length: length, bytes: bytes), old(text, length: length, bytes: bytes), text)
            }
            XCTAssertEqual(CallerSeal.validKey(text), old(text, length: CallerSeal.keyLength, bytes: CallerSeal.keyBytes) != nil)
        }
    }
}

// MARK: - Models

/// What the models now keep (indexes, caches) answers as working it out each time did.
@MainActor
final class ModelCacheTests: XCTestCase {
    func testFavouritesLookUpByKey() {
        let model = FavouritesModel(store: MemoryFavouritesStore(FavouritesResponse(numbers: ["+31612345678", "+31201234567", "1233"], version: 3)))
        for n in ["06 1234 5678", "+31 6 12345678", "0031612345678", "020 123 4567", "1233", "06 1234 5679", "Odido", "", "tel:+31201234567"] {
            XCTAssertEqual(model.contains(n), model.numbers.contains { ContactNumber.key($0) == ContactNumber.key(n) && ContactNumber.key(n) != nil }, n)
            XCTAssertEqual(model.favourite(for: n), ContactNumber.key(n).flatMap { k in model.numbers.first { ContactNumber.key($0) == k } }, n)
        }
        XCTAssertFalse(model.contains(nil))
        XCTAssertEqual(model.keys, Set(model.numbers.compactMap(ContactNumber.key)))
        // A changed list answers for the new list.
        model.clear()
        XCTAssertFalse(model.contains("06 1234 5678"))
        XCTAssertNil(model.favourite(for: "06 1234 5678"))
        XCTAssertEqual(model.keys, [])
    }

    func testAddFavouriteListsWhatTheScreenListed() {
        var rng = SeededRandom(8)
        for round in 0..<6 {
            let names = ContactNames(SearchParityTests.cards(&rng, count: [0, 5, 40, 120, 120, 300][round]))
            for query in ["", "  ", "an", "06", "0612", "de v", "ss", "+44", "112"] {
                // What LinkUI's Add favourite did before the helper.
                let results: [ContactResult]
                if !query.allSatisfy(\.isWhitespace) {
                    results = ContactSearch.search(query, favourites: [], names: names, recent: [], perNumber: true)
                } else {
                    results = names.people.flatMap { person in
                        person.phones.map { ContactResult(kind: .contact, number: $0.number, name: person.name, label: $0.label, contactId: person.id) }
                    }
                }
                var seen = Set<String>()
                let want = results
                    .filter { FavouritesRules.canStar($0.dialable) }
                    .filter { r in ContactNumber.key(r.dialable).map { seen.insert("\(r.contactId ?? "")|\($0)").inserted } ?? false }
                XCTAssertEqual(AddFavouriteRules.contacts(query, names: names), want, "round \(round) \(query.debugDescription)")
                // Asked again (the list without a query comes from the cache).
                XCTAssertEqual(AddFavouriteRules.contacts(query, names: names), want)
            }
        }
    }

    func testSuggestedFavouritesMatchWorkingEachNumberOut() {
        var rng = SeededRandom(12)
        let now = date("2026-12-10T20:30:00Z")
        let history = CalendarParityTests.history(&rng, count: 300, newest: now)
        let messages = (0..<200).map { i in
            SMSMessage(
                messageId: "m\(i)", direction: "inbound", status: "received", peer: ["+31612345678", "0612345679", "Odido", "+31201234567"][i % 4],
                body: "Hi", createdAt: Timestamp.format(now.addingTimeInterval(-Double(i) * 9_000)), updatedAt: Timestamp.format(now)
            )
        }
        // The same tally without remembering numbers.
        let since = now.addingTimeInterval(-Double(FavouritesRules.suggestionDays) * 86_400)
        var tally: [String: (number: String, calls: Int, texts: Int, last: Date)] = [:]
        func count(_ raw: String?, at: Date?, call: Bool) {
            guard let raw, let at, at >= since, at <= now, case .success(let e164) = FavouritesRules.normalize(raw), let key = ContactNumber.key(e164) else { return }
            var t = tally[key] ?? (e164, 0, 0, at)
            if call { t.calls += 1 } else { t.texts += 1 }
            t.last = max(t.last, at)
            tally[key] = t
        }
        for e in history { count(e.remote.shownNumber, at: Timestamp.parse(e.startedAt), call: true) }
        for m in messages { count(m.peer, at: Timestamp.parse(m.createdAt), call: false) }
        let want = tally.values
            .sorted { a, b in
                let x = a.calls + a.texts, y = b.calls + b.texts
                if x != y { return x > y }
                if a.last != b.last { return a.last > b.last }
                return a.number < b.number
            }
            .prefix(FavouritesRules.suggestionCount)
            .map { SuggestedFavourite(number: $0.number, calls: $0.calls, texts: $0.texts) }
        XCTAssertFalse(want.isEmpty)
        XCTAssertEqual(FavouritesRules.suggested(history: history, messages: messages, favourites: [], now: now), Array(want))
    }

    func testInboxCachesFollowEveryChange() async {
        let r = ModelRig(enrolled: true)
        let cal = SMSCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T20:30:00Z"))
        func message(_ n: Int, peer: String, created: String, direction: String = "inbound") -> SMSMessage {
            SMSMessage(
                messageId: "m\(n)", direction: direction, status: direction == "inbound" ? "received" : "sent", peer: peer, body: "Hi \(n)",
                createdAt: created, updatedAt: created
            )
        }
        let nextDay = SMSCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-11T09:00:00Z"))
        var rng = SeededRandom(5)
        let names = ContactNames(SearchParityTests.cards(&rng, count: 30) + [
            ContactCard(id: "x1", name: "Sanne Visser", phones: [ContactPhone("06 12345678")]),
        ])
        func check(_ step: String) {
            let sms = r.model.sms
            let values = Array(sms.entries.values)
            // Each calendar day and contacts index, and back: the kept rows are for the ones asked.
            for (c, n) in [(cal, ContactNames.none), (cal, names), (nextDay, names), (cal, ContactNames.none), (cal, ContactNames.none)] {
                XCTAssertEqual(
                    sms.conversations(calendar: c, names: n),
                    SMSRules.conversations(values, pending: sms.pending, readUpTo: sms.readUpTo, baseline: sms.baseline, calendar: c, names: n),
                    step
                )
            }
            XCTAssertEqual(sms.unreadCount, SMSRules.unreadCount(values, readUpTo: sms.readUpTo, baseline: sms.baseline), step)
            XCTAssertEqual(Set(sms.messages.map(\.messageId)), Set(sms.entries.keys), step)
            for peer in ["+31612345678", "+31201234567", "Odido"] {
                XCTAssertEqual(
                    sms.thread(peer: peer, calendar: cal),
                    SMSRules.thread(peer: peer, entries: values, pending: sms.pending, notes: sms.notes, selfDeviceId: r.model.credentials?.deviceId, calendar: cal),
                    step
                )
            }
        }
        let first = [
            message(1, peer: "+31612345678", created: "2026-12-01T10:00:00Z"), message(2, peer: "+31201234567", created: "2026-12-02T10:00:00Z"),
            message(3, peer: "Odido", created: "2026-12-03T10:00:00Z"),
        ]
        r.transport.answer("GET /v1/sms/messages", body: String(decoding: try! LinkJSON.encode(SMSMessagesResponse(status: "ready", messages: first)), as: UTF8.self))
        await r.model.sms.reload()
        check("first load")
        let revision = r.model.sms.revision
        _ = r.model.sms.conversations(calendar: cal)
        XCTAssertEqual(r.model.sms.revision, revision, "reading changes nothing")
        r.model.smsChanged(message(4, peer: "+31612345678", created: "2026-12-10T20:00:00Z"))
        XCTAssertGreaterThan(r.model.sms.revision, revision)
        check("a text arrived")
        r.model.sms.markRead(peer: "+31612345678")
        check("read")
        r.model.smsChanged(message(5, peer: "+31612345678", created: "2026-12-10T20:10:00Z", direction: "outbound"))
        check("sent elsewhere")
        r.model.sms.deleteMessages(["m2"])
        check("a text deleted")
        r.model.sms.deleteConversation(peer: "Odido")
        check("a conversation deleted")
        r.model.deleted(DeletedEvent(kind: "sms", ids: ["m4"]))
        check("deleted on another phone")
        r.transport.answer("GET /v1/sms/messages", body: String(decoding: try! LinkJSON.encode(SMSMessagesResponse(status: "ready", messages: [
            message(6, peer: "+31201234567", created: "2026-12-10T20:20:00Z"),
        ])), as: UTF8.self))
        await r.model.sms.reload()
        check("a later load")
        r.model.signOutHere()
        check("signed out")
        XCTAssertTrue(r.model.sms.conversations(calendar: cal).isEmpty)
    }

    func testRecentsSectionsFollowEveryInput() async {
        let r = ModelRig(enrolled: true)
        var rng = SeededRandom(31)
        let now = date("2026-12-10T20:30:00Z")
        let amsterdam = TimeZone(identifier: "Europe/Amsterdam")!
        func load(_ history: [HistoryEntry]) async {
            r.transport.answer("GET /v1/history", body: String(decoding: try! LinkJSON.encode(HistoryResponse(entries: history)), as: UTF8.self))
            await r.model.refreshRecents()
        }
        func check(_ step: String, seen: Date? = nil, today: Date = now, missedOnly: Bool = false, query: String = "", device: String? = "dev") {
            let cal = RecentsCalendar(timeZone: amsterdam, today: today)
            let want = RecentsRules.search(
                RecentsRules.sections(
                    r.model.recents.entries, selfDeviceId: device, seenUpTo: seen, calendar: cal, missedOnly: missedOnly,
                    names: r.model.contactNames, fold: true
                ),
                query
            )
            XCTAssertEqual(r.model.recentsSections(selfDeviceId: device, seenUpTo: seen, calendar: cal, missedOnly: missedOnly, query: query), want, step)
        }
        await load(CalendarParityTests.history(&rng, count: 150, newest: now))
        XCTAssertFalse(r.model.recents.entries.isEmpty)
        check("first")
        check("asked again")
        check("a minute later", today: now.addingTimeInterval(60))
        check("the next day", today: now.addingTimeInterval(86_400))
        check("missed only", missedOnly: true)
        check("seen", seen: now.addingTimeInterval(-7_200))
        check("searched", query: "06")
        check("searched by name", query: "an")
        check("another device", device: "other")
        r.contacts.book = SearchParityTests.cards(&rng, count: 60)
        r.contacts.build()
        check("named")
        check("named and searched", query: "an")
        await load(CalendarParityTests.history(&rng, count: 40, newest: now.addingTimeInterval(600)))
        check("a later load")
        r.model.signOutHere()
        check("signed out")
    }

    func testRecentNumbersFollowRecentsAndTexts() async {
        let r = ModelRig(enrolled: true)
        let first = r.model.recentNumbers
        XCTAssertEqual(first, ContactSearch.recentNumbers(history: r.model.recents.entries, messages: r.model.sms.messages))
        r.model.smsChanged(SMSMessage(
            messageId: "m1", direction: "inbound", status: "received", peer: "+31612345678", body: "Hi",
            createdAt: "2026-12-10T20:00:00Z", updatedAt: "2026-12-10T20:00:00Z"
        ))
        XCTAssertEqual(r.model.recentNumbers.map(\.number), ["+31612345678"])
        XCTAssertEqual(r.model.recentNumbers, ContactSearch.recentNumbers(history: r.model.recents.entries, messages: r.model.sms.messages))
        r.transport.answer("GET /v1/history", body: String(decoding: try! LinkJSON.encode(HistoryResponse(entries: [
            HistoryEntry(
                callId: "c1", direction: "inbound", outcome: "missed", remote: RemoteParty(number: "+31201234567", presentation: "allowed"),
                startedAt: "2026-12-10T21:00:00Z", endedAt: "2026-12-10T21:00:20Z"
            ),
        ])), as: UTF8.self))
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recentNumbers.map(\.number), ["+31201234567", "+31612345678"])
        XCTAssertEqual(r.model.keypadSuggestions("0201", limit: 3).map(\.number), ["+31201234567"])
        XCTAssertEqual(r.model.recipientSuggestions("06", limit: 1).count, 1)
    }

    func testStreamReloadWaitsForACallBeingSetUp() async {
        let r = ModelRig(enrolled: true)
        XCTAssertNil(r.model.engine.place("020 123 4567"))
        XCTAssertEqual(r.model.engine.call?.phase, .calling)
        r.model.streamConnected()
        XCTAssertTrue(r.model.streamReloadDeferred, "the call goes first")
        r.model.callFinished()
        XCTAssertFalse(r.model.streamReloadDeferred)
        await r.settle()
        XCTAssertTrue(r.paths().contains("GET /v1/sms/messages"), "read once the call ended")
        XCTAssertTrue(r.paths().contains("GET /v1/favourites"))
        XCTAssertTrue(r.paths().contains("GET /v1/settings"))

        let idle = ModelRig(enrolled: true)
        idle.model.streamConnected()
        XCTAssertFalse(idle.model.streamReloadDeferred, "no call: read at once")
        await idle.settle()
        XCTAssertEqual(Set(idle.paths()), ["GET /v1/sms/messages", "GET /v1/favourites", "GET /v1/settings"])
    }
}

/// A calendar's key changes with the local day and the zone, not with the time of day.
final class CalendarKeyTests: XCTestCase {
    func testTheKeyFollowsTheLocalDay() throws {
        let amsterdam = try XCTUnwrap(TimeZone(identifier: "Europe/Amsterdam"))
        let london = try XCTUnwrap(TimeZone(identifier: "Europe/London"))
        let morning = Date(timeIntervalSince1970: 1_797_000_000) // 2026-12-11 14:40 UTC
        let a = RecentsCalendar(timeZone: amsterdam, today: morning)
        XCTAssertEqual(a.key, RecentsCalendar(timeZone: amsterdam, today: morning.addingTimeInterval(3600)).key)
        // 23:00 UTC is midnight, the next day, in Amsterdam; still the same day in London.
        let late = Date(timeIntervalSince1970: 1_797_030_000)
        XCTAssertNotEqual(a.key, RecentsCalendar(timeZone: amsterdam, today: late).key)
        XCTAssertEqual(RecentsCalendar(timeZone: london, today: morning).key, RecentsCalendar(timeZone: london, today: late).key)
        XCTAssertNotEqual(a.key, RecentsCalendar(timeZone: london, today: morning).key)
        XCTAssertEqual(SMSCalendar(timeZone: amsterdam, today: morning).key, a.key)
    }
}
