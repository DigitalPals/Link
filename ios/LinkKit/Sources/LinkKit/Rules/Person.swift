import Foundation

/// Whose page is open: a contact (by its address-book id), or a number that isn't one.
public enum PersonRef: Hashable, Sendable {
    case contact(String)
    case number(String)
}

/// One number on a person page.
public struct PersonNumber: Sendable, Equatable, Identifiable, Hashable {
    public var id: String { number }
    /// As the address book has it, or E.164 for a number that isn't a contact.
    public var number: String
    /// The address book's label, else "Mobile" or "Landline".
    public var label: String?
    public var favourite: Bool
    /// Why Link can't call it; nil when it can.
    public var refusal: NumberRefusal?

    public init(number: String, label: String? = nil, favourite: Bool = false, refusal: NumberRefusal? = nil) {
        self.number = number
        self.label = label
        self.favourite = favourite
        self.refusal = refusal
    }

    public var callable: Bool { refusal == nil }
    /// The number to call, text or star (`+31 (0)6…` and extensions read right).
    public var dialable: String { ContactNumber.dialable(number) }
    /// "06 1234 5678".
    public var shown: String { ContactText.number(number) }
}

/// What a person page shows.
public struct PersonInfo: Sendable, Equatable {
    /// The page's own reference: a number that became a contact refers to the contact.
    public var ref: PersonRef
    /// The contact's name; nil for a number that isn't a contact.
    public var name: String?
    public var contactId: String?
    public var numbers: [PersonNumber]
    /// Every call and text with these numbers, newest first.
    public var timeline: [TimelineItem]

    public init(ref: PersonRef, name: String? = nil, contactId: String? = nil, numbers: [PersonNumber], timeline: [TimelineItem] = []) {
        self.ref = ref
        self.name = name
        self.contactId = contactId
        self.numbers = numbers
        self.timeline = timeline
    }

    /// Call, Message and the star act on this one: the first number Link can call, else
    /// the first.
    public var main: PersonNumber? { numbers.first(where: \.callable) ?? numbers.first }
    /// The name, or the number in the Dutch format.
    public var title: String { name ?? numbers.first.map(\.shown) ?? "" }
}

/// One call or text on a person page's "Calls and texts".
public struct TimelineItem: Sendable, Equatable, Identifiable {
    public enum Kind: Sendable, Equatable {
        case call(RowIcon)
        case textReceived
        case textSent
    }

    /// The call id or the message id.
    public var id: String
    public var kind: Kind
    /// "Missed call", "Outgoing call · 12 min", "“Ben er om 8 uur”".
    public var title: String
    /// "Mobile", "Answered on Galaxy Z Fold8", "Text received".
    public var detail: String
    /// "21:04" today, else "Yesterday", "Monday", "1 Dec".
    public var time: String
    public var missed: Bool
    public var at: Date
    /// A call's transcript, in any state: the row opens it. Nil for texts and calls without one.
    public var transcript: TranscriptState?
    /// What came of a call the assistant answered: the row opens its detail. Nil otherwise.
    public var assistant: AssistantOutcome?
    /// The assistant took an urgent message on this call.
    public var urgent: Bool

    public init(
        id: String, kind: Kind, title: String, detail: String, time: String, missed: Bool = false, at: Date, transcript: TranscriptState? = nil,
        assistant: AssistantOutcome? = nil, urgent: Bool = false
    ) {
        self.id = id
        self.kind = kind
        self.title = title
        self.detail = detail
        self.time = time
        self.missed = missed
        self.at = at
        self.transcript = transcript
        self.assistant = assistant
        self.urgent = urgent
    }

    /// The row opens the call's detail: a transcript in any state, or the assistant answered.
    public var opensDetail: Bool { transcript != nil || assistant != nil }

    /// The quiet mark after the row's detail: ready or on its way; nil for failed and none.
    public var transcriptMark: TranscriptMark? {
        switch transcript {
        case .ready?: .ready
        case .pending?: .pending
        default: nil
        }
    }
}

/// The person page: who it is for a number, and their calls and texts.
public enum PersonRules {
    /// How many calls and texts the page shows before "Show all".
    public static let shown = 20

    /// The page for a number: its contact's page when it is one, else the number's own.
    public static func ref(for number: String, names: ContactNames) -> PersonRef {
        if let person = names.person(for: number) { return .contact(person.id) }
        return .number(number)
    }

    /// A person page: the contact (by id, or the contact a number belongs to now, such as
    /// one just created from it), or the number alone; nil for a contact that's gone. Each
    /// number with its label (else "Mobile" or "Landline"), whether it's a favourite and why
    /// Link can't call it; then the calls and texts.
    public static func info(
        _ ref: PersonRef, names: ContactNames, favourites: [String], history: [HistoryEntry], messages: [SMSMessage],
        selfDeviceId: String?, calendar: RecentsCalendar
    ) -> PersonInfo? {
        let person: ContactPerson?
        let number: String?
        switch ref {
        case .contact(let id):
            guard let p = names.person(id: id) else { return nil }
            person = p
            number = nil
        case .number(let n):
            person = names.person(for: n)
            number = n
        }
        let favouriteKeys = Set(favourites.compactMap(ContactNumber.key))
        let phones = person?.phones ?? [ContactPhone(number ?? "")]
        let numbers = phones.map { phone in
            let dialable = ContactNumber.dialable(phone.number)
            let refusal: NumberRefusal? = switch NumberRules.normalizeOutbound(dialable) {
            case .allowed: nil
            case .refused(let r): r
            }
            return PersonNumber(
                number: phone.number, label: phone.label ?? PhoneFormat.kindLabel(dialable),
                favourite: ContactNumber.key(phone.number).map(favouriteKeys.contains) ?? false, refusal: refusal
            )
        }
        var labels: [String: String] = [:]
        if numbers.count > 1 {
            for n in numbers { if let key = ContactNumber.key(n.number), let label = n.label, labels[key] == nil { labels[key] = label } }
        }
        let items = timeline(
            numbers: phones.map(\.number), history: history, messages: messages, selfDeviceId: selfDeviceId, calendar: calendar, labels: labels
        )
        return PersonInfo(ref: person.map { .contact($0.id) } ?? ref, name: person?.name, contactId: person?.id, numbers: numbers, timeline: items)
    }

    /// Calls and texts whose number has the same contact key as one of `numbers`, newest
    /// first, from both phones. `labels` (contact key → label) names which number it was
    /// when a person has several.
    public static func timeline(
        numbers: [String], history: [HistoryEntry], messages: [SMSMessage], selfDeviceId: String?, calendar cal: RecentsCalendar,
        labels: [String: String] = [:]
    ) -> [TimelineItem] {
        let keys = Set(numbers.compactMap(ContactNumber.key))
        guard !keys.isEmpty else { return [] }
        var out: [TimelineItem] = []
        for e in history {
            guard let n = e.remote.shownNumber, let key = ContactNumber.key(n), keys.contains(key) else { continue }
            out.append(call(e, selfDeviceId: selfDeviceId, calendar: cal, label: labels[key]))
        }
        for m in messages {
            guard let key = ContactNumber.key(m.peer), keys.contains(key) else { continue }
            out.append(text(m, selfDeviceId: selfDeviceId, calendar: cal, label: labels[key]))
        }
        return out.sorted { $0.at != $1.at ? $0.at > $1.at : $0.id < $1.id }
    }

    static func call(_ e: HistoryEntry, selfDeviceId: String?, calendar cal: RecentsCalendar, label: String?) -> TimelineItem {
        let started = Timestamp.parse(e.startedAt) ?? Date(timeIntervalSince1970: 0)
        let ended = Timestamp.parse(e.endedAt) ?? started
        let talk = Timestamp.parse(e.answeredAt).map { RecentsRules.duration(ended.timeIntervalSince($0)) }
        let who = e.handledBy.map { $0.deviceId == selfDeviceId ? "This phone" : $0.name }
        let title: String
        var detail: [String?]
        switch e.outcomeValue {
        case .answered:
            title = ["Incoming call", talk].compactMap { $0 }.joined(separator: " · ")
            detail = [e.assistant.map(ReceptionistRules.outcome), who.map { $0 == "This phone" ? $0 : "Answered on \($0)" }]
        case .missed where e.deviceValue == .declined:
            title = "Declined call"
            detail = ["Declined on this phone"]
        case .missed:
            title = "Missed call"
            detail = [RecentsRules.missedSuffix(e.endReasonValue, assistantAnswered: e.assistant != nil)]
        case .declined:
            title = "Declined call"
            detail = []
        case .completed:
            title = ["Outgoing call", talk].compactMap { $0 }.joined(separator: " · ")
            detail = [who]
        case .notConnected:
            title = "Outgoing call · \(RecentsRules.notConnected(e.endReasonValue))"
            detail = [who]
        case .assistant:
            title = e.assistant.map(ReceptionistRules.outcome) ?? ReceptionistRules.open
            detail = [ReceptionistRules.answered]
        case .unknown:
            title = e.directionValue == .outbound ? "Outgoing call" : "Incoming call"
            detail = []
        }
        detail.append(label)
        return TimelineItem(
            id: e.callId, kind: .call(RecentsRules.icon(e)), title: title, detail: detail.compactMap { $0 }.joined(separator: " · "),
            time: when(started, cal), missed: RecentsRules.countsAsMissed(e), at: started, transcript: e.transcriptValue,
            assistant: e.assistant?.outcomeValue, urgent: ReceptionistRules.urgent(e)
        )
    }

    static func text(_ m: SMSMessage, selfDeviceId: String?, calendar cal: RecentsCalendar, label: String?) -> TimelineItem {
        let at = Timestamp.parse(m.createdAt) ?? Date(timeIntervalSince1970: 0)
        let inbound = m.directionValue == .inbound
        let body = m.body.split(whereSeparator: \.isNewline).joined(separator: " ")
        let by = m.sentBy.map { $0.deviceId == selfDeviceId ? "This phone" : $0.name }
        let detail: [String?] = inbound ? ["Text received", label] : ["Text sent", by, label]
        return TimelineItem(
            id: m.messageId, kind: inbound ? .textReceived : .textSent, title: "“\(body)”",
            detail: detail.compactMap { $0 }.joined(separator: " · "), time: when(at, cal), at: at
        )
    }

    /// "21:04" today, else the day as Recents names it.
    static func when(_ date: Date, _ cal: RecentsCalendar) -> String {
        let local = cal.clock.local(date)
        let label = cal.dayLabel(day: local.day)
        return label == "Today" ? CivilText.time(local.second) : label
    }
}
