import Foundation

/// What the owner can do with a call's summary (the call's detail): call back through Link, or add a
/// reminder or a calendar event. Nothing happens by itself: a call back asks first, naming the
/// number and where it came from, and a reminder or an event opens filled in, every field
/// editable, and is saved only with Add. They go to this iPhone's Reminders or Calendar (and
/// wherever those sync); the summary goes with them only when the owner adds it to that one draft.
/// Link's server sees none of it. Both phones choose the same call-back number and read the same
/// dates (server/callsvc/contract/testdata/ai_follow_up.json).
public enum FollowUpRules {
    public enum Kind: String, Sendable, CaseIterable, Identifiable {
        case reminder, event
        public var id: String { rawValue }
    }

    /// Where the draft's date and time came from.
    public enum Suggestion: Sendable, Equatable {
        /// The summary states one date and time clearly; the draft starts then.
        case fromSummary
        /// The summary says something about when, but not clearly enough to use: the draft
        /// starts tomorrow at 09:00 and the sheet says why.
        case doubt(DateDoubt)
        /// Nothing about when: tomorrow at 09:00.
        case none
    }

    /// A reminder or event as the sheet fills it in.
    public struct Draft: Sendable, Equatable, Identifiable {
        public var kind: Kind
        /// Never from the summary: "Follow up with Sanne Visser".
        public var title: String
        /// the owner's own notes: who and when the call was, to change as he likes.
        public var notes: String
        /// The reminder's due time, or the event's start.
        public var start: Date
        /// The event's end; a reminder has none.
        public var end: Date
        /// The call's summary, kept apart: it goes into the saved notes only with
        /// `includeSummary`, which is off for every new draft.
        public var summary: String
        public var includeSummary: Bool
        public var suggestion: Suggestion

        public init(
            kind: Kind, title: String, notes: String, start: Date, end: Date, summary: String = "", includeSummary: Bool = false,
            suggestion: Suggestion = .none
        ) {
            self.kind = kind
            self.title = title
            self.notes = notes
            self.start = start
            self.end = end
            self.summary = summary
            self.includeSummary = includeSummary
            self.suggestion = suggestion
        }

        public var id: String { kind.rawValue }

        /// What iOS saves as the notes: the owner's notes, after the summary only when he added it.
        public var savedNotes: String {
            let mine = notes.trimmingCharacters(in: .whitespacesAndNewlines)
            guard includeSummary, !summary.isEmpty else { return mine }
            return mine.isEmpty ? summary : "\(summary)\n\n\(mine)"
        }

        /// Never the title, the notes or the summary.
        public var redacted: String {
            "\(kind.rawValue)(title=\(title.count) notes=\(notes.count) summary=\(includeSummary ? "added" : "left out"))"
        }
    }

    /// An event lasts this long unless the owner changes it (or the summary gives an end).
    public static let eventLength: TimeInterval = 30 * 60
    /// The default time: the next day at 09:00, in the phone's zone.
    public static let defaultHour = 9
    public static let maxTitle = 80

    /// The draft for `kind` from a call's summary. The date and time are the summary's only when
    /// it states them clearly (`appointment`), and still to come; otherwise the next day at 09:00.
    /// The title and notes never hold the summary; it is offered apart, off.
    public static func draft(_ kind: Kind, caller: String, summary: String, when: String?, now: Date, zone: TimeZone) -> Draft {
        var start = tomorrowMorning(now: now, zone: zone)
        var end = start.addingTimeInterval(eventLength)
        let suggestion: Suggestion
        switch appointment(in: summary, now: now, zone: zone) {
        case .at(let local, let until):
            if let at = local.date(in: zone) {
                start = at
                end = until.flatMap { $0.date(in: zone) }.flatMap { $0 > at ? $0 : nil } ?? at.addingTimeInterval(eventLength)
                suggestion = .fromSummary
            } else {
                suggestion = .doubt(.invalid)
            }
        case .doubt(let doubt): suggestion = .doubt(doubt)
        case .none: suggestion = .none
        }
        return Draft(
            kind: kind, title: clip("Follow up with \(caller)"), notes: about(caller: caller, when: when), start: start, end: end,
            summary: summary.trimmingCharacters(in: .whitespacesAndNewlines), suggestion: suggestion
        )
    }

    /// Who and when the call was: "Call with Sanne Visser, Today, 19:47 (Link)".
    public static func about(caller: String, when: String?) -> String {
        (when.map { "Call with \(caller), \($0)" } ?? "Call with \(caller)") + " (Link)"
    }

    /// Why the draft can't be added; nil when it can. A start or end the sheet shows at a time the
    /// clocks pass twice in `zone` (02:30 on the night they go back) is refused, never saved as
    /// one of the two: Reminders keeps a due time by the clock.
    public static func check(_ d: Draft, zone: TimeZone = .current) -> String? {
        if d.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "Add a title." }
        if happensTwice(d.start, zone: zone) { return repeatedStart }
        if d.kind == .event && d.end <= d.start { return "The end has to be after the start." }
        if d.kind == .event && happensTwice(d.end, zone: zone) { return repeatedEnd }
        return nil
    }

    /// `date` shows a date and time in `zone` that is two moments: the clocks go back over it.
    public static func happensTwice(_ date: Date, zone: TimeZone) -> Bool {
        LocalDateTime(date, in: zone).moments(in: zone).count > 1
    }

    public static let repeatedStart = "That time happens twice on this day: the clocks go back. Pick another time."
    public static let repeatedEnd = "The end happens twice on this day: the clocks go back. Pick another end."

    /// 09:00 on the day after `now`, in `zone`.
    public static func tomorrowMorning(now: Date, zone: TimeZone) -> Date {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = zone
        let today = cal.startOfDay(for: now)
        let tomorrow = cal.date(byAdding: .day, value: 1, to: today) ?? today.addingTimeInterval(86_400)
        return cal.date(bySettingHour: defaultHour, minute: 0, second: 0, of: tomorrow) ?? tomorrow.addingTimeInterval(TimeInterval(defaultHour * 3600))
    }

    /// At most 80 characters, ending in "…" when cut.
    public static func clip(_ s: String) -> String {
        s.count <= maxTitle ? s : String(s.prefix(maxTitle - 1)).trimmingCharacters(in: .whitespaces) + "…"
    }

    // MARK: Call back

    /// Where the call-back number came from.
    public enum CallBackSource: String, Sendable, Equatable {
        /// The number the caller left in the assistant's message (contract 4.16).
        case message
        /// The number the call came from, as the network showed it.
        case caller
    }

    /// The number Call back suggests (E.164, as Link would call it) and where it came from.
    public struct CallBack: Sendable, Equatable, CustomStringConvertible {
        public var number: String
        public var source: CallBackSource

        public init(number: String, source: CallBackSource) {
            self.number = number
            self.source = source
        }

        /// Never the number.
        public var description: String { "CallBack(\(source.rawValue))" }
    }

    /// The call back both phones suggest (contract 4.16): the assistant message's call-back number
    /// when Link may call it, else the number the call came from when it was shown and Link may
    /// call it, else none. Each goes through `NumberRules.normalizeOutbound`, the port of
    /// `contract.NormalizeOutbound`; nothing is ever taken from free text.
    public static func suggestedCallBack(message: String?, caller: String?) -> CallBack? {
        if let message, case .allowed(let e164) = NumberRules.normalizeOutbound(message) { return CallBack(number: e164, source: .message) }
        if let caller, case .allowed(let e164) = NumberRules.normalizeOutbound(caller) { return CallBack(number: e164, source: .caller) }
        return nil
    }

    /// The call back for a call in Recents: the message's number only when the assistant took a
    /// message, the caller's only when it wasn't withheld. The call's detail offers this one
    /// suggestion on the message's Call back and on Follow up's alike.
    public static func suggestedCallBack(_ e: HistoryEntry) -> CallBack? {
        let message = e.assistant.flatMap { $0.outcomeValue == .message ? $0.message?.callbackNumber : nil }
        return suggestedCallBack(message: message, caller: e.remote.shownNumber)
    }

    /// Why Link won't call the number the caller left in the message; nil when it may, or there is none.
    public static func refusal(message: String?) -> NumberRefusal? {
        guard let message, !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        if case .refused(let r) = NumberRules.normalizeOutbound(message) { return r }
        return nil
    }

    /// The message gave a number, but Call back calls the number the call came from: Link won't
    /// call the message's. The message's button then names the number it calls (`fallbackButton`).
    public static func fallsBack(message: String?, callBack: CallBack?) -> Bool {
        guard let message, !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        return callBack?.source == .caller
    }

    // MARK: Words

    public static let section = "Follow up"
    public static let callBack = "Call back"
    public static let reminder = "Reminder"
    public static let event = "Calendar"

    public static func kindTitle(_ k: Kind) -> String {
        switch k {
        case .reminder: "Reminder"
        case .event: "Calendar event"
        }
    }

    public static func sheetTitle(_ k: Kind) -> String {
        switch k {
        case .reminder: "New reminder"
        case .event: "New event"
        }
    }

    public static func addButton(_ k: Kind) -> String {
        switch k {
        case .reminder: "Add to Reminders"
        case .event: "Add to Calendar"
        }
    }

    /// Under the notes: where it is saved and syncs, and whether the summary goes with it.
    public static func whereLine(_ k: Kind, includeSummary: Bool) -> String {
        let place = switch k {
        case .reminder: "Saved in Reminders on this iPhone and in every account your reminders sync with, such as iCloud."
        case .event: "Saved in your default calendar on this iPhone and in every account it syncs with, such as iCloud, Google or Exchange."
        }
        let summary = includeSummary ? "The summary goes with it." : "The summary stays out unless you add it."
        return "\(place) \(summary) Link's server doesn't get it."
    }

    public static func added(_ k: Kind) -> String {
        switch k {
        case .reminder: "Added to Reminders"
        case .event: "Added to Calendar"
        }
    }

    public static func denied(_ k: Kind) -> String {
        switch k {
        case .reminder: "Link may not add reminders. Allow it in Settings › Apps › Link › Reminders."
        case .event: "Link may not add events. Allow it in Settings › Apps › Link › Calendars."
        }
    }

    public static let saveFailed = "Couldn't save it. Try again."
    public static let titleLabel = "Title"
    public static let dueLabel = "Remind me"
    public static let startsLabel = "Starts"
    public static let endsLabel = "Ends"
    public static let notesLabel = "Notes"
    public static let includeSummary = "Add the call's summary"
    public static func includeSummaryLine(_ on: Bool) -> String {
        on ? "It goes into the notes, above your own" : "Off: the notes say only who and when"
    }

    /// Under the date and time.
    public static func suggestionLine(_ s: Suggestion) -> String {
        switch s {
        case .fromSummary: "Date and time from the summary. Check them before you add it."
        case .doubt(let d): "\(doubtLine(d)) It's set to tomorrow at 09:00 until you change it."
        case .none: "The summary has no date, so it's set to tomorrow at 09:00."
        }
    }

    public static let doubtTitle = "Check the date and time"

    /// Why a date the summary mentions isn't filled in.
    public static func doubtLine(_ d: DateDoubt) -> String {
        switch d {
        case .cancelled: "The summary says it was cancelled or put off."
        case .tentative: "The summary isn't sure about it."
        case .negated: "The summary says there's no appointment."
        case .invalid: "The date or time in the summary doesn't exist."
        case .repeated: "The time in the summary happens twice that night, when the clocks go back."
        case .conflicting: "The summary mentions more than one date or time."
        case .ambiguous: "The summary's date or time can be read more than one way."
        case .noYear: "The summary doesn't say which year."
        case .past: "The date in the summary has passed."
        case .noTime: "The summary gives a date but no time."
        case .relative: "The summary names a day, not a date."
        case .noDate: "The summary gives a time but no date."
        }
    }

    /// The call back's question: on which number, and that Link places it. A name only for the
    /// number the call came from (it is that caller's); a number left in a message is named by
    /// itself, never by the caller or a contact.
    public static func callBackTitle(_ c: CallBack, caller: String) -> String {
        switch c.source {
        case .caller: "Call \(caller) back?"
        case .message: "Call \(PhoneFormat.display(c.number))?"
        }
    }

    /// The call back's number and where it came from.
    public static func callBackMessage(_ c: CallBack) -> String {
        let n = PhoneFormat.display(c.number)
        switch c.source {
        case .caller: return "\(n) is the number this call came from. Link calls it from your home number."
        case .message: return "\(n) is the number the caller left with the assistant. Link calls it from your home number."
        }
    }

    /// Under Follow up's buttons: which number Call back uses.
    public static func callBackLine(_ c: CallBack) -> String {
        let n = PhoneFormat.display(c.number)
        switch c.source {
        case .caller: return "Call back uses \(n), the number that called."
        case .message: return "Call back uses \(n), left with the assistant."
        }
    }

    public static let callBackConfirm = "Call"

    /// The message's Call back when it falls back to the number the call came from:
    /// "Call 06 1234 5678 instead". It asks first, as every Call back does.
    public static func fallbackButton(_ c: CallBack) -> String { "Call \(PhoneFormat.display(c.number)) instead" }

    /// Under that button.
    public static let fallbackNote = "The number this call came from, not the one in the message."
}
