import Foundation
@testable import LinkKit

// The calendars, Recents and Messages rules, and number rules as they were before their fast
// paths (commit 83b1e0d), generated from that commit with only the names changed: the
// reference `CalendarParityTests` and `NumberParityTests` check the new code against.

private final class LegacyFormatterCache: @unchecked Sendable {
    static let shared = LegacyFormatterCache()
    private let lock = NSLock()
    private var cache: [String: DateFormatter] = [:]

    func format(_ date: Date, pattern: String, timeZone: TimeZone) -> String {
        let key = "\(pattern)|\(timeZone.identifier)|\(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: 0)))"
        lock.lock()
        defer { lock.unlock() }
        let f: DateFormatter
        if let existing = cache[key] {
            f = existing
        } else {
            f = DateFormatter()
            f.locale = Locale(identifier: "en_GB")
            f.timeZone = timeZone
            f.dateFormat = pattern
            cache[key] = f
        }
        return f.string(from: date)
    }
}

/// Dates as Recents shows them, in one time zone (the phone's, or a fixed one in tests).
struct LegacyRecentsCalendar: Sendable {
    var timeZone: TimeZone
    var today: Date

    init(timeZone: TimeZone = .current, today: Date = Date()) {
        self.timeZone = timeZone
        self.today = today
    }

    var calendar: Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = timeZone
        return c
    }

    func time(_ date: Date) -> String { LegacyFormatterCache.shared.format(date, pattern: "HH:mm", timeZone: timeZone) }

    /// "Today", "Yesterday", a weekday within the last week, else "1 Dec" (or "1 Dec 2025" in another year).
    func dayLabel(_ date: Date) -> String {
        let cal = calendar
        let day = cal.startOfDay(for: date)
        let now = cal.startOfDay(for: today)
        let days = cal.dateComponents([.day], from: day, to: now).day ?? 0
        if days == 0 { return "Today" }
        if days == 1 { return "Yesterday" }
        if days > 1 && days < 7 { return LegacyFormatterCache.shared.format(date, pattern: "EEEE", timeZone: timeZone) }
        if cal.component(.year, from: day) != cal.component(.year, from: now) {
            return LegacyFormatterCache.shared.format(date, pattern: "d MMM yyyy", timeZone: timeZone)
        }
        return LegacyFormatterCache.shared.format(date, pattern: "d MMM", timeZone: timeZone)
    }
}

enum LegacyRecentsRules {
    /// Missed here: an inbound miss this phone didn't decline itself.
    static func countsAsMissed(_ e: HistoryEntry) -> Bool {
        e.outcomeValue == .missed && e.deviceValue != .declined
    }

    static func unseen(_ e: HistoryEntry, seenUpTo: Date?) -> Bool {
        guard countsAsMissed(e) else { return false }
        guard let seenUpTo else { return true }
        guard let ended = Timestamp.parse(e.endedAt) else { return false }
        return ended > seenUpTo
    }

    static func unseenCount(_ entries: [HistoryEntry], seenUpTo: Date?) -> Int {
        entries.filter { unseen($0, seenUpTo: seenUpTo) }.count
    }

    static func row(_ e: HistoryEntry, selfDeviceId: String?, seenUpTo: Date?, calendar cal: LegacyRecentsCalendar, names: ContactNames = .none) -> RecentRow {
        let started = Timestamp.parse(e.startedAt) ?? Date(timeIntervalSince1970: 0)
        let ended = Timestamp.parse(e.endedAt) ?? started
        let answered = Timestamp.parse(e.answeredAt)
        let time = cal.time(started)
        let who = e.handledBy.map { $0.deviceId == selfDeviceId ? "This phone" : $0.name }
        let talk = answered.map { duration(ended.timeIntervalSince($0)) }
        let reason = e.endReasonValue
        let number = e.remote.shownNumber

        let icon: RowIcon
        // The subtitle's parts before and after the time.
        let head: [String?]
        let tail: [String?]
        switch e.outcomeValue {
        case .answered:
            icon = .incoming
            head = [who.map { $0 == "This phone" ? $0 : "Answered on \($0)" }]
            tail = [talk]
        case .missed:
            if e.deviceValue == .declined {
                icon = .declined
                head = ["Declined on this phone"]
                tail = []
            } else {
                icon = .missed
                head = ["Missed"]
                tail = [missedSuffix(reason)]
            }
        case .declined:
            icon = .declined
            head = ["Declined"]
            tail = []
        case .completed:
            icon = .outgoing
            head = [who ?? "Outgoing"]
            tail = [talk]
        case .notConnected:
            icon = .outgoingMissed
            head = [who ?? "Outgoing"]
            tail = [notConnected(reason)]
        case .assistant, .unknown:
            icon = e.directionValue == .outbound ? .outgoing : .incoming
            head = []
            tail = []
        }
        let subtitle = (head + [time] + tail).compactMap { $0 }.joined(separator: " · ")

        let rang = duration((answered ?? ended).timeIntervalSince(started))
        let detail: String
        if e.outcomeValue == .missed && e.deviceValue != .declined {
            detail = ["Rang \(rang)", CallRules.reasonText(reason)].compactMap { $0 }.joined(separator: " · ")
        } else if let talk {
            detail = "\(dayTime(started, cal)) · talked \(talk)"
        } else {
            detail = [dayTime(started, cal), CallRules.reasonText(reason)].compactMap { $0 }.joined(separator: " · ")
        }
        let contact = names.match(number)
        let summary = (head + tail + [contact?.label]).compactMap { $0 }.joined(separator: " · ")
        return RecentRow(
            callId: e.callId,
            title: contact?.name ?? title(number: number, presentation: e.remote.presentationValue),
            numberLine: number.flatMap { n in contact.map { ContactText.numberLine(n, label: $0.label) } },
            subtitle: subtitle,
            detail: detail,
            icon: icon,
            missed: countsAsMissed(e),
            unseen: unseen(e, seenUpTo: seenUpTo),
            callBack: number,
            dayLabel: cal.dayLabel(started),
            calls: [RecentCall(callId: e.callId, line: callLine(e, cal))],
            summary: summary.isEmpty ? time : summary,
            time: time,
            contactName: contact?.name
        )
    }

    /// One row for calls folded together (`foldHistory`): the newest call's row with the
    /// count, every call's line, and unseen when any of them is.
    static func row(
        _ group: [HistoryEntry], selfDeviceId: String?, seenUpTo: Date?, calendar cal: LegacyRecentsCalendar, names: ContactNames = .none
    ) -> RecentRow {
        var r = row(group[0], selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: cal, names: names)
        guard group.count > 1 else { return r }
        r.count = group.count
        r.calls = group.map { RecentCall(callId: $0.callId, line: callLine($0, cal)) }
        r.unseen = group.contains { unseen($0, seenUpTo: seenUpTo) }
        return r
    }

    /// A call's line in an opened row: "21:04 · rang 24 s · the caller hung up",
    /// "20:51 · talked 12 min".
    static func callLine(_ e: HistoryEntry, _ cal: LegacyRecentsCalendar) -> String {
        let started = Timestamp.parse(e.startedAt) ?? Date(timeIntervalSince1970: 0)
        let ended = Timestamp.parse(e.endedAt) ?? started
        let answered = Timestamp.parse(e.answeredAt)
        let reason = CallRules.reasonText(e.endReasonValue)
        let parts: [String?]
        if countsAsMissed(e) {
            parts = [cal.time(started), "rang \(duration((answered ?? ended).timeIntervalSince(started)))", reason]
        } else if let answered {
            parts = [cal.time(started), "talked \(duration(ended.timeIntervalSince(answered)))"]
        } else {
            parts = [cal.time(started), reason]
        }
        return parts.compactMap { $0 }.joined(separator: " · ")
    }

    /// Recents' folding, a port of `contract.FoldHistory` (the Go tests, Android and these
    /// rules all run server/callsvc/contract/testdata/recents_folding.json). Walking the
    /// history newest first, an entry joins the row above when its number (shown: neither
    /// withheld nor unavailable, and not empty), direction, outcome, `device` (absent on
    /// both counts as equal) and the day `started_at` falls on in `timeZone` all equal those
    /// of the row's first entry; anything else starts a new row.
    static func foldHistory(_ entries: [HistoryEntry], timeZone: TimeZone) -> [[HistoryEntry]] {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        var groups: [[HistoryEntry]] = []
        for e in entries {
            if let first = groups.last?.first, folds(first, e, calendar) {
                groups[groups.count - 1].append(e)
            } else {
                groups.append([e])
            }
        }
        return groups
    }

    /// Entry `e` joins the row that `first` started.
    static func folds(_ first: HistoryEntry, _ e: HistoryEntry, _ calendar: Calendar) -> Bool {
        guard first.remote.presentationValue == .allowed, e.remote.presentationValue == .allowed,
              let n = first.remote.number, !n.isEmpty, n == e.remote.number,
              first.direction == e.direction, first.outcome == e.outcome, (first.device ?? "") == (e.device ?? ""),
              let a = Timestamp.parse(first.startedAt), let b = Timestamp.parse(e.startedAt)
        else { return false }
        return calendar.isDate(a, inSameDayAs: b)
    }

    /// - Parameter fold: calls in a row fold into one row (`foldHistory`), after the Missed
    ///   filter.
    static func sections(
        _ entries: [HistoryEntry], selfDeviceId: String?, seenUpTo: Date?, calendar: LegacyRecentsCalendar, missedOnly: Bool,
        names: ContactNames = .none, fold: Bool = false
    ) -> [RecentsSection] {
        var out: [RecentsSection] = []
        let shown = entries.filter { !missedOnly || countsAsMissed($0) }
        let groups = fold ? foldHistory(shown, timeZone: calendar.timeZone) : shown.map { [$0] }
        for group in groups {
            let r = row(group, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: calendar, names: names)
            if let last = out.indices.last, out[last].label == r.dayLabel {
                out[last].rows.append(r)
            } else if let i = out.firstIndex(where: { $0.label == r.dayLabel }) {
                out[i].rows.append(r)
            } else {
                out.append(RecentsSection(label: r.dayLabel, rows: [r]))
            }
        }
        return out
    }

    /// Recents' search: the rows whose name or number matches (`ContactSearch.find`), days
    /// left without rows dropped.
    static func search(_ sections: [RecentsSection], _ query: String) -> [RecentsSection] {
        guard !query.allSatisfy(\.isWhitespace) else { return sections }
        return sections.compactMap { section in
            let rows = section.rows.filter { LegacySearch.find(query, name: $0.contactName ?? $0.title, number: $0.callBack) }
            return rows.isEmpty ? nil : RecentsSection(label: section.label, rows: rows)
        }
    }

    static func title(number: String?, presentation: Presentation) -> String {
        if let number { return PhoneFormat.display(number) }
        if presentation == .restricted { return "Withheld number" }
        return "Unknown number"
    }

    static func missedSuffix(_ reason: EndReason?) -> String? {
        switch reason {
        case .noDevices: "no phone reachable"
        case .lineBusy: "line busy"
        case .answerFailed, .cancelled: "answering didn't connect"
        case .serviceRestart: "server restarted"
        default: nil
        }
    }

    static func notConnected(_ reason: EndReason?) -> String {
        switch reason {
        case .remoteBusy: "busy"
        case .timeout: "no answer"
        case .cancelled: "cancelled"
        default: "couldn't connect"
        }
    }

    /// "45 s", "3 min", "1 h 05 min".
    static func duration(_ interval: TimeInterval) -> String {
        let s = max(0, Int(interval))
        if s < 60 { return "\(s) s" }
        let mins = (s + 30) / 60
        if mins < 60 { return "\(mins) min" }
        return "\(mins / 60) h " + String(format: "%02d", mins % 60) + " min"
    }

    static func dayTime(_ at: Date, _ cal: LegacyRecentsCalendar) -> String { "\(cal.dayLabel(at)), \(cal.time(at))" }
}

/// Dates as the Messages screens show them, in one time zone (the phone's, or a fixed one in tests).
struct LegacySMSCalendar: Sendable {
    var timeZone: TimeZone
    var today: Date

    init(timeZone: TimeZone = .current, today: Date = Date()) {
        self.timeZone = timeZone
        self.today = today
    }

    var calendar: Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = timeZone
        return c
    }

    /// Formatters made once per list or thread.
    struct Formatters {
        let time, weekday, dayMonth, dayMonthYear, header, headerYear: DateFormatter

        init(_ zone: TimeZone) {
            func f(_ format: String) -> DateFormatter {
                let f = DateFormatter()
                f.locale = Locale(identifier: "en_GB")
                f.timeZone = zone
                f.dateFormat = format
                return f
            }
            time = f("HH:mm")
            weekday = f("EEE")
            dayMonth = f("d MMM")
            dayMonthYear = f("d MMM yyyy")
            header = f("EEE d MMM")
            headerYear = f("EEE d MMM yyyy")
        }
    }

    func formatters() -> Formatters { Formatters(timeZone) }

    /// Whole days from `date`'s day to today's (0 today, 1 yesterday).
    func daysAgo(_ date: Date) -> Int {
        let cal = calendar
        return cal.dateComponents([.day], from: cal.startOfDay(for: date), to: cal.startOfDay(for: today)).day ?? 0
    }

    func sameYear(_ date: Date) -> Bool {
        calendar.component(.year, from: date) == calendar.component(.year, from: today)
    }

    /// The Messages list's time: "21:05", "Yesterday", "Mon", "8 Dec", "8 Dec 2025".
    func listTime(_ date: Date, _ f: Formatters) -> String {
        let days = daysAgo(date)
        if days <= 0 { return f.time.string(from: date) }
        if days == 1 { return "Yesterday" }
        if days < 7 { return f.weekday.string(from: date) }
        return sameYear(date) ? f.dayMonth.string(from: date) : f.dayMonthYear.string(from: date)
    }

    /// A conversation's day header: "Today", "Yesterday", "Tue 8 Dec" ("Tue 8 Dec 2025" in another year).
    func header(_ date: Date, _ f: Formatters) -> String {
        let days = daysAgo(date)
        if days <= 0 { return "Today" }
        if days == 1 { return "Yesterday" }
        return sameYear(date) ? f.header.string(from: date) : f.headerYear.string(from: date)
    }

    func listTime(_ date: Date) -> String { listTime(date, formatters()) }
    func header(_ date: Date) -> String { header(date, formatters()) }
}


enum LegacySMSRules {
    static func conversations(
        _ entries: [SMSEntry], pending: [SMSPending], readUpTo: [String: Date], baseline: Date?, calendar: LegacySMSCalendar,
        names: ContactNames = .none
    ) -> [SMSConversationRow] {
        struct Last {
            var at: Date
            var id: String
            var preview: String
            var trouble: SMSTrouble?
        }
        var last: [String: Last] = [:]
        var unread: [String: Int] = [:]
        func offer(_ peer: String, _ l: Last) {
            if let cur = last[peer], (cur.at, cur.id) >= (l.at, l.id) { return }
            last[peer] = l
        }
        for e in entries {
            let m = e.message
            let outgoing = m.directionValue == .outbound
            let trouble: SMSTrouble? = !outgoing ? nil : m.statusValue == .uncertain ? .notSure : m.statusValue == .failed ? .notSent : nil
            offer(m.peer, Last(at: e.createdAt, id: e.id, preview: SMSRules.preview(m.body, outgoing: outgoing), trouble: trouble))
            if SMSRules.unread(e, readUpTo: readUpTo, baseline: baseline) { unread[m.peer, default: 0] += 1 }
        }
        for p in pending {
            let trouble: SMSTrouble? = switch p.state {
            case .sending: nil
            case .unsure: .notSure
            case .notSent: .notSent
            }
            // Pending sends sort after any message of the same second.
            offer(p.to, Last(at: p.startedAt, id: "~" + p.key, preview: SMSRules.preview(p.body, outgoing: true), trouble: trouble))
        }
        let f = calendar.formatters()
        return last
            .map { peer, l in
                let contact = SMSRules.contact(peer: peer, names: names)
                return SMSConversationRow(
                    peer: peer, title: contact?.name ?? SMSRules.title(peer: peer), isContact: contact != nil, preview: l.preview,
                    time: calendar.listTime(l.at, f), unread: unread[peer] ?? 0, trouble: l.trouble, lastAt: l.at
                )
            }
            .sorted { ($0.lastAt, $0.peer) > ($1.lastAt, $1.peer) }
    }

    // MARK: A conversation

    static func thread(
        peer: String, entries: [SMSEntry], pending: [SMSPending], notes: [String: SMSNote], selfDeviceId: String?, calendar: LegacySMSCalendar
    ) -> [SMSThreadItem] {
        let f = calendar.formatters()
        var dated: [(at: Date, order: String, bubble: SMSBubble)] = []
        for e in entries where e.message.peer == peer {
            dated.append((e.createdAt, e.id, bubble(e, note: notes[e.id], selfDeviceId: selfDeviceId, f)))
        }
        for p in pending where p.to == peer {
            dated.append((p.startedAt, "~" + p.key, SMSRules.bubble(p)))
        }
        dated.sort { ($0.at, $0.order) < ($1.at, $1.order) }
        var out: [SMSThreadItem] = []
        var day: String?
        for d in dated {
            let label = calendar.header(d.at, f)
            if label != day {
                out.append(.day(label))
                day = label
            }
            out.append(.bubble(d.bubble))
        }
        return out
    }

    static func bubble(_ e: SMSEntry, note: SMSNote?, selfDeviceId: String?, _ f: LegacySMSCalendar.Formatters) -> SMSBubble {
        let m = e.message
        let time = f.time.string(from: e.createdAt)
        var b = SMSBubble(id: e.id, outgoing: m.directionValue == .outbound, body: m.body, status: time, busy: note?.busy ?? false, note: note?.text)
        guard b.outgoing else { return b }
        switch m.statusValue {
        case .uncertain:
            b.status = SMSRules.notSure
            b.tone = .warn
            b.actions = [.checkNow]
        case .failed:
            b.status = SMSRules.notSent
            b.tone = .error
            b.actions = [.tryAgain]
        default:
            if let by = m.sentBy {
                b.status = time + " · " + (by.deviceId == selfDeviceId ? SMSRules.thisPhone : by.name)
            }
        }
        return b
    }

}

enum LegacyNumberRules {
    static let maxInput = 32
    static let emergency: Set<String> = ["112", "911", "+31112", "0031112"]
    /// Odido's voicemail: the one short code Link dials (long press on 1).
    static let voicemail = "1233"

    static func normalizeOutbound(_ raw: String) -> NumberCheck {
        // Byte by byte, as the Go code does: any non-ASCII byte makes the number invalid.
        if raw.isEmpty || raw.utf8.count > maxInput { return .refused(.invalid) }
        var s = ""
        for byte in raw.utf8 {
            switch byte {
            case UInt8(ascii: " "), UInt8(ascii: "-"), UInt8(ascii: "."), UInt8(ascii: "("), UInt8(ascii: ")"):
                continue
            case UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "*"), UInt8(ascii: "#"):
                s.append(Character(UnicodeScalar(byte)))
            case UInt8(ascii: "+") where s.isEmpty:
                s.append("+")
            default:
                return .refused(.invalid)
            }
        }
        if s.count < 2 { return .refused(.invalid) }
        if emergency.contains(s) { return .refused(.emergency) }
        if s == voicemail { return .allowed(e164: voicemail) }
        if s.hasPrefix("*") || s.hasPrefix("#") { return .refused(.notAllowed) }
        if s.contains("*") || s.contains("#") { return .refused(.invalid) }

        let national: String
        if s.hasPrefix("+31") {
            national = "0" + s.dropFirst(3)
        } else if s.hasPrefix("0031") {
            national = "0" + s.dropFirst(4)
        } else if s.hasPrefix("+") || (s.hasPrefix("00") && s.count > 2) {
            return .refused(.international)
        } else {
            national = s
        }
        if isPremium(national) { return .refused(.premium) }
        if allowedNational(national) { return .allowed(e164: "+31" + national.dropFirst()) }
        if national != s { return .refused(.international) }
        return .refused(.notAllowed)
    }

    /// What to say while the person is still typing: only refusals that more digits
    /// cannot fix (an emergency number, a premium or foreign prefix). Everything else
    /// is checked when the call button is pressed.
    static func liveRefusal(_ raw: String) -> NumberRefusal? {
        let digits = String(raw.filter { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "*" || $0 == "#") })
        if emergency.contains(digits) { return .emergency }
        let national: String
        if digits.hasPrefix("+31") {
            national = "0" + digits.dropFirst(3)
        } else if digits.hasPrefix("0031") {
            national = "0" + digits.dropFirst(4)
        } else if digits.hasPrefix("+"), digits.count >= 2, !"+31".hasPrefix(digits) {
            return .international
        } else if digits.hasPrefix("00"), digits.count >= 3, !"0031".hasPrefix(digits) {
            return .international
        } else {
            national = digits
        }
        // As soon as 0900/0906/0909 is typed, before the number is complete.
        let n = Array(national)
        if n.count >= 4, national.hasPrefix("090"), "069".contains(n[3]) { return .premium }
        return nil
    }

    static func isPremium(_ national: String) -> Bool {
        let n = Array(national)
        return n.count >= 5 && national.hasPrefix("090") && "069".contains(n[3])
    }

    static func allowedNational(_ national: String) -> Bool {
        let n = Array(national)
        guard !n.isEmpty, n[0] == "0", n.allSatisfy({ $0 >= "0" && $0 <= "9" }) else { return false }
        // Freephone: 0800 + 4 to 7 digits.
        if national.hasPrefix("0800") { return n.count >= 8 && n.count <= 11 }
        guard n.count == 10 else { return false }
        if n[1] >= "1" && n[1] <= "7" { return true }
        return n[1] == "8" && (n[2] == "5" || n[2] == "8")
    }
}

/// Dutch display formatting: "020 123 4567", "06 1234 5678", "0111 123 456".
enum LegacyPhoneFormat {
    typealias Kind = PhoneFormat.Kind

    /// Two-digit area codes (after the trunk 0); every other geographic code has three digits.
    static let twoDigitAreas: Set<String> = [
        "10", "13", "15", "20", "23", "24", "26", "30", "33", "35", "36", "38", "40", "43", "45", "46",
        "50", "53", "55", "58", "70", "71", "72", "73", "74", "75", "76", "77", "78", "79",
    ]

    /// +31… or 0031… to the national 0… form; anything else unchanged.
    static func toNational(_ number: String) -> String {
        if number.hasPrefix("+31") { return "0" + number.dropFirst(3) }
        if number.hasPrefix("0031") { return "0" + number.dropFirst(4) }
        return number
    }

    /// Formats a full or partial number as it is typed or shown.
    static func format(_ input: String) -> String {
        let compact = String(input.filter { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "*" || $0 == "#") })
        if compact.isEmpty { return "" }
        if compact.hasPrefix("+31") || compact.hasPrefix("0031") {
            let prefix = compact.hasPrefix("+31") ? "+31" : "0031"
            let rest = String(compact.dropFirst(prefix.count))
            if rest.isEmpty { return prefix }
            let national = formatNational("0" + rest)
            return prefix + " " + national.dropFirst()
        }
        if !compact.hasPrefix("0") || compact.contains(where: { !$0.isNumber }) { return compact }
        return formatNational(compact)
    }

    /// A number as Recents and the call screens show it: national form, grouped; Odido's
    /// voicemail (`1233`) as "Voicemail".
    static func display(_ e164: String) -> String {
        if e164 == LegacyNumberRules.voicemail { return "Voicemail" }
        return format(toNational(e164))
    }

    /// "Mobile", "Landline" or nothing, from the number alone.
    static func kind(_ number: String) -> Kind {
        let n = Array(toNational(String(number.filter { $0.isASCII && ($0.isNumber || $0 == "+") })))
        guard n.count >= 3, n[0] == "0" else { return .none }
        if n[1] == "6" { return .mobile }
        if n[1] == "8" || n[1] == "9" { return .none }
        if n[1] >= "1" && n[1] <= "7" { return .landline }
        return .none
    }

    static func kindLabel(_ number: String) -> String? {
        switch kind(number) {
        case .mobile: "Mobile"
        case .landline: "Landline"
        case .none: nil
        }
    }

    static func formatNational(_ number: String) -> String {
        let n = Array(number)
        if n.count < 3 { return number }
        let groups: [Int]
        if number.hasPrefix("06") {
            groups = [2, 4, 4]
        } else if number.hasPrefix("085") || number.hasPrefix("088") {
            groups = [3, 3, 4]
        } else if number.hasPrefix("0800"), n.count <= 9 {
            // Short freephone numbers: "0800 1234", "0800 12345".
            groups = [4, 5]
        } else if n[1] == "8" || n[1] == "9" {
            groups = [4, 3, 3]
        } else if twoDigitAreas.contains(String(n[1...2])) {
            groups = [3, 3, 4]
        } else {
            groups = [4, 3, 3]
        }
        var out: [String] = []
        var i = 0
        for (index, size) in groups.enumerated() {
            if i >= n.count { break }
            let last = index == groups.count - 1
            let end = last ? n.count : min(n.count, i + size)
            out.append(String(n[i..<end]))
            i = end
        }
        return out.joined(separator: " ")
    }
}
