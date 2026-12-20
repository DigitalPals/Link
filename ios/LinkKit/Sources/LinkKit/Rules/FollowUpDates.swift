import Foundation

/// A date and time on the phone's own clock, as a summary states it.
public struct LocalDateTime: Sendable, Equatable, Hashable, CustomStringConvertible {
    public var year: Int
    public var month: Int
    public var day: Int
    public var hour: Int
    public var minute: Int

    public init(year: Int, month: Int, day: Int, hour: Int, minute: Int) {
        self.year = year
        self.month = month
        self.day = day
        self.hour = hour
        self.minute = minute
    }

    /// "2030-03-18T14:30", as server/callsvc/contract/testdata/ai_follow_up.json writes it.
    public var description: String {
        "\(FollowUpRules.pad(year, 4))-\(FollowUpRules.pad(month))-\(FollowUpRules.pad(day))T\(FollowUpRules.pad(hour)):\(FollowUpRules.pad(minute))"
    }

    /// The date and time `date` shows in `zone`, to the minute.
    public init(_ date: Date, in zone: TimeZone) {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = zone
        let c = cal.dateComponents([.year, .month, .day, .hour, .minute], from: date)
        self.init(year: c.year ?? 0, month: c.month ?? 0, day: c.day ?? 0, hour: c.hour ?? 0, minute: c.minute ?? 0)
    }

    /// The moment in `zone`; nil when there isn't exactly one: the date doesn't exist, or the
    /// clocks skip that time or pass it twice (`moments`). Never a guess between two.
    public func date(in zone: TimeZone) -> Date? {
        let m = moments(in: zone)
        return m.count == 1 ? m[0] : nil
    }

    /// Every moment in `zone` with this date and time, earliest first: none when the date doesn't
    /// exist or the clocks go forward over it (02:30 on 31 March 2030 in Amsterdam), two when they
    /// go back over it (02:30 on 27 October 2030).
    public func moments(in zone: TimeZone) -> [Date] {
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = TimeZone(identifier: "UTC")!
        // The date and time as if on UTC's clock, checked so that 31 February doesn't roll over.
        guard let wall = utc.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute)) else { return [] }
        let back = utc.dateComponents([.year, .month, .day, .hour, .minute], from: wall)
        guard back.year == year, back.month == month, back.day == day, back.hour == hour, back.minute == minute else { return [] }
        // The zone's offsets a day either side include both of any clock change near it; each
        // offset gives a moment only when the zone has that offset then.
        let offsets = Set([-86_400.0, 0, 86_400].map { zone.secondsFromGMT(for: wall.addingTimeInterval($0)) })
        return offsets.compactMap { offset -> Date? in
            let moment = wall.addingTimeInterval(TimeInterval(-offset))
            return zone.secondsFromGMT(for: moment) == offset ? moment : nil
        }
        .sorted()
    }
}

/// Why a date a summary mentions isn't used: the sheet says so and the person sets it.
public enum DateDoubt: String, Sendable, CaseIterable {
    /// "geannuleerd", "afgezegd", "gaat niet door", "cancelled", "postponed", …
    case cancelled
    /// "misschien", "onder voorbehoud", "(?)", "maybe", "to be confirmed", "around", …
    case tentative
    /// "Geen afspraak op …", "No appointment on …", "De afspraak is niet …".
    case negated
    /// 31 February, 25:00, or a time the clocks skip (at the start or the end).
    case invalid
    /// A time the clocks pass twice when they go back (at the start or the end): which one is meant?
    case repeated
    /// Two dates or two times, "18 of 19 maart", a weekday that isn't the date's, or a date
    /// beside another day ("… of morgen", "… of dinsdag").
    case conflicting
    /// 03-04-2030 (3 April or 4 March), "3 uur" without morning or afternoon, "11 uur 's
    /// nachts" (11:00 or 23:00), or "12 uur 's avonds" (noon or midnight).
    case ambiguous
    case noYear
    case past
    case noTime
    /// "morgen", "zondag", "next week": the day of the call, not of reading it.
    case relative
    case noDate
}

/// What a summary says about when.
public enum Appointment: Sendable, Equatable {
    /// One date and one time (and maybe an end), stated outright and still to come.
    case at(LocalDateTime, end: LocalDateTime?)
    case doubt(DateDoubt)
    /// Nothing about a date or a time.
    case none

    public var local: LocalDateTime? {
        if case .at(let l, _) = self { return l }
        return nil
    }
}

extension FollowUpRules {
    /// The appointment a summary states, read without guessing (Dutch and English): a date with
    /// its day, month and year (“18 maart 2030”, “March 18th, 2030”, “2030-03-18”, “18-03-2030”
    /// when only one reading works) and a time on the 24-hour clock (“14:30”, “14.30 uur”,
    /// “14 uur”, “14u30”) or with am/pm or “'s middags”. A bare hour from 1 to 12 or a single-digit
    /// hour from 1 to 7 with minutes needs a part of the day. At night (“11 uur 's nachts”, “at 11:00 at night”) so does any hour from 1 to
    /// 12; 12 in the evening (“12 uur 's avonds”) is noon or midnight. A part of the day just
    /// before the time counts when none follows it (“'s avonds om 8 uur” is 20:00). A range
    /// (“14:00–15:30”, “van 14:00 tot 15:30”) gives the end. Anything that makes
    /// it uncertain (cancelled, tentative, negated, two dates or times, a date beside another day
    /// such as “of morgen” or “of dinsdag”, a day that doesn't exist or has passed, a start or
    /// end the clocks skip or pass twice, no year, no time, only “morgen” or a weekday) is a
    /// doubt, never a guess. `now` and `zone` are the phone's.
    public static func appointment(in summary: String, now: Date, zone: TimeZone) -> Appointment {
        var reader = SummaryReader(summary)
        reader.read()
        return reader.verdict(now: now, zone: zone)
    }

    static func pad(_ n: Int, _ width: Int = 2) -> String {
        let s = String(n)
        return s.count >= width ? s : String(repeating: "0", count: width - s.count) + s
    }
}

// MARK: - Reading

/// The words, numbers and marks of a summary, lower case, and what each was read as.
struct SummaryReader {
    enum Kind { case word, number, mark }

    struct Token {
        var kind: Kind
        var text: String
        /// Whitespace before it: "14 uur" is spaced, "14u" isn't.
        var spaced: Bool
    }

    struct FoundDate {
        var year: Int?
        var month: Int
        var day: Int
        var doubt: DateDoubt?
    }

    struct FoundTime {
        var hour: Int
        var minute: Int
        var end: (hour: Int, minute: Int)?
        var doubt: DateDoubt?
    }

    var tokens: [Token]
    var used: [Bool]
    var dates: [FoundDate] = []
    var times: [FoundTime] = []

    init(_ text: String) {
        tokens = Self.tokenize(text)
        used = Array(repeating: false, count: tokens.count)
    }

    // MARK: Words

    static let months: [String: Int] = [
        "januari": 1, "februari": 2, "maart": 3, "april": 4, "mei": 5, "juni": 6, "juli": 7, "augustus": 8, "september": 9, "oktober": 10,
        "november": 11, "december": 12,
        "january": 1, "february": 2, "march": 3, "may": 5, "june": 6, "july": 7, "august": 8, "october": 10,
        "jan": 1, "feb": 2, "mrt": 3, "mar": 3, "apr": 4, "jun": 6, "jul": 7, "aug": 8, "sep": 9, "sept": 9, "okt": 10, "oct": 10, "nov": 11, "dec": 12,
    ]
    /// Gregorian weekday numbers (1 is Sunday).
    static let weekdays: [String: Int] = [
        "zondag": 1, "maandag": 2, "dinsdag": 3, "woensdag": 4, "donderdag": 5, "vrijdag": 6, "zaterdag": 7,
        "sunday": 1, "monday": 2, "tuesday": 3, "wednesday": 4, "thursday": 5, "friday": 6, "saturday": 7,
    ]
    static let ordinals: Set<String> = ["st", "nd", "rd", "th", "e", "ste", "de"]
    static let hourUnits: Set<String> = ["uur", "u", "h"]
    static let afternoon: Set<String> = ["pm", "middags", "middag", "avonds", "avond", "afternoon", "evening"]
    static let morning: Set<String> = ["am", "ochtends", "ochtend", "morgens", "morning"]
    /// Only explicit am/pm or a midday phrase settles 12.
    static let unclearTwelve: Set<String> = ["avonds", "avond", "evening", "ochtends", "ochtend", "morgens", "morning"]
    /// The parts of the day a time can follow, in words ("'s avonds om 8 uur"); am and pm come after it.
    static let dayparts: Set<String> = ["middags", "middag", "avonds", "avond", "afternoon", "evening", "ochtends", "ochtend", "morgens", "morning"]
    /// Between a part of the day and the time it is said before: "'s avonds om 8 uur", "in the evening at 8:00".
    static let beforeLeads: Set<String> = ["om", "at", "vanaf", "from", "van"]
    /// The night after a time: "'s nachts", "in de nacht", "at night", "in the night".
    static let nights: [[String]] = [["s", "nachts"], ["nachts"], ["in", "de", "nacht"], ["at", "night"], ["in", "the", "night"]]
    /// Words before "14.30" that make it a time rather than a number.
    static let timeLeads: Set<String> = ["om", "at", "vanaf", "from", "tot", "until", "till", "rond", "around", "omstreeks", "van", "tussen", "between"]
    static let rangeWords: Set<String> = ["tot", "to", "until", "till"]
    static let relative: Set<String> = [
        "morgen", "overmorgen", "morgenochtend", "morgenmiddag", "morgenavond", "vanavond", "vanmiddag", "vanochtend", "tomorrow", "tonight",
    ]
    /// Days of their own beside a date: "18 maart 2030 om 14:30 of morgen" is two days.
    static let otherDays: Set<String> = [
        "morgen", "overmorgen", "morgenochtend", "morgenmiddag", "morgenavond", "vandaag", "vanavond", "vannacht", "tomorrow", "today", "tonight",
    ]
    /// "Geen afspraak", "no appointment", "without a meeting".
    static let negators: Set<String> = ["geen", "no", "zonder", "without"]
    static let appointments: Set<String> = ["afspraak", "afspraken", "appointment", "appointments", "meeting", "meetings"]
    /// After "afspraak": "de afspraak is niet …", "the appointment isn't …" ("isn't" reads as "isnt").
    static let negations: Set<String> = ["niet", "not", "isnt", "wasnt", "wont"]
    static let cancelled: Set<String> = [
        "geannuleerd", "annuleren", "annuleert", "annuleerde", "annulering", "afgezegd", "afzeggen", "afgelast", "vervalt", "vervallen",
        "uitgesteld", "cancelled", "canceled", "cancel", "cancels", "cancellation", "postponed",
    ]
    static let tentative: Set<String> = [
        "misschien", "mogelijk", "eventueel", "waarschijnlijk", "wellicht", "voorlopig", "voorbehoud", "onzeker", "onbevestigd", "ongeveer",
        "rond", "omstreeks", "circa", "ca", "maybe", "perhaps", "possibly", "probably", "tentative", "tentatively", "unconfirmed", "tbc",
        "tbd", "unsure", "uncertain", "around", "approximately", "roughly", "might", "may",
    ]

    // MARK: Tokens

    static func tokenize(_ text: String) -> [Token] {
        let chars = Array(text.lowercased())
        var out: [Token] = []
        var i = 0
        var spaced = true
        func isDigit(_ c: Character) -> Bool { c.isASCII && c.isNumber }
        while i < chars.count {
            let c = chars[i]
            if c == "\n" {
                out.append(Token(kind: .mark, text: "\n", spaced: spaced))
                spaced = true
                i += 1
            } else if c.isWhitespace {
                spaced = true
                i += 1
            } else if isDigit(c) {
                // Digits, joined by : . / - when a digit follows: "14:30", "2030-03-18".
                var text = ""
                while i < chars.count {
                    if isDigit(chars[i]) {
                        text.append(chars[i])
                    } else if ":./-".contains(chars[i]), i + 1 < chars.count, isDigit(chars[i + 1]) {
                        text.append(chars[i])
                    } else {
                        break
                    }
                    i += 1
                }
                out.append(Token(kind: .number, text: text, spaced: spaced))
                spaced = false
            } else if c.isLetter {
                var text = ""
                while i < chars.count, chars[i].isLetter {
                    text.append(chars[i])
                    i += 1
                }
                // "a.m." and "p.m." as one word.
                if text == "a" || text == "p", i + 1 < chars.count, chars[i] == ".", chars[i + 1] == "m" {
                    text += "m"
                    i += 2
                    if i < chars.count, chars[i] == "." { i += 1 }
                }
                out.append(Token(kind: .word, text: text, spaced: spaced))
                spaced = false
            } else {
                out.append(Token(kind: .mark, text: String(c), spaced: spaced))
                spaced = false
                i += 1
            }
        }
        return out
    }

    func word(_ i: Int) -> String? {
        i >= 0 && i < tokens.count && tokens[i].kind == .word ? tokens[i].text : nil
    }

    func mark(_ i: Int) -> String? {
        i >= 0 && i < tokens.count && tokens[i].kind == .mark ? tokens[i].text : nil
    }

    /// A number of one or two digits ("18", "07").
    func small(_ i: Int) -> (value: Int, digits: Int)? {
        guard i >= 0, i < tokens.count, !used[i], tokens[i].kind == .number else { return nil }
        let t = tokens[i].text
        guard (1...2).contains(t.count), t.allSatisfy(\.isNumber), let n = Int(t) else { return nil }
        return (n, t.count)
    }

    func year(_ i: Int) -> Int? {
        guard i >= 0, i < tokens.count, !used[i], tokens[i].kind == .number else { return nil }
        let t = tokens[i].text
        guard t.count == 4, t.allSatisfy(\.isNumber) else { return nil }
        return Int(t)
    }

    // MARK: Read

    mutating func read() {
        // Whole tokens first ("2030-03-18", "14:30"), then hours with a unit ("14 uur"), then
        // dates with a day before the month, then a month before the day.
        for i in tokens.indices where !used[i] && tokens[i].kind == .number { readNumber(i) }
        for i in tokens.indices where !used[i] && tokens[i].kind == .number { readHour(i) }
        for i in tokens.indices where !used[i] && tokens[i].kind == .number { readDayMonth(i) }
        for i in tokens.indices where !used[i] && tokens[i].kind == .word { readMonthDay(i) }
    }

    /// A date or time in one token.
    mutating func readNumber(_ i: Int) {
        let t = tokens[i].text
        var parts: [String] = []
        var seps: [Character] = []
        var current = ""
        for ch in t {
            if ch.isNumber {
                current.append(ch)
            } else {
                parts.append(current)
                seps.append(ch)
                current = ""
            }
        }
        parts.append(current)
        let n = parts.compactMap { Int($0) }
        guard n.count == parts.count else { return }

        if parts.count == 3, seps == ["-", "-"], parts[0].count == 4, (1...2).contains(parts[1].count), (1...2).contains(parts[2].count) {
            used[i] = true
            addDate(year: n[0], month: n[1], day: n[2], at: i)
        } else if parts.count == 3, seps[0] == seps[1], "-/.".contains(seps[0]), (1...2).contains(parts[0].count),
                  (1...2).contains(parts[1].count), parts[2].count == 4 {
            used[i] = true
            let (a, b) = (n[0], n[1])
            if a == b || (a > 12 && b <= 12) {
                addDate(year: n[2], month: b, day: a, at: i)
            } else if b > 12 && a <= 12 {
                addDate(year: n[2], month: a, day: b, at: i)
            } else if a > 12 && b > 12 {
                dates.append(FoundDate(year: n[2], month: 1, day: 1, doubt: .invalid))
            } else {
                dates.append(FoundDate(year: n[2], month: a, day: b, doubt: .ambiguous))
            }
        } else if parts.count == 2, ":.".contains(seps[0]), (1...2).contains(parts[0].count), parts[1].count == 2 {
            // "14.30" is a time only after "om", "at", … or before "uur"; "14:30" always.
            if seps[0] == "." && !(word(i - 1).map(Self.timeLeads.contains) ?? false) && !(word(i + 1).map(Self.hourUnits.contains) ?? false) {
                return
            }
            used[i] = true
            readTime(hour: n[0], minute: n[1], digits: parts[0].count, from: i, after: i + 1)
        } else if parts.count == 4, ":.".contains(seps[0]), seps[1] == "-", ":.".contains(seps[2]), (1...2).contains(parts[0].count),
                  parts[1].count == 2, (1...2).contains(parts[2].count), parts[3].count == 2 {
            used[i] = true
            readTime(hour: n[0], minute: n[1], digits: parts[0].count, from: i, after: i + 1, end: (n[2], n[3], parts[2].count))
        }
    }

    /// "14 uur", "14u", "14u30", "2 pm", "2pm".
    mutating func readHour(_ i: Int) {
        guard let hour = small(i), let unit = word(i + 1) else { return }
        let (h, digits) = hour
        if Self.hourUnits.contains(unit) {
            var minute = 0
            var next = i + 2
            // "14u30": the minutes straight after the unit.
            if unit != "uur", !tokens[i + 1].spaced, i + 2 < tokens.count, !tokens[i + 2].spaced, let m = small(i + 2), m.digits == 2 {
                minute = m.value
                used[i + 2] = true
                next = i + 3
            } else if unit != "uur" && tokens[i + 1].spaced {
                return
            }
            used[i] = true
            used[i + 1] = true
            readTime(hour: h, minute: minute, digits: digits, from: i, after: next, bareHour: next == i + 2)
        } else if unit == "am" || unit == "pm" {
            used[i] = true
            readTime(hour: h, minute: 0, digits: digits, from: i, after: i + 1)
        }
    }

    /// The time read from token `start`, its morning or afternoon, and a range's end. A part of
    /// the day or the night before it counts only when none follows it, and a part of the day
    /// then only for 1 to 12 ("'s avonds om 20:00" is the 24-hour clock).
    mutating func readTime(hour: Int, minute: Int, digits: Int, from start: Int, after k: Int, bareHour: Bool = false, end given: (Int, Int, Int)? = nil) {
        var k = k
        if word(k) == "uur" || word(k) == "u" || word(k) == "h" {
            used[k] = true
            k += 1
        }
        var part = daypart(at: &k)
        var night = false
        if part == nil { night = self.night(at: &k) }
        if part == nil && !night, let lead = before(start) {
            if lead == "nacht" {
                night = true
            } else if (1...12).contains(hour) {
                part = lead
            }
        }
        var time = Self.time(hour: hour, minute: minute, digits: digits, part: part, night: night, bareHour: bareHour)
        var endTime: FoundTime?
        if let given {
            let endPart = daypart(at: &k)
            var endNight = false
            if endPart == nil { endNight = self.night(at: &k) }
            endTime = Self.time(hour: given.0, minute: given.1, digits: given.2, part: endPart, night: endNight)
        } else if let connector = rangeConnector(k), connector < tokens.count, tokens[connector].kind == .number, !used[connector] {
            // "14:00 tot 15:30", "14:00 – 15:30", "tussen 14:00 en 15:30".
            var probe = self
            let before = probe.times.count
            probe.readNumber(connector)
            if probe.times.count == before { probe.readHour(connector) }
            if probe.times.count == before + 1 {
                endTime = probe.times.removeLast()
                for j in k..<probe.used.count where probe.used[j] { used[j] = true }
                used[k] = true
            }
        }
        if let e = endTime {
            if e.doubt != nil {
                time.doubt = time.doubt ?? e.doubt
            } else if e.hour * 60 + e.minute > time.hour * 60 + time.minute {
                time.end = (e.hour, e.minute)
            } else {
                // A reversed range may cross midnight or lack a daypart. Ask before using it.
                time.doubt = time.doubt ?? .conflicting
            }
        }
        times.append(time)
    }

    /// Where a range's second time starts, after "tot", "to", "-", "–" or (after "tussen" or
    /// "between") "en" or "and".
    func rangeConnector(_ k: Int) -> Int? {
        if let w = word(k), Self.rangeWords.contains(w) { return k + 1 }
        if let m = mark(k), ["-", "–", "—"].contains(m) { return k + 1 }
        if let w = word(k), w == "en" || w == "and" {
            let leads = tokens[..<k].suffix(4).compactMap { $0.kind == .word ? $0.text : nil }
            if leads.contains("tussen") || leads.contains("between") { return k + 1 }
        }
        return nil
    }

    /// am/pm or "'s middags" after a time, its word; moves `k` past it.
    mutating func daypart(at k: inout Int) -> String? {
        var j = k
        while let m = mark(j), m == "'" || m == "’" { j += 1 }
        while let w = word(j), w == "s" || w == "in" || w == "the" { j += 1 }
        if word(j) == "de", word(j - 1) == "in", let part = word(j + 1), ["ochtend", "middag", "avond"].contains(part) { j += 1 }
        guard let w = word(j), Self.afternoon.contains(w) || Self.morning.contains(w) else { return nil }
        for x in k...j { used[x] = true }
        k = j + 1
        return w
    }

    /// "'s avonds om 8 uur", "in the evening at 8:00", "'s nachts om 11 uur": the part of the day
    /// or the night right before the time at token `i`, with om, at, vanaf, from or van between.
    /// Its word, or "nacht" for the night.
    func before(_ i: Int) -> String? {
        var j = i - 1
        if let w = word(j), Self.beforeLeads.contains(w) { j -= 1 }
        guard let w = word(j) else { return nil }
        if Self.dayparts.contains(w) { return w }
        if w == "nachts" || (w == "nacht" && word(j - 1) == "de" && word(j - 2) == "in") { return "nacht" }
        if w == "night" && (word(j - 1) == "at" || (word(j - 1) == "the" && word(j - 2) == "in")) { return "nacht" }
        return nil
    }

    /// "'s nachts", "in de nacht", "at night" or "in the night" after a time; moves `k` past it.
    mutating func night(at k: inout Int) -> Bool {
        var j = k
        while let m = mark(j), m == "'" || m == "’" { j += 1 }
        guard let phrase = Self.nights.first(where: { p in p.indices.allSatisfy { word(j + $0) == p[$0] } }) else { return false }
        for x in k..<(j + phrase.count) { used[x] = true }
        k = j + phrase.count
        return true
    }

    static func time(hour: Int, minute: Int, digits: Int, part: String?, night: Bool = false, bareHour: Bool = false) -> FoundTime {
        guard (0...59).contains(minute) else { return FoundTime(hour: 0, minute: 0, doubt: .invalid) }
        if let part {
            guard (1...12).contains(hour) else { return FoundTime(hour: 0, minute: 0, doubt: .invalid) }
            let pm = afternoon.contains(part)
            let h = pm ? (hour == 12 ? 12 : hour + 12) : (hour == 12 ? 0 : hour)
            // "12 uur 's avonds", "12:30 in the evening": noon, or the midnight after?
            return FoundTime(hour: h, minute: minute, doubt: hour == 12 && unclearTwelve.contains(part) ? .ambiguous : nil)
        }
        guard (0...23).contains(hour) else { return FoundTime(hour: 0, minute: 0, doubt: .invalid) }
        // "3:00" or "3 uur": morning or afternoon? Written "03:00", or 08:00 and later, it's the 24-hour clock.
        if digits == 1 && (1...7).contains(hour) { return FoundTime(hour: hour, minute: minute, doubt: .ambiguous) }
        // "11 uur" or "11 uur 's nachts": 11:00 or 23:00? "12 uur 's nachts": noon, or the midnight before or
        // after that day? A leading zero, 0 and 13 and later stay the 24-hour clock.
        if (night || bareHour) && (1...12).contains(hour) && !(digits == 2 && hour < 10) { return FoundTime(hour: hour, minute: minute, doubt: .ambiguous) }
        return FoundTime(hour: hour, minute: minute)
    }

    /// "18 maart 2030", "18th of March 2030", "maandag 18 mrt. 2030".
    mutating func readDayMonth(_ i: Int) {
        guard let day = small(i)?.value else { return }
        var k = i + 1
        if let w = word(k), Self.ordinals.contains(w), !tokens[k].spaced { k += 1 }
        if word(k) == "of" && word(k + 1).flatMap({ Self.months[$0] }) != nil { k += 1 }
        guard let w = word(k), let month = Self.months[w] else { return }
        var last = k
        if mark(k + 1) == "." && w.count <= 4 { last = k + 1 }
        var y: Int?
        var j = last + 1
        if mark(j) == "," { j += 1 }
        if let found = year(j) {
            y = found
            last = j
        }
        for x in i...last { used[x] = true }
        addDate(year: y, month: month, day: day, at: i)
    }

    /// "March 18, 2030", "Monday, March 18th 2030". "Jan" before a number is a name unless it
    /// has its full stop ("Jan. 18").
    mutating func readMonthDay(_ i: Int) {
        guard let w = word(i), let month = Self.months[w] else { return }
        var k = i + 1
        if mark(k) == "." && w.count <= 4 {
            k += 1
        } else if w == "jan" {
            return
        }
        guard let day = small(k)?.value else { return }
        var last = k
        if let o = word(k + 1), Self.ordinals.contains(o), !tokens[k + 1].spaced { last = k + 1 }
        var y: Int?
        var j = last + 1
        if mark(j) == "," { j += 1 }
        if let found = year(j) {
            y = found
            last = j
        }
        for x in i...last { used[x] = true }
        addDate(year: y, month: month, day: day, at: i)
    }

    /// A date starting at token `i`, checked against the calendar, a weekday just before it,
    /// and "18 of 19 maart" (another day offered).
    mutating func addDate(year: Int?, month: Int, day: Int, at i: Int) {
        guard (1...12).contains(month), day >= 1, day <= Self.days(month, year) else {
            dates.append(FoundDate(year: year, month: 1, day: 1, doubt: .invalid))
            return
        }
        var found = FoundDate(year: year, month: month, day: day)
        var b = i - 1
        if mark(b) == "," { b -= 1 }
        if word(b) == "the" || word(b) == "de" { b -= 1 }
        if let w = word(b), let weekday = Self.weekdays[w] {
            used[b] = true
            if let year, Self.weekday(year, month, day) != weekday { found.doubt = .conflicting }
        }
        // "18 of 19 maart", "18 or 19 March", "18 – 19 maart".
        if let w = word(i - 1) ?? mark(i - 1), ["of", "or", "tot", "to", "en", "and", "-", "–"].contains(w), small(i - 2) != nil {
            found.doubt = .conflicting
        }
        dates.append(found)
    }

    static func days(_ month: Int, _ year: Int?) -> Int {
        switch month {
        case 2:
            guard let y = year else { return 29 }
            return (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 ? 29 : 28
        case 4, 6, 9, 11: return 30
        default: return 31
        }
    }

    /// 1 is Sunday, as `weekdays`.
    static func weekday(_ year: Int, _ month: Int, _ day: Int) -> Int {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: "UTC")!
        guard let d = cal.date(from: DateComponents(year: year, month: month, day: day, hour: 12)) else { return 0 }
        return cal.component(.weekday, from: d)
    }

    // MARK: The verdict

    /// The words left over (not part of a date or time).
    var freeWords: [String] {
        tokens.indices.compactMap { !used[$0] && tokens[$0].kind == .word ? tokens[$0].text : nil }
    }

    func says(_ set: Set<String>) -> Bool {
        let w = freeWords
        return w.indices.contains { i in
            guard set.contains(w[i]) else { return false }
            // "zo snel mogelijk", "zoveel mogelijk": as soon or as much as possible, not maybe.
            if w[i] == "mogelijk" && ((i >= 2 && w[i - 2] == "zo") || (i >= 1 && w[i - 1] == "zoveel")) { return false }
            return true
        }
    }

    /// "gaat niet door", "zegt … af", "called off".
    var cancelledPhrase: Bool {
        let w = freeWords
        for (i, x) in w.enumerated() {
            if x == "door", i > 0, w[i - 1] == "niet" { return true }
            if x == "off", i > 0, w[i - 1] == "called" || w[i - 1] == "call" { return true }
            if x == "af", w[..<i].contains(where: { ["zegt", "zei", "zeggen", "zegde"].contains($0) }) { return true }
        }
        return false
    }

    /// "niet zeker", "not sure", "nog niet bevestigd", "to be confirmed", "?" anywhere.
    var tentativePhrase: Bool {
        if tokens.contains(where: { $0.kind == .mark && $0.text == "?" }) { return true }
        let w = freeWords
        for (i, x) in w.enumerated() {
            let before = w[max(0, i - 3)..<i]
            if (x == "zeker" || x == "sure") && i > 0 && ["niet", "not"].contains(w[i - 1]) { return true }
            if ["bevestigd", "bevestigen", "confirmed", "confirm"].contains(x) && before.contains(where: { ["niet", "nog", "te", "not", "yet", "be"].contains($0) }) {
                return true
            }
        }
        return false
    }

    var relativeDay: Bool {
        let w = freeWords
        if w.contains(where: { Self.relative.contains($0) || Self.weekdays[$0] != nil }) { return true }
        return nextWeek(w)
    }

    /// A day besides the summary's dates: a weekday that isn't written just before a date (that
    /// one belongs to it: "maandag 18 maart 2030"), "morgen", "vandaag" or "next week".
    var otherDay: Bool {
        let w = freeWords
        return w.contains { Self.otherDays.contains($0) || Self.weekdays[$0] != nil } || nextWeek(w)
    }

    /// "volgende week", "komende week", "next week".
    func nextWeek(_ w: [String]) -> Bool {
        w.indices.contains { i in w[i] == "week" && i > 0 && ["volgende", "komende", "next"].contains(w[i - 1]) }
    }

    /// "Geen afspraak op …", "No appointment on …", "zonder afspraak", "De afspraak is niet …":
    /// an appointment said not to be. Words and numbers count; a mark such as "," or "." ends
    /// the phrase. As Android reads it: up to two words between.
    var negatedPhrase: Bool {
        var phrases: [[String]] = [[]]
        var i = 0
        while i < tokens.count {
            let t = tokens[i]
            if t.kind == .mark {
                // "isn't", "won't": one word.
                if t.text == "'" || t.text == "’", !t.spaced, i + 1 < tokens.count, tokens[i + 1].kind == .word, tokens[i + 1].text == "t",
                   !tokens[i + 1].spaced, let last = phrases[phrases.count - 1].popLast() {
                    phrases[phrases.count - 1].append(last + "t")
                    i += 2
                    continue
                }
                phrases.append([])
            } else {
                phrases[phrases.count - 1].append(t.text)
            }
            i += 1
        }
        for p in phrases {
            for (k, w) in p.enumerated() {
                var from: Int?
                if Self.negators.contains(w) {
                    from = k + 1
                } else if w == "not" || w == "never", k + 1 < p.count, p[k + 1] == "a" || p[k + 1] == "an" {
                    from = k + 2
                }
                if let from, from < p.count, p[from..<min(p.count, from + 3)].contains(where: Self.appointments.contains) { return true }
                if ["afspraak", "appointment", "meeting"].contains(w), k + 1 < p.count,
                   p[(k + 1)..<min(p.count, k + 4)].contains(where: Self.negations.contains) {
                    return true
                }
            }
        }
        return false
    }

    /// A weekday or "morgen" counts only next to a time ("zondag om 18:00"): on its own it is
    /// usually just when something happened.
    func verdict(now: Date, zone: TimeZone) -> Appointment {
        guard !dates.isEmpty || !times.isEmpty else { return .none }
        if says(Self.cancelled) || cancelledPhrase { return .doubt(.cancelled) }
        if says(Self.tentative) || tentativePhrase { return .doubt(.tentative) }
        if negatedPhrase { return .doubt(.negated) }
        let doubts = dates.compactMap(\.doubt) + times.compactMap(\.doubt)
        if doubts.contains(.invalid) { return .doubt(.invalid) }
        // The same day said twice, once without its year, is one day.
        let days = Set(dates.map { d in
            let year = d.year ?? dates.first { $0.year != nil && $0.month == d.month && $0.day == d.day }?.year
            return "\(year ?? 0)-\(d.month)-\(d.day)"
        })
        let starts = Set(times.map { $0.hour * 60 + $0.minute })
        // "18 maart 2030 om 14:30 of morgen": a date beside a day of its own is two days.
        if days.count > 1 || starts.count > 1 || doubts.contains(.conflicting) || (!dates.isEmpty && otherDay) {
            return .doubt(.conflicting)
        }
        if doubts.contains(.ambiguous) { return .doubt(.ambiguous) }
        guard let d = dates.first(where: { $0.year != nil }) ?? dates.first else { return .doubt(relativeDay ? .relative : .noDate) }
        guard let year = d.year else { return .doubt(.noYear) }
        guard let t = times.first else {
            let endOfDay = LocalDateTime(year: year, month: d.month, day: d.day, hour: 23, minute: 59).date(in: zone)
            return .doubt(endOfDay.map { $0 <= now } == true ? .past : .noTime)
        }
        let local = LocalDateTime(year: year, month: d.month, day: d.day, hour: t.hour, minute: t.minute)
        // A time the clocks skip doesn't exist; one they pass twice is two moments: neither is
        // moved or picked, at the start or at the end.
        let moments = local.moments(in: zone)
        guard let last = moments.last else { return .doubt(.invalid) }
        if last <= now { return .doubt(.past) }
        if moments.count > 1 { return .doubt(.repeated) }
        guard let e = t.end else { return .at(local, end: nil) }
        let end = LocalDateTime(year: year, month: d.month, day: d.day, hour: e.hour, minute: e.minute)
        switch end.moments(in: zone).count {
        case 0: return .doubt(.invalid)
        case 1: return .at(local, end: end)
        default: return .doubt(.repeated)
        }
    }
}
