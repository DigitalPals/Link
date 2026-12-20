import Foundation

/// Proleptic Gregorian civil dates as day numbers (days since 1970-01-01), after Howard
/// Hinnant's `days_from_civil` and `civil_from_days`. Integer arithmetic only: no
/// `Calendar`, no `DateFormatter`, no locks.
enum Civil {
    /// Day number of `y-m-d` (month 1–12, day 1–31; not validated here).
    @inline(__always)
    static func days(year y0: Int, month m: Int, day d: Int) -> Int {
        let y = m <= 2 ? y0 - 1 : y0
        let era = (y >= 0 ? y : y - 399) / 400
        let yoe = y - era * 400
        let mp = m > 2 ? m - 3 : m + 9
        let doy = (153 * mp + 2) / 5 + d - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    /// The date of day number `z`.
    @inline(__always)
    static func date(_ z0: Int) -> (year: Int, month: Int, day: Int) {
        let z = z0 + 719_468
        let era = (z >= 0 ? z : z - 146_096) / 146_097
        let doe = z - era * 146_097
        let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp < 10 ? mp + 3 : mp - 9
        let y = yoe + era * 400
        return (m <= 2 ? y + 1 : y, m, d)
    }

    /// 0 Sunday … 6 Saturday (1970-01-01 was a Thursday).
    @inline(__always)
    static func weekday(_ z: Int) -> Int {
        let w = (z + 4) % 7
        return w < 0 ? w + 7 : w
    }

    @inline(__always)
    static func leapYear(_ y: Int) -> Bool { y % 4 == 0 && (y % 100 != 0 || y % 400 == 0) }

    @inline(__always)
    static func daysInMonth(_ y: Int, _ m: Int) -> Int {
        switch m {
        case 2: leapYear(y) ? 29 : 28
        case 4, 6, 9, 11: 30
        default: 31
        }
    }

    /// `floor(a / b)` for b > 0.
    @inline(__always)
    static func floorDiv(_ a: Int, _ b: Int) -> Int {
        let q = a / b
        return (a % b != 0 && a < 0) ? q - 1 : q
    }
}

/// A time zone's UTC offsets for a window of time, found once: the offset of every
/// stretch between two transitions (daylight saving time, or a change of standard time)
/// from about a year before `center` to a few days after it. Inside the window a lookup is
/// a short search of a handful of boundaries; outside it the zone itself is asked.
struct ZoneOffsets: Sendable {
    let zone: TimeZone
    /// Ascending; `offsets[i]` holds from `bounds[i]` up to `bounds[i + 1]`.
    private let bounds: [Int64]
    private let offsets: [Int]

    /// The window around a day: 400 days before it (Recents and Messages go back about a
    /// year) to 4 days after (a clock running ahead).
    static let daysBefore: Int64 = 400
    static let daysAfter: Int64 = 4

    private static let cache = ZoneOffsetsCache()

    /// The offsets of `zone` around the UTC day `date` falls on, shared by every calendar
    /// made that day.
    static func around(_ zone: TimeZone, _ date: Date) -> ZoneOffsets {
        let day = Int64(Civil.floorDiv(Int(date.timeIntervalSince1970.rounded(.down)), 86_400))
        return cache.offsets(zone, day: day)
    }

    /// The window around the UTC day number `day`.
    init(zone: TimeZone, day: Int64) {
        self.init(zone: zone, from: (day - Self.daysBefore) * 86_400, to: (day + Self.daysAfter) * 86_400)
    }

    init(zone: TimeZone, from lo: Int64, to hi: Int64) {
        self.zone = zone
        var bounds: [Int64] = [lo]
        var offsets: [Int] = [zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(lo)))]
        var cursor = Date(timeIntervalSince1970: TimeInterval(lo))
        // A zone without transitions (UTC, Asia/Kathmandu today) stops at once.
        while let next = zone.nextDaylightSavingTimeTransition(after: cursor), bounds.count < 64 {
            let t = Int64(next.timeIntervalSince1970.rounded(.down))
            guard t < hi else { break }
            if t > bounds[bounds.count - 1] {
                let offset = zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(t)))
                if offset != offsets[offsets.count - 1] {
                    bounds.append(t)
                    offsets.append(offset)
                }
            }
            cursor = next
        }
        bounds.append(hi)
        self.bounds = bounds
        self.offsets = offsets
    }

    /// Seconds east of UTC at `t` (whole seconds since 1970).
    @inline(__always)
    func offset(at t: Int64) -> Int {
        guard t >= bounds[0], t < bounds[bounds.count - 1] else {
            return zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(t)))
        }
        var i = offsets.count - 1
        while i > 0 && t < bounds[i] { i -= 1 }
        return offsets[i]
    }

    /// The local day number and the second of that local day.
    @inline(__always)
    func local(_ date: Date) -> (day: Int, second: Int) {
        let t = Int64(date.timeIntervalSince1970.rounded(.down))
        let local = Int(t) + offset(at: t)
        let day = Civil.floorDiv(local, 86_400)
        return (day, local - day * 86_400)
    }
}

/// The last few offset tables made: a calendar is made for every list the UI builds, and
/// they all want the same zone on the same day.
private final class ZoneOffsetsCache: @unchecked Sendable {
    private let lock = NSLock()
    private var recent: [(zone: TimeZone, day: Int64, offsets: ZoneOffsets)] = []

    func offsets(_ zone: TimeZone, day: Int64) -> ZoneOffsets {
        lock.lock()
        if let hit = recent.first(where: { $0.day == day && $0.zone == zone }) {
            lock.unlock()
            return hit.offsets
        }
        lock.unlock()
        let made = ZoneOffsets(zone: zone, day: day)
        lock.lock()
        recent.insert((zone, day, made), at: 0)
        if recent.count > 4 { recent.removeLast() }
        lock.unlock()
        return made
    }
}

/// Local days and times in one time zone, seen from one "today": what Recents' and
/// Messages' calendars ask (how many days ago, which year, what time), in integers.
/// A calendar's zone and local day: what `RecentsCalendar`'s and `SMSCalendar`'s words
/// depend on.
public struct CalendarKey: Hashable, Sendable {
    public let timeZone: TimeZone
    public let day: Int
}

struct CivilClock: Sendable {
    let offsets: ZoneOffsets
    /// Today's local day number and year.
    let today: Int
    let year: Int

    init(timeZone: TimeZone, today: Date) {
        offsets = ZoneOffsets.around(timeZone, today)
        self.today = offsets.local(today).day
        year = Civil.date(self.today).year
    }

    /// The local day number and second of that day.
    @inline(__always)
    func local(_ date: Date) -> (day: Int, second: Int) { offsets.local(date) }

    /// The local year of day number `day`.
    @inline(__always)
    func year(of day: Int) -> Int { Civil.date(day).year }
}

/// The en_GB names `DateFormatter` writes, read from it once: Link's dates are in British
/// English everywhere ("Tue 8 Dec", "Monday", "8 Sept"), so the formatter's own words are
/// used rather than a copy of them (en_GB writes September "Sept").
enum CivilNames {
    struct Table: Sendable {
        /// Index 0 is Sunday.
        let shortWeekdays: [String]
        let weekdays: [String]
        /// Index 0 is January.
        let shortMonths: [String]
    }

    static let enGB: Table = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_GB")
        f.timeZone = TimeZone(identifier: "UTC")
        func names(_ pattern: String, _ dates: [Date]) -> [String] {
            f.dateFormat = pattern
            return dates.map { f.string(from: $0) }
        }
        // 1970-01-04 was a Sunday; the 15th of each month of 2026.
        let week = (0..<7).map { Date(timeIntervalSince1970: TimeInterval((3 + $0) * 86_400)) }
        let months = (1...12).map { Date(timeIntervalSince1970: TimeInterval(Civil.days(year: 2026, month: $0, day: 15) * 86_400 + 43_200)) }
        return Table(shortWeekdays: names("EEE", week), weekdays: names("EEEE", week), shortMonths: names("MMM", months))
    }()
}

/// Writing a day or a time as Link's en_GB formats do, into a `String`.
enum CivilText {
    /// "HH:mm".
    @inline(__always)
    static func time(_ secondOfDay: Int) -> String {
        let h = secondOfDay / 3600
        let m = (secondOfDay / 60) % 60
        var s = ""
        s.reserveCapacity(5)
        two(h, into: &s)
        s.append(":")
        two(m, into: &s)
        return s
    }

    @inline(__always)
    static func two(_ v: Int, into s: inout String) {
        s.unicodeScalars.append(Unicode.Scalar(UInt8(48 + v / 10)))
        s.unicodeScalars.append(Unicode.Scalar(UInt8(48 + v % 10)))
    }

    /// "yyyy": at least four digits.
    @inline(__always)
    static func year(_ y: Int, into s: inout String) {
        if y >= 1000 && y <= 9999 {
            s.unicodeScalars.append(Unicode.Scalar(UInt8(48 + y / 1000)))
            s.unicodeScalars.append(Unicode.Scalar(UInt8(48 + (y / 100) % 10)))
            s.unicodeScalars.append(Unicode.Scalar(UInt8(48 + (y / 10) % 10)))
            s.unicodeScalars.append(Unicode.Scalar(UInt8(48 + y % 10)))
        } else if y >= 0 {
            let digits = String(y)
            s += String(repeating: "0", count: max(0, 4 - digits.count)) + digits
        } else {
            s += String(y)
        }
    }

    /// "d MMM" ("8 Dec"), with " yyyy" when `withYear`.
    static func dayMonth(_ day: Int, names: CivilNames.Table, withYear: Bool) -> String {
        let (y, m, d) = Civil.date(day)
        var s = String(d)
        s.append(" ")
        s += names.shortMonths[m - 1]
        if withYear {
            s.append(" ")
            year(y, into: &s)
        }
        return s
    }
}
