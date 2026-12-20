import Foundation
import XCTest
@testable import LinkKit

/// A seeded SplitMix64, so a failing case comes back on every run.
struct SeededRandom: RandomNumberGenerator {
    private var state: UInt64

    init(_ seed: UInt64) { state = seed }

    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

// MARK: - Timestamps

/// `Timestamp.parse` against the `ISO8601DateFormatter`s it replaced, on every day from 1970
/// to 2100, and its strictness field by field.
final class TimestampParseTests: XCTestCase {
    private func pad(_ v: Int, _ width: Int) -> String {
        let s = String(v)
        return String(repeating: "0", count: max(0, width - s.count)) + s
    }

    private func stamp(_ y: Int, _ mo: Int, _ d: Int, _ h: Int, _ mi: Int, _ s: Int, fraction: String = "", zone: String = "Z") -> String {
        "\(pad(y, 4))-\(pad(mo, 2))-\(pad(d, 2))T\(pad(h, 2)):\(pad(mi, 2)):\(pad(s, 2))\(fraction)\(zone)"
    }

    /// Seconds since 1970 of a UTC civil time, worked out by hand (no `Calendar`).
    private func epoch(_ y: Int, _ mo: Int, _ d: Int, _ h: Int, _ mi: Int, _ s: Int, offset: Int = 0) -> Int {
        // Days from 1970-01-01 by counting whole years and months.
        var days = 0
        if y >= 1970 {
            for year in 1970..<y { days += Civil.leapYear(year) ? 366 : 365 }
        } else {
            for year in y..<1970 { days -= Civil.leapYear(year) ? 366 : 365 }
        }
        for month in 1..<mo { days += Civil.daysInMonth(y, month) }
        days += d - 1
        return days * 86_400 + h * 3600 + mi * 60 + s - offset
    }

    func testEveryDayMatchesTheFormatter() throws {
        let plain = ISO8601DateFormatter()
        plain.formatOptions = [.withInternetDateTime]
        let fractional = ISO8601DateFormatter()
        fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        // The old parse tried `plain` and then `fractional`; `plain` never reads a fraction, so
        // each string goes straight to the one that answers.
        func old(_ s: String, fraction: Bool) -> Date? { fraction ? fractional.date(from: s) : plain.date(from: s) }

        var rng = SeededRandom(3339)
        var checked = 0
        for y in 1970...2100 {
            for mo in 1...12 {
                for d in 1...31 {
                    let h = Int.random(in: 0...23, using: &rng), mi = Int.random(in: 0...59, using: &rng), s = Int.random(in: 0...59, using: &rng)
                    var zone = "Z"
                    var offset = 0
                    switch Int.random(in: 0..<4, using: &rng) {
                    case 0: break
                    case 1:
                        let oh = Int.random(in: 0...14, using: &rng), om = [0, 15, 30, 45, Int.random(in: 0...59, using: &rng)].randomElement(using: &rng)!
                        let east = Bool.random(using: &rng)
                        zone = "\(east ? "+" : "-")\(pad(oh, 2)):\(pad(om, 2))"
                        offset = (east ? 1 : -1) * (oh * 3600 + om * 60)
                    case 2: zone = "+00:00"
                    default: zone = "-05:00"; offset = -5 * 3600
                    }
                    let digits = Int.random(in: 0...9, using: &rng)
                    let fraction = digits == 0 ? "" : "." + (0..<digits).map { _ in String(Int.random(in: 0...9, using: &rng)) }.joined()
                    let text = stamp(y, mo, d, h, mi, s, fraction: fraction, zone: zone)
                    let mine = Timestamp.parse(text)
                    guard d <= Civil.daysInMonth(y, mo) else {
                        // The formatter rolls 30 February over into March; RFC 3339 has no such day.
                        XCTAssertNil(mine, text)
                        continue
                    }
                    let want = Double(epoch(y, mo, d, h, mi, s, offset: offset)) + (Double("0" + (fraction.isEmpty ? ".0" : fraction)) ?? 0)
                    let got = try XCTUnwrap(mine, text).timeIntervalSince1970
                    XCTAssertEqual(got, want, accuracy: 1e-6, text)
                    let reference = try XCTUnwrap(old(text, fraction: digits > 0), text).timeIntervalSince1970
                    if digits <= 3 {
                        XCTAssertEqual(got, reference, accuracy: 2e-6, text)
                    } else {
                        // The formatter keeps milliseconds only (it cuts .9995 to .999); the
                        // parser keeps every digit up to the ninth.
                        XCTAssertEqual(got, reference, accuracy: 1e-3 + 2e-6, text)
                    }
                    checked += 1
                }
            }
        }
        XCTAssertEqual(checked, 47_847)
    }

    func testEveryTimeAndOffsetField() throws {
        // Hours, minutes and seconds: valid exactly when 00–23, 00–59, 00–59.
        for h in 0...29 {
            for mi in 0...61 {
                for s in [0, 1, 30, 58, 59, 60, 61, 99] {
                    let text = stamp(2024, 2, 29, h, mi, s)
                    let mine = Timestamp.parse(text)
                    if h <= 23 && mi <= 59 && s <= 59 {
                        XCTAssertEqual(try XCTUnwrap(mine, text).timeIntervalSince1970, Double(epoch(2024, 2, 29, h, mi, s)), text)
                    } else {
                        XCTAssertNil(mine, text)
                    }
                }
            }
        }
        // Offsets: ±00:00 to ±23:59.
        for oh in 0...25 {
            for om in 0...61 {
                for sign in ["+", "-"] {
                    let text = stamp(2026, 12, 10, 21, 4, 5, zone: "\(sign)\(pad(oh, 2)):\(pad(om, 2))")
                    let mine = Timestamp.parse(text)
                    if oh <= 23 && om <= 59 {
                        let offset = (sign == "+" ? 1 : -1) * (oh * 3600 + om * 60)
                        XCTAssertEqual(try XCTUnwrap(mine, text).timeIntervalSince1970, Double(epoch(2026, 12, 10, 21, 4, 5, offset: offset)), text)
                    } else {
                        XCTAssertNil(mine, text)
                    }
                }
            }
        }
        // Months and days.
        for mo in 0...13 {
            for d in 0...32 {
                let mine = Timestamp.parse(stamp(2100, mo, d, 0, 0, 0))
                XCTAssertEqual(mine != nil, mo >= 1 && mo <= 12 && d >= 1 && d <= Civil.daysInMonth(2100, mo), "\(mo)-\(d)")
            }
        }
    }

    func testFractionsKeepTheirDigits() throws {
        func t(_ s: String) throws -> Double { try XCTUnwrap(Timestamp.parse(s), s).timeIntervalSince1970 }
        XCTAssertEqual(try t("2026-12-10T21:04:05.5Z"), 1_796_936_645.5)
        XCTAssertEqual(try t("2026-12-10T21:04:05.123456789Z"), 1_796_936_645.123456789, accuracy: 1e-6)
        XCTAssertEqual(try t("2026-12-10T21:04:05.9995Z"), 1_796_936_645.9995, accuracy: 1e-6)
        XCTAssertLessThan(try t("2026-12-10T21:04:05.1234567Z"), try t("2026-12-10T21:04:05.1234569Z"))
        // Digits past the ninth are read and don't count.
        XCTAssertEqual(try t("2026-12-10T21:04:05.12345678999999Z"), try t("2026-12-10T21:04:05.123456789Z"))
        XCTAssertEqual(try t("1969-12-31T23:59:59.5Z"), -0.5)
        XCTAssertEqual(try t("1970-01-01T00:00:00Z"), 0)
        XCTAssertEqual(try t("2026-12-10T21:04:05z"), try t("2026-12-10T21:04:05Z"))
        XCTAssertEqual(try t("2026-12-10T21:04:05-00:00"), try t("2026-12-10T21:04:05Z"))
        // A string that isn't stored as contiguous UTF-8 reads the same.
        let bridged = NSString(string: "2026-12-10T21:04:05.25+01:00") as String
        XCTAssertEqual(try t(bridged), 1_796_933_045.25)
    }

    func testRejectsWhatIsNotRFC3339() {
        // Both the formatter and the parser refuse these.
        let refused = [
            "", "2026-12-10", "2026-12-10T21:04Z", "2026-12-10T21:04:05", "2026-13-01T00:00:00Z", "2026-00-01T00:00:00Z",
            "2026-01-00T00:00:00Z", "2026-01-32T00:00:00Z", "2026-12-10T23:60:00Z", "2026-12-10T23:59:60Z", "2026-12-10T25:00:00Z",
            "2026-12-10T21:04:05.Z", "2026-12-10T21:04:05,123Z", "2026-12-10T21:04:05.12a3Z", "20261210T210405Z", "2026-12-10T210405Z",
            "2026-12-10 21:04:05Z", "+12026-01-01T00:00:00Z", "2026-12-10t21:04:05Z",
        ]
        // The formatter is lenient about these (rolling the date over, other offset forms,
        // spaces, fullwidth digits); the API never writes them and the parser refuses them.
        let lenient = [
            "2025-02-29T00:00:00Z", "2026-04-31T00:00:00Z", "2100-02-29T00:00:00Z", "2026-12-10T24:00:00Z",
            "2026-12-10T21:04:05+0100", "2026-12-10T21:04:05+01", "2026-12-10T21:04:05+01:00:00", "2026-12-10T21:04:05+24:00",
            "2026-12-10T21:04:05+99:00", "2026-12-10T21:04:05+01:60", "2026-12-10T21:04:05+1:00", "2026-12-10T21:04:05+01:0",
            "2026-12-10T21:04:05Z+01:00", "2026-12-10T21:04:05Z ", " 2026-12-10T21:04:05Z", "2026-12-10T21:04:05 Z",
            "2026-1-1T1:2:3Z", "12026-01-01T00:00:00Z", "-2026-01-01T00:00:00Z", "２０２６-12-10T21:04:05Z",
            "2026-12-10T21:04:05UTC", "2026-12-10T21:04:05GMT",
        ]
        for text in refused + lenient {
            XCTAssertNil(Timestamp.parse(text), text)
        }
        XCTAssertNil(Timestamp.parse(nil))
    }
}

// MARK: - Search, contacts and keys

/// The contacts index, search, folding, keys and highlights against the code they replaced
/// (`LegacyRules.swift`), on generated address books with accents, ligatures, other scripts,
/// shared numbers, duplicate ids and every number form the key rules know.
final class SearchParityTests: XCTestCase {
    static let pieces = [
        "Anna", "anne", "Ånne", "de", "Vries", "van", "der", "Berg", "Jan-Anna", "Zoë", "Zoe\u{308}", "Élise", "ELISE", "Straße",
        "STRASSE", "Œuvre", "Æsop", "ĳsbrand", "IJsbrand", "İzmir", "ırmak", "Søren", "Þór", "Łukasz", "Ωmega", "Дмитрий", "李小龙",
        "😀", "O'Brien", "d'Artagnan", "123", "#1", "René", "Rene\u{301}", "Ⅻ", "ǅemal", "ﬁsh", "Σίσυφος", "ΣΑΣ", "ǰ", "ŉ", "Ÿ", "µ",
        "ſ", "\u{212A}elvin", "\u{212B}ngström", "Ğ", "ẞ", "Ǆ", "a.b", "(Work)", "–", "Mam", "Ŋ",
    ]
    static let separators = [" ", "  ", "\u{A0}", "\u{2003}", "\t", "\n", "-", " - ", ".", "\u{3000}", ""]
    static let subscribers = ["612345678", "612345679", "201234567", "101234567", "612884410", "687654321", "6123"]

    static func name(_ rng: inout SeededRandom) -> String {
        switch Int.random(in: 0..<40, using: &rng) {
        case 0: return ""
        case 1: return "  \u{A0}"
        default:
            var s = Int.random(in: 0..<12, using: &rng) == 0 ? " " : ""
            for i in 0..<Int.random(in: 1...4, using: &rng) {
                if i > 0 { s += separators.randomElement(using: &rng)! }
                s += pieces.randomElement(using: &rng)!
            }
            if Int.random(in: 0..<8, using: &rng) == 0 { s += " " }
            return s
        }
    }

    static func number(_ rng: inout SeededRandom) -> String {
        let d = subscribers.randomElement(using: &rng)!
        let spaced = d.enumerated().map { $0.offset > 0 && $0.offset % 4 == 0 ? " \($0.element)" : String($0.element) }.joined()
        let forms = [
            "0\(d)", "0\(spaced)", "+31 \(d)", "+31 (0)\(d)", "0031\(d)", "tel:+31\(d)", "TEL:0\(d)", "+310\(d)", "0\(d) ext 12",
            "0\(d),1", "0\(d);p2", "0\(d)x3", "\u{200E}+31 \(spaced)\u{200F}", "06-\(d.dropFirst())", "0\(d.prefix(3))\u{2011}\(d.dropFirst(3))",
            "+44 20 7946 0958", "+1 (555) 010-9999", "+49 151 12345678", "112", "*21#", "", "   ", "abc", "06１２３", "00", "+", "0", "12",
            "1234567890123456", "123456789012345", "+31", "0031", "Odido", "\u{FEFF}0\(d)", "0\(d)\u{3000}",
        ]
        return forms.randomElement(using: &rng)!
    }

    static func cards(_ rng: inout SeededRandom, count: Int) -> [ContactCard] {
        (0..<count).map { _ in
            let phones = (0..<Int.random(in: 0...4, using: &rng)).map { _ in
                ContactPhone(number(&rng), label: [nil, "Mobile", "Work", "Home"].randomElement(using: &rng)!)
            }
            let n = name(&rng)
            return ContactCard(
                id: "c\(Int.random(in: 0..<(count + count / 8 + 1), using: &rng))", name: n,
                givenName: Bool.random(using: &rng) ? n.split(separator: " ").first.map(String.init) : nil,
                starred: Int.random(in: 0..<5, using: &rng) == 0, phones: phones, hasPhoto: Bool.random(using: &rng)
            )
        }
    }

    static func queries(_ rng: inout SeededRandom) -> [String] {
        var q = [
            "", " ", "a", "an", "AN", "ån", "de v", "de  v", "vries", "jan-a", "-anna", "zoe", "zoë", "ss", "strasse", "straße", "ae",
            "oe", "ij", "i", "ı", "iz", "th", "l", "o'b", "'", "#", "1", "12", "123", "06", "0612", "31612", "612", "0031", "+316",
            "06 12", "06-1234", "00316", "0201", "20123", "9999", "an 06", "😀", "李", "дм", "σ", "ς", "k", "fi", "ﬁ", "µ", "μ", "ſ",
            "s", "ǆ", "Ǆ", "\u{301}", "e\u{301}", "rené", "mam", "z", "zz", "zzz", "1012", "+44", "4420",
        ]
        for _ in 0..<12 {
            let piece = pieces.randomElement(using: &rng)!
            q.append(String(piece.prefix(Int.random(in: 1...3, using: &rng))))
            let d = subscribers.randomElement(using: &rng)!
            let from = Int.random(in: 0..<(d.count - 1), using: &rng)
            let digits = String(d.dropFirst(from).prefix(Int.random(in: 2...5, using: &rng)))
            q.append([digits, "0" + digits, "31" + digits, "00" + digits].randomElement(using: &rng)!)
        }
        return q
    }

    func testFoldMatchesForEveryScalarOfTheBMP() {
        for v in UInt32(0)..<0x1_0000 {
            guard let r = Unicode.Scalar(v) else { continue }
            let s = String(Character(r))
            XCTAssertEqual(SearchFold.fold(s), LegacyFold.fold(s), "U+\(String(v, radix: 16))")
            XCTAssertEqual(SearchFold.wordValue(v), LegacyFold.wordScalar(r), "U+\(String(v, radix: 16))")
        }
    }

    func testFoldAndKeyMatchOnGeneratedText() {
        var rng = SeededRandom(17)
        let ranges: [ClosedRange<UInt32>] = [
            0x00...0x7F, 0x80...0xFF, 0x100...0x17F, 0x180...0x24F, 0x300...0x36F, 0x370...0x3FF, 0x400...0x4FF, 0x1E00...0x1EFF,
            0x2000...0x206F, 0x2100...0x214F, 0x3000...0x3003, 0x4E00...0x4E20, 0xFB00...0xFB06, 0xFF00...0xFF5E, 0x1F600...0x1F64F,
        ]
        let keyChars = Array("0123456789+ -().//tel:TELextEXTxXpPwW,;#*a\u{A0}\u{2011}\u{200E}\u{FEFF}\u{2028}１٣".unicodeScalars)
        for _ in 0..<20_000 {
            var text = String.UnicodeScalarView()
            for _ in 0..<Int.random(in: 0...16, using: &rng) {
                let range = ranges.randomElement(using: &rng)!
                if let r = Unicode.Scalar(UInt32.random(in: range, using: &rng)) { text.append(r) }
            }
            let s = String(text)
            XCTAssertEqual(SearchFold.fold(s), LegacyFold.fold(s), s.debugDescription)
            XCTAssertEqual(ContactPerson.section(of: s), LegacyNames.section(of: s), s.debugDescription)

            var raw = String.UnicodeScalarView()
            for _ in 0..<Int.random(in: 0...20, using: &rng) { raw.append(keyChars.randomElement(using: &rng)!) }
            let k = String(raw)
            XCTAssertEqual(ContactNumber.key(k), LegacyKey.key(k), k.debugDescription)
        }
        for _ in 0..<5_000 {
            let n = Self.number(&rng)
            XCTAssertEqual(ContactNumber.key(n), LegacyKey.key(n), n.debugDescription)
        }
    }

    func testNameNumberAndHighlightRulesMatch() {
        var rng = SeededRandom(29)
        let queries = Self.queries(&rng)
        for _ in 0..<600 {
            let name = Self.name(&rng)
            let number = Self.number(&rng)
            let key = ContactNumber.key(number) ?? number
            for q in queries {
                XCTAssertEqual(ContactSearch.searchName(q, name), LegacySearch.searchName(q, name), "\(q.debugDescription) in \(name.debugDescription)")
                XCTAssertEqual(ContactSearch.searchNumber(q, key), LegacySearch.searchNumber(q, key), "\(q.debugDescription) in \(key)")
                XCTAssertEqual(ContactSearch.find(q, name: name, number: number), LegacySearch.find(q, name: name, number: number), q)
                XCTAssertEqual(
                    ContactSearch.highlight(q, in: name, isNumber: false), LegacySearch.nameRange(q, in: name),
                    "\(q.debugDescription) in \(name.debugDescription)"
                )
            }
        }
    }

    func testIndexAndSearchMatchOnGeneratedAddressBooks() {
        var rng = SeededRandom(4)
        var compared = 0
        for round in 0..<12 {
            let cards = Self.cards(&rng, count: [0, 1, 3, 20, 60, 150][round % 6])
            let legacy = LegacyNames(cards)
            let indexed = ContactNames(cards)
            XCTAssertEqual(ContactNames(cards), indexed, "built again, the index holds the same")
            for names in [indexed] {
                XCTAssertEqual(names.people, legacy.people, "round \(round)")
                XCTAssertEqual(names.count, legacy.count)
                XCTAssertEqual(names.isEmpty, legacy.count == 0)
                for p in names.people { XCTAssertEqual(p.section, LegacyNames.section(of: p.name)) }
                // The sections cover the list in order.
                var at = 0
                for s in names.sections {
                    XCTAssertEqual(s.range.lowerBound, at)
                    XCTAssertTrue(names.people[s.range].allSatisfy { $0.section == s.letter })
                    at = s.range.upperBound
                }
                XCTAssertEqual(at, names.people.count)
                XCTAssertEqual(Set(names.sections.map(\.letter)).count, names.sections.count)
                for c in cards {
                    XCTAssertEqual(names.person(id: c.id), legacy.person(id: c.id))
                    for p in c.phones {
                        XCTAssertEqual(names.match(p.number), legacy.match(p.number), p.number)
                        XCTAssertEqual(names.person(for: p.number), legacy.person(for: p.number), p.number)
                    }
                }
            }

            let favourites = (0..<Int.random(in: 0...6, using: &rng)).map { _ in Self.number(&rng) }
            let recent = (0..<Int.random(in: 0...15, using: &rng)).map { i in
                RecentNumber(number: Self.number(&rng), at: Date(timeIntervalSince1970: 1_796_936_400 - Double(i * 60)))
            }
            for q in Self.queries(&rng) {
                for byName in [true, false] {
                    for perNumber in [true, false] {
                        let want = LegacySearch.search(q, favourites: favourites, names: legacy, recent: recent, byName: byName, perNumber: perNumber)
                        for names in [indexed] {
                            let got = ContactSearch.search(q, favourites: favourites, names: names, recent: recent, byName: byName, perNumber: perNumber)
                            XCTAssertEqual(got, want, "round \(round) \(q.debugDescription) byName \(byName) perNumber \(perNumber)")
                            for limit in [0, 1, 3, 8] {
                                let first = ContactSearch.search(
                                    q, favourites: favourites, names: names, recent: recent, byName: byName, perNumber: perNumber, limit: limit
                                )
                                XCTAssertEqual(first, Array(want.prefix(limit)), "limit \(limit)")
                            }
                        }
                        compared += 1
                    }
                }
            }
        }
        XCTAssertGreaterThan(compared, 500)
    }

    func testEqualityFollowsTheContent() {
        let cards = [ContactCard(id: "a", name: "Anna", phones: [ContactPhone("0612345678")])]
        let a = ContactNames(cards), b = ContactNames(cards)
        XCTAssertNotEqual(a.revision, b.revision)
        XCTAssertEqual(a, b)
        XCTAssertNotEqual(a, ContactNames(cards + [ContactCard(id: "b", name: "Bram", phones: [ContactPhone("0612345679")])]))
        XCTAssertNotEqual(a, ContactNames([ContactCard(id: "a", name: "Anna", phones: [ContactPhone("0612345678", label: "Work")])]))
        XCTAssertEqual(ContactNames([]), ContactNames.none)
        XCTAssertEqual(ContactNames.none.revision, 0)
        // A renamed person moves section with the name.
        var p = a.people[0]
        p.name = "Zoë"
        XCTAssertEqual(p.section, "Z")
    }

    func testRecentNumbersMatch() throws {
        var rng = SeededRandom(91)
        let stamps = (0..<12).map { Timestamp.format(Date(timeIntervalSince1970: 1_796_936_400 - Double($0 * 3600))) }
        for _ in 0..<200 {
            let history = (0..<Int.random(in: 0...30, using: &rng)).map { i -> HistoryEntry in
                let n: String? = Int.random(in: 0..<6, using: &rng) == 0 ? nil : Self.number(&rng)
                let start = stamps.randomElement(using: &rng)!
                return HistoryEntry(
                    callId: "h\(i)", direction: "inbound", outcome: "missed", endReason: "caller_cancelled", device: nil, handledBy: nil,
                    remote: RemoteParty(number: n, presentation: n == nil ? "restricted" : "allowed"), startedAt: start, answeredAt: nil, endedAt: start
                )
            }
            let messages = (0..<Int.random(in: 0...30, using: &rng)).map { i in
                let at = stamps.randomElement(using: &rng)!
                return SMSMessage(
                    messageId: "m\(i)", direction: "inbound", status: "received", peer: Self.number(&rng), body: "Hi", createdAt: at, updatedAt: at
                )
            }
            XCTAssertEqual(
                ContactSearch.recentNumbers(history: history, messages: messages), LegacySearch.recentNumbers(history: history, messages: messages)
            )
        }
    }
}

// MARK: - Deleted items

/// `DeleteBook`'s indexes against walking the lists, and the file it keeps.
@MainActor
final class DeleteBookParityTests: XCTestCase {
    func testIndexesAnswerAsTheListsDo() {
        var rng = SeededRandom(1000)
        let peers = (0..<20).map { "+316\(10_000_000 + $0)" }
        let base = Date(timeIntervalSince1970: 1_796_936_400)
        func ids(_ prefix: String) -> [String] {
            (0..<Int.random(in: 0...60, using: &rng)).map { _ in "\(prefix)\(Int.random(in: 0..<1_500, using: &rng))" }
        }
        func conversation() -> DeletedConversation {
            DeletedConversation(peer: peers.randomElement(using: &rng)!, upTo: base.addingTimeInterval(Double(Int.random(in: -50...50, using: &rng) * 60)))
        }
        // Conversations come only from files of earlier versions, which deleted by number:
        // those waiting to be sent are read as hidden here.
        var file = DeletedItems()
        file.pendingConversations = (0..<8).map { _ in conversation() }
        file.hiddenConversations = (0..<8).map { _ in conversation() }
        let store = MemoryDeletedStore(file)
        let book = DeleteBook(store: store)
        var legacy = LegacyDeletes()
        legacy.items.hiddenConversations = file.hiddenConversations
        for c in file.pendingConversations where !legacy.items.hiddenConversations.contains(c) { legacy.items.hiddenConversations.append(c) }
        XCTAssertEqual(book.items, legacy.items)
        XCTAssertEqual(store.load(), legacy.items, "the file is written without them waiting")
        func message() -> SMSEntry {
            let at = Timestamp.format(base.addingTimeInterval(Double(Int.random(in: -60...60, using: &rng) * 60)))
            return SMSEntry(SMSMessage(
                messageId: "m\(Int.random(in: 0..<1_500, using: &rng))", direction: "inbound", status: "received",
                peer: peers.randomElement(using: &rng)!, body: "Hi", createdAt: at, updatedAt: at
            ))
        }
        for step in 0..<1_500 {
            switch Int.random(in: 0..<7, using: &rng) {
            case 0: let v = ids("c"); book.deleteCalls(v); legacy.deleteCalls(v)
            case 1: let v = ids("c"); book.settleCalls(v); legacy.settleCalls(v)
            case 2: let v = Set(ids("c") + ids("c") + ids("c")); book.pruneCalls(listed: v); legacy.pruneCalls(listed: v)
            case 3: let v = ids("m"); book.deleteMessages(v); legacy.deleteMessages(v)
            case 4: let v = ids("m"); book.settleMessages(v); legacy.settleMessages(v)
            case 5: let v = ids("m"); book.deleteMessages(v); legacy.deleteMessages(v)
            default:
                let listed = (0..<Int.random(in: 0...200, using: &rng)).map { _ in message() }
                book.pruneMessages(listed: listed, before: book.items)
                legacy.pruneMessages(listed: listed)
            }
            XCTAssertEqual(book.items, legacy.items, "step \(step)")
            for _ in 0..<20 {
                let call = "c\(Int.random(in: 0..<1_500, using: &rng))"
                XCTAssertEqual(book.hides(call: call), legacy.hides(call: call), call)
                let m = message()
                XCTAssertEqual(book.hides(m.message, createdAt: m.createdAt), legacy.hides(m.message, createdAt: m.createdAt))
            }
        }
        XCTAssertLessThanOrEqual(book.items.pendingCalls.count, DeletedItems.cap)
        // The store holds what the book holds, and a new book reads it back the same.
        XCTAssertEqual(store.load() ?? DeletedItems(), book.items)
        XCTAssertEqual(DeleteBook(store: store).items, book.items)
    }

    /// The file is written exactly as the first versions wrote it (synthesized camelCase keys
    /// that `LinkJSON` turned into snake_case), and those files still read.
    func testFileFormatIsUnchanged() throws {
        struct OldConversation: Codable { var peer: String; var upTo: Date }
        struct OldItems: Codable {
            var pendingCalls: [String]
            var pendingMessages: [String]
            var pendingConversations: [OldConversation]
            var hiddenCalls: [String]
            var hiddenMessages: [String]
            var hiddenConversations: [OldConversation]
        }
        let old = JSONEncoder()
        old.keyEncodingStrategy = .convertToSnakeCase
        old.outputFormatting = [.sortedKeys]
        let upTo = Date(timeIntervalSinceReferenceDate: 818_629_200.5)
        let oldItems = OldItems(
            pendingCalls: ["c1", "c2"], pendingMessages: ["m1"], pendingConversations: [OldConversation(peer: "+31612345678", upTo: upTo)],
            hiddenCalls: [], hiddenMessages: ["m2", "m3"], hiddenConversations: [OldConversation(peer: "+31201234567", upTo: upTo)]
        )
        var items = DeletedItems()
        items.pendingCalls = ["c1", "c2"]
        items.pendingMessages = ["m1"]
        items.pendingConversations = [DeletedConversation(peer: "+31612345678", upTo: upTo)]
        items.hiddenMessages = ["m2", "m3"]
        items.hiddenConversations = [DeletedConversation(peer: "+31201234567", upTo: upTo)]

        let written = try old.encode(oldItems)
        XCTAssertEqual(String(decoding: try LinkJSON.encode(items), as: UTF8.self), String(decoding: written, as: UTF8.self))
        XCTAssertEqual(
            String(decoding: written, as: UTF8.self),
            #"{"hidden_calls":[],"hidden_conversations":[{"peer":"+31201234567","up_to":818629200.5}],"hidden_messages":["m2","m3"],"#
                + #""pending_calls":["c1","c2"],"pending_conversations":[{"peer":"+31612345678","up_to":818629200.5}],"pending_messages":["m1"]}"#
        )
        XCTAssertEqual(try LinkJSON.decode(DeletedItems.self, from: written), items)
        // A file from before a list existed reads as empty lists.
        XCTAssertEqual(try LinkJSON.decode(DeletedItems.self, from: Data(#"{"pending_calls":["c1"]}"#.utf8)).pendingCalls, ["c1"])
    }
}

/// The event stream's lines split chunk by chunk match the byte-by-byte splitter, for
/// any way the network cuts the bytes (lines across chunks, `\r\n` cut in two, empty
/// lines, UTF-8 cut mid-character, a chunk without a newline).
final class LineSplitterParityTests: XCTestCase {
    func testChunksSplitAsBytesDo() {
        var rng = SeededRandom(77)
        let alphabet: [UInt8] = Array("ab: {}\"".utf8) + [0x0A, 0x0A, 0x0D, 0x0D, 0xC3, 0xA9, 0xE2, 0x82, 0xAC, 0x00]
        for _ in 0..<3000 {
            let length = Int.random(in: 0...120, using: &rng)
            let bytes = (0..<length).map { _ in alphabet[Int.random(in: 0..<alphabet.count, using: &rng)] }
            var byByte = LineSplitter()
            let expected = bytes.compactMap { byByte.feed($0) }
            var byChunk = LineSplitter()
            var got: [String] = []
            var i = 0
            while i < bytes.count {
                let n = Int.random(in: 0...min(17, bytes.count - i), using: &rng)
                got += byChunk.feed(Data(bytes[i..<(i + n)]))
                i += n
            }
            XCTAssertEqual(got, expected, "\(bytes)")
            // What stays buffered is the same too: one more newline ends it alike.
            XCTAssertEqual(byChunk.feed(Data([0x0A])), [byByte.feed(0x0A)!])
        }
    }

    func testOneChunk() {
        var s = LineSplitter()
        XCTAssertEqual(s.feed(Data("id: 1\nevent: hello\ndata: {}\n\n: ping\n\r\npart".utf8)), ["id: 1", "event: hello", "data: {}", "", ": ping", ""])
        XCTAssertEqual(s.feed(Data("ial\r".utf8)), [])
        XCTAssertEqual(s.feed(Data("\n".utf8)), ["partial"])
        XCTAssertEqual(s.feed(Data()), [])
    }
}

/// The key read from slices matches the copying reader for the sample certificates, every
/// cut of them, and damaged ones.
final class PinsParityTests: XCTestCase {
    func testSlicesReadAsCopiesDid() throws {
        var rng = SeededRandom(4242)
        for sample in CertificateSamples.all {
            let der = try XCTUnwrap(Data(base64Encoded: sample.certificate).map { [UInt8]($0) })
            XCTAssertEqual(Pins.subjectPublicKeyInfo(certificateDER: der).map { Data($0).base64EncodedString() }, sample.spki)
            for n in 0...der.count {
                let cut = Array(der.prefix(n))
                XCTAssertEqual(Pins.subjectPublicKeyInfo(certificateDER: cut), LegacyPins.subjectPublicKeyInfo(certificateDER: cut), "cut at \(n)")
            }
            for _ in 0..<2000 {
                var damaged = der
                for _ in 0..<Int.random(in: 1...3, using: &rng) {
                    damaged[Int.random(in: 0..<min(damaged.count, 400), using: &rng)] = UInt8.random(in: 0...255, using: &rng)
                }
                XCTAssertEqual(Pins.subjectPublicKeyInfo(certificateDER: damaged), LegacyPins.subjectPublicKeyInfo(certificateDER: damaged))
            }
        }
        XCTAssertNil(Pins.subjectPublicKeyInfo(certificateDER: []))
    }
}
