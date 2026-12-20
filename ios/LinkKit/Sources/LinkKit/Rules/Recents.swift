import Foundation

public enum RowIcon: String, Sendable, Equatable {
    case incoming, outgoing, missed, outgoingMissed, declined
    /// The assistant answered and no phone took the call (contract 4.16).
    case assistant
}

/// One row of the Recents list, built only from `/v1/history` fields.
public struct RecentRow: Sendable, Equatable, Identifiable {
    public var id: String { callId }
    public var callId: String
    /// The contact's name, or the number ("Voicemail" for 1233), "Withheld number"…
    public var title: String
    /// Under a contact's name: its number and label ("06 1234 5678 · Mobile"); nil without one.
    public var numberLine: String?
    public var subtitle: String
    public var detail: String
    public var icon: RowIcon
    public var missed: Bool
    public var unseen: Bool
    /// E.164 to call back; nil for withheld numbers.
    public var callBack: String?
    public var dayLabel: String
    /// How many calls this row stands for: calls in a row from the same number, direction
    /// and outcome on the same day fold into one row, "Anna de Vries (2)".
    public var count = 1
    /// A folded row's calls, newest first, as its opened row lists them.
    public var calls: [RecentCall] = []
    /// The subtitle without the time (the iPhone shows the time on the right), with a
    /// contact's label at the end: "Missed · Mobile", "This phone · 12 min".
    public var summary = ""
    /// "21:04".
    public var time = ""
    /// The contact's name, for the avatar's initials; nil for a number that isn't a contact.
    public var contactName: String?
    /// The quiet mark after the subtitle: a transcript is ready, or on its way, for one of its
    /// calls (`TranscriptRules.mark`); nil for none and for failed.
    public var transcript: TranscriptMark?
    /// The assistant took an urgent message on one of the row's calls: a red "Urgent".
    public var urgent = false
    /// The Pixel labelled one of the row's calls suspected spam (contract 4.19): "Suspected spam"
    /// next to the caller. Folding ignores the label.
    public var suspectedSpam = false
    /// The summary is a reason to read whole, "Missed · assistant couldn't answer": it wraps
    /// rather than being cut off when one line is too narrow.
    public var wrapsSummary = false

    /// "Anna de Vries (2)" for a folded row.
    public var titleWithCount: String { count > 1 ? "\(title) (\(count))" : title }

    /// The calls a Delete on this row deletes: every call a folded row stands for.
    public var callIds: [String] { calls.isEmpty ? [callId] : calls.map(\.callId) }
}

/// One call of a folded Recents row: "21:04 · rang 24 s · the caller hung up".
public struct RecentCall: Sendable, Equatable, Identifiable {
    public var id: String { callId }
    public var callId: String
    public var line: String
    /// The call's transcript, in any state (the opened row offers it, failed too); nil without one.
    public var transcript: TranscriptState?
    /// What came of it when the assistant answered (its detail shows the message); nil otherwise.
    public var assistant: AssistantOutcome?
    /// The Pixel labelled this call suspected spam (contract 4.19).
    public var suspectedSpam: Bool

    public init(
        callId: String, line: String, transcript: TranscriptState? = nil, assistant: AssistantOutcome? = nil, suspectedSpam: Bool = false
    ) {
        self.callId = callId
        self.line = line
        self.transcript = transcript
        self.assistant = assistant
        self.suspectedSpam = suspectedSpam
    }

    /// The call's detail can open: it has a transcript in any state, or the assistant answered.
    public var hasDetail: Bool { transcript != nil || assistant != nil }

    /// The opened row's button to the call's detail: "Read message" for a message, "Assistant"
    /// for another assistant call, else the transcript's ("Transcript", "Transcribing…").
    public var detailButton: String? {
        if assistant == .message { return ReceptionistRules.openMessage }
        if transcript == .pending { return TranscriptRules.markPending }
        if transcript != nil { return TranscriptRules.markReady }
        if assistant != nil { return ReceptionistRules.open }
        return nil
    }
}

public struct RecentsSection: Sendable, Equatable, Identifiable {
    public var id: String { label }
    public var label: String
    public var rows: [RecentRow]
}

/// Dates as Recents shows them, in one time zone (the phone's, or a fixed one in tests), in
/// en_GB words. Worked out with integers (`CivilClock`): no `Calendar` or `DateFormatter` per
/// row; the zone's offsets and today's day are found when the calendar is made.
public struct RecentsCalendar: Sendable {
    public var timeZone: TimeZone {
        didSet { clock = CivilClock(timeZone: timeZone, today: today) }
    }
    public var today: Date {
        didSet { clock = CivilClock(timeZone: timeZone, today: today) }
    }
    private(set) var clock: CivilClock

    public init(timeZone: TimeZone = .current, today: Date = Date()) {
        self.timeZone = timeZone
        self.today = today
        clock = CivilClock(timeZone: timeZone, today: today)
    }

    /// Equal for calendars that word every call alike (the same zone and the same local
    /// day), so a screen can keep its rows until the day or the zone changes.
    public var key: CalendarKey { CalendarKey(timeZone: timeZone, day: clock.today) }

    /// "21:04".
    func time(_ date: Date) -> String { CivilText.time(clock.local(date).second) }

    /// "Today", "Yesterday", a weekday within the last week, else "1 Dec" (or "1 Dec 2025" in another year).
    public func dayLabel(_ date: Date) -> String { dayLabel(day: clock.local(date).day) }

    /// `dayLabel` of local day number `day`.
    func dayLabel(day: Int) -> String {
        let days = clock.today - day
        if days == 0 { return "Today" }
        if days == 1 { return "Yesterday" }
        let names = CivilNames.enGB
        if days > 1 && days < 7 { return names.weekdays[Civil.weekday(day)] }
        return CivilText.dayMonth(day, names: names, withYear: clock.year(of: day) != clock.year)
    }
}

/// A history entry's times, read once.
struct CallTimes {
    let started: Date
    /// `ended_at` as written; nil when it can't be read.
    let endedAt: Date?
    let answered: Date?

    init(_ e: HistoryEntry) {
        started = Timestamp.parse(e.startedAt) ?? Date(timeIntervalSince1970: 0)
        endedAt = Timestamp.parse(e.endedAt)
        answered = Timestamp.parse(e.answeredAt)
    }

    var ended: Date { endedAt ?? started }
}

public enum RecentsRules {
    /// Missed here: an inbound miss this phone didn't decline itself.
    public static func countsAsMissed(_ e: HistoryEntry) -> Bool {
        e.outcomeValue == .missed && e.deviceValue != .declined
    }

    public static func unseen(_ e: HistoryEntry, seenUpTo: Date?) -> Bool {
        guard countsAsMissed(e) else { return false }
        guard let seenUpTo else { return true }
        guard let ended = Timestamp.parse(e.endedAt) else { return false }
        return ended > seenUpTo
    }

    static func unseen(_ e: HistoryEntry, _ t: CallTimes, seenUpTo: Date?) -> Bool {
        guard countsAsMissed(e) else { return false }
        guard let seenUpTo else { return true }
        guard let ended = t.endedAt else { return false }
        return ended > seenUpTo
    }

    /// The row's icon (as `row` gives it), without the rest of the row.
    public static func icon(_ e: HistoryEntry) -> RowIcon {
        switch e.outcomeValue {
        case .answered: .incoming
        case .missed: e.deviceValue == .declined ? .declined : .missed
        case .declined: .declined
        case .completed: .outgoing
        case .notConnected: .outgoingMissed
        case .assistant: .assistant
        case .unknown: e.directionValue == .outbound ? .outgoing : .incoming
        }
    }

    public static func unseenCount(_ entries: [HistoryEntry], seenUpTo: Date?) -> Int {
        entries.filter { unseen($0, seenUpTo: seenUpTo) }.count
    }

    public static func row(_ e: HistoryEntry, selfDeviceId: String?, seenUpTo: Date?, calendar cal: RecentsCalendar, names: ContactNames = .none) -> RecentRow {
        row(e, CallTimes(e), selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: cal, names: names)
    }

    static func row(
        _ e: HistoryEntry, _ t: CallTimes, selfDeviceId: String?, seenUpTo: Date?, calendar cal: RecentsCalendar, names: ContactNames
    ) -> RecentRow {
        let started = t.started
        let ended = t.ended
        let answered = t.answered
        let local = cal.clock.local(started)
        let time = CivilText.time(local.second)
        let dayLabel = cal.dayLabel(day: local.day)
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
            // A call the assistant put through and a phone took: said first.
            head = [e.assistant.map(ReceptionistRules.outcome), who.map { $0 == "This phone" ? $0 : "Answered on \($0)" }]
            tail = [talk]
        case .missed:
            if e.deviceValue == .declined {
                icon = .declined
                head = ["Declined on this phone"]
                tail = []
            } else {
                icon = .missed
                head = ["Missed"]
                tail = [missedSuffix(reason, assistantAnswered: e.assistant != nil)]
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
        case .assistant:
            icon = .assistant
            head = [e.assistant.map(ReceptionistRules.outcome) ?? ReceptionistRules.open]
            tail = []
        case .unknown:
            icon = e.directionValue == .outbound ? .outgoing : .incoming
            head = []
            tail = []
        }
        let subtitle = (head + [time] + tail).compactMap { $0 }.joined(separator: " · ")

        let rang = duration((answered ?? ended).timeIntervalSince(started))
        let detail: String
        if e.outcomeValue == .missed && reason == .quietHours {
            // Quiet hours: no phone rang; the caller went to voicemail.
            detail = "Didn't ring · quiet hours"
        } else if e.outcomeValue == .missed && e.deviceValue != .declined && reason == .assistantFailed && e.assistant == nil {
            // The assistant was to answer and couldn't (contract 4.16): the phones may never have
            // rung. The summary says why once ("Missed · assistant couldn't answer"); this says when.
            detail = "\(dayLabel), \(time)"
        } else if e.outcomeValue == .missed && e.deviceValue != .declined {
            detail = ["Rang \(rang)", CallRules.reasonText(reason, assistantAnswered: e.assistant != nil)].compactMap { $0 }.joined(separator: " · ")
        } else if let a = e.assistant {
            detail = ["\(dayLabel), \(time)", talk.map { "talked \($0)" }, ReceptionistRules.callLine(a.outcomeValue)]
                .compactMap { $0 }.joined(separator: " · ")
        } else if let talk {
            detail = "\(dayLabel), \(time) · talked \(talk)"
        } else {
            detail = ["\(dayLabel), \(time)", CallRules.reasonText(reason)].compactMap { $0 }.joined(separator: " · ")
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
            unseen: unseen(e, t, seenUpTo: seenUpTo),
            callBack: number,
            dayLabel: dayLabel,
            calls: [RecentCall(
                callId: e.callId, line: callLine(e, t, time: time), transcript: e.transcriptValue, assistant: e.assistant?.outcomeValue,
                suspectedSpam: e.suspectedSpam
            )],
            summary: summary.isEmpty ? time : summary,
            time: time,
            contactName: contact?.name,
            transcript: TranscriptRules.mark(e),
            urgent: ReceptionistRules.urgent(e),
            suspectedSpam: e.suspectedSpam,
            // The assistant couldn't answer: the reason is what the row is about.
            wrapsSummary: icon == .missed && reason == .assistantFailed && e.assistant == nil
        )
    }

    /// One row for calls folded together (`foldHistory`): the newest call's row with the
    /// count, every call's line, and unseen when any of them is.
    public static func row(
        _ group: [HistoryEntry], selfDeviceId: String?, seenUpTo: Date?, calendar cal: RecentsCalendar, names: ContactNames = .none
    ) -> RecentRow {
        var r = row(group[0], selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: cal, names: names)
        guard group.count > 1 else { return r }
        r.count = group.count
        let first = r.calls[0]
        var unseen = r.unseen
        r.calls = [first]
        r.calls.reserveCapacity(group.count)
        for e in group.dropFirst() {
            let t = CallTimes(e)
            r.calls.append(RecentCall(
                callId: e.callId, line: callLine(e, t, time: cal.time(t.started)), transcript: e.transcriptValue,
                assistant: e.assistant?.outcomeValue, suspectedSpam: e.suspectedSpam
            ))
            if !unseen { unseen = Self.unseen(e, t, seenUpTo: seenUpTo) }
            if ReceptionistRules.urgent(e) { r.urgent = true }
            if e.suspectedSpam { r.suspectedSpam = true }
        }
        r.unseen = unseen
        r.transcript = TranscriptRules.mark(group)
        return r
    }

    /// A call's line in an opened row: "21:04 · rang 24 s · the caller hung up",
    /// "20:51 · talked 12 min", "22:04 · the assistant couldn't answer".
    static func callLine(_ e: HistoryEntry, _ cal: RecentsCalendar) -> String {
        let t = CallTimes(e)
        return callLine(e, t, time: cal.time(t.started))
    }

    static func callLine(_ e: HistoryEntry, _ t: CallTimes, time: String) -> String {
        let reason = CallRules.reasonText(e.endReasonValue, assistantAnswered: e.assistant != nil)
        let parts: [String?]
        if countsAsMissed(e) && e.endReasonValue == .quietHours {
            parts = [time, "didn't ring", "quiet hours"]
        } else if countsAsMissed(e) && e.endReasonValue == .assistantFailed && e.assistant == nil {
            // The phones may never have rung: the time and the reason only.
            parts = [time, reason]
        } else if countsAsMissed(e) {
            parts = [time, "rang \(duration((t.answered ?? t.ended).timeIntervalSince(t.started)))", reason]
        } else if let a = e.assistant {
            parts = [time, t.answered.map { "talked \(duration(t.ended.timeIntervalSince($0)))" }, ReceptionistRules.callLine(a.outcomeValue)]
        } else if let answered = t.answered {
            parts = [time, "talked \(duration(t.ended.timeIntervalSince(answered)))"]
        } else {
            parts = [time, reason]
        }
        return parts.compactMap { $0 }.joined(separator: " · ")
    }

    /// Recents' folding, a port of `contract.FoldHistory` (the Go tests, Android and these
    /// rules all run server/callsvc/contract/testdata/recents_folding.json). Walking the
    /// history newest first, an entry joins the row above when its number (shown: neither
    /// withheld nor unavailable, and not empty), direction, outcome, `device` (absent on
    /// both counts as equal) and the day `started_at` falls on in `timeZone` all equal those
    /// of the row's first entry; anything else starts a new row.
    public static func foldHistory(_ entries: [HistoryEntry], timeZone: TimeZone) -> [[HistoryEntry]] {
        let starts = entries.map { Timestamp.parse($0.startedAt) }
        let newest = starts.lazy.compactMap { $0 }.max() ?? Date()
        return foldHistory(entries, starts: starts, offsets: ZoneOffsets.around(timeZone, newest))
    }

    /// `foldHistory` with each entry's `started_at` read (nil: unreadable) and the zone's
    /// offsets: the local day of every entry is found once.
    static func foldHistory(_ entries: [HistoryEntry], starts: [Date?], offsets: ZoneOffsets) -> [[HistoryEntry]] {
        var groups: [[HistoryEntry]] = []
        // The local day of the newest group's first entry; nil when it has no time.
        var firstDay: Int?
        for (e, start) in zip(entries, starts) {
            let day = start.map { offsets.local($0).day }
            if let first = groups.last?.first, let firstDay, let day, firstDay == day, folds(first, e) {
                groups[groups.count - 1].append(e)
            } else {
                groups.append([e])
                firstDay = day
            }
        }
        return groups
    }

    /// Entry `e` may join the row that `first` started (the same day is checked apart).
    static func folds(_ first: HistoryEntry, _ e: HistoryEntry) -> Bool {
        first.remote.presentationValue == .allowed && e.remote.presentationValue == .allowed
            && first.remote.number.map { !$0.isEmpty && $0 == e.remote.number } == true
            && first.direction == e.direction && first.outcome == e.outcome && (first.device ?? "") == (e.device ?? "")
    }

    /// - Parameter fold: calls in a row fold into one row (`foldHistory`), after the Missed
    ///   filter.
    public static func sections(
        _ entries: [HistoryEntry], selfDeviceId: String?, seenUpTo: Date?, calendar: RecentsCalendar, missedOnly: Bool,
        names: ContactNames = .none, fold: Bool = false
    ) -> [RecentsSection] {
        var out: [RecentsSection] = []
        let shown = missedOnly ? entries.filter(countsAsMissed) : entries
        let groups = fold
            ? foldHistory(shown, starts: shown.map { Timestamp.parse($0.startedAt) }, offsets: calendar.clock.offsets)
            : shown.map { [$0] }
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
    public static func search(_ sections: [RecentsSection], _ query: String) -> [RecentsSection] {
        let q = SearchQuery(query)
        guard !q.isBlank else { return sections }
        return sections.compactMap { section in
            let rows = section.rows.filter { q.matches(name: $0.contactName ?? $0.title, number: $0.callBack) }
            return rows.isEmpty ? nil : RecentsSection(label: section.label, rows: rows)
        }
    }

    public static func title(number: String?, presentation: Presentation) -> String {
        if let number { return PhoneFormat.display(number) }
        if presentation == .restricted { return "Withheld number" }
        return "Unknown number"
    }

    /// After "Missed" in a row. A missed `assistant_failed` without the assistant's part: it
    /// couldn't answer (a send, Link's suspected spam send or an Assistant rule).
    static func missedSuffix(_ reason: EndReason?, assistantAnswered: Bool = false) -> String? {
        switch reason {
        case .assistantFailed where !assistantAnswered: "assistant couldn't answer"
        case .noDevices: "no phone reachable"
        case .lineBusy: "line busy"
        case .answerFailed, .cancelled: "answering didn't connect"
        case .serviceRestart: "server restarted"
        case .quietHours: "quiet hours"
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
    public static func duration(_ interval: TimeInterval) -> String {
        let s = max(0, Int(interval))
        if s < 60 { return "\(s) s" }
        let mins = (s + 30) / 60
        if mins < 60 { return "\(mins) min" }
        return "\(mins / 60) h " + String(format: "%02d", mins % 60) + " min"
    }

}
