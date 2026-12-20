import Foundation

/// One change the person makes to the Assistant section: sent as that one field, and made
/// again on the newer document after a `409`.
public enum ReceptionistChange: Sendable, Equatable {
    case enabled(Bool)
    case answerAfter(Int)
    case duringQuietHours(Bool)
    /// Suspected spam goes to the assistant (contract 4.19): only to a server that sends it.
    case spamToAssistant(Bool)

    /// The request's `receptionist` for this change alone.
    public var patch: ReceptionistPatch {
        switch self {
        case .enabled(let on): ReceptionistPatch(enabled: on)
        case .answerAfter(let s): ReceptionistPatch(answerAfterS: s)
        case .duringQuietHours(let on): ReceptionistPatch(duringQuietHours: on)
        case .spamToAssistant(let on): ReceptionistPatch(spamToAssistant: on)
        }
    }
}

/// The receptionist (contract 4.12, 4.16 and 5.6; docs/receptionist.md): the merge and notice
/// of the `receptionist` settings group, a port of `contract.MergeReceptionist` and
/// `contract.ReceptionistNotice` tested against server/callsvc/contract/testdata/
/// receptionist_rules.json, and every word the app shows about the assistant: Settings, the
/// call screens, Recents, a call's detail and the `assistant.message` notification, the same as
/// Android's. Pure: what the assistant learned (names, reasons, numbers) passes through and is
/// never logged.
public enum ReceptionistRules {
    public static let field = "receptionist"
    public static let answerAfterField = "receptionist.answer_after_s"
    public static let voiceField = "receptionist.voice"
    public static let minAnswerAfter = 10
    public static let maxAnswerAfter = 20
    /// A server that never stored the group: off, after 15 s, during quiet hours, and suspected
    /// spam to the assistant (contract.DefaultSpamToAssistant).
    public static let defaultReceptionist = Receptionist(enabled: false, answerAfterS: 15, duringQuietHours: true, spamToAssistant: true)
    /// Every delay Settings offers, shortest first: each second from 10 to 20.
    public static let delays = Array(minAnswerAfter...maxAnswerAfter)

    /// A whole number of seconds from 10 to 20.
    public static func validAnswerAfter(_ s: Int) -> Bool { (minAnswerAfter...maxAnswerAfter).contains(s) }

    /// contract.DefaultReceptionistVoice: the voice the owner chose (docs/ai-features.md).
    public static let defaultVoice = Receptionist.defaultVoice
    /// contract.ReceptionistVoices' ids, the default first: the voices a phone may choose.
    public static let voices = [defaultVoice]

    /// contract.ReceptionistVoiceValid: one of `voices`, exactly as written.
    public static func validVoice(_ id: String) -> Bool { voices.contains(id) }

    /// A patch merged into the stored group, or the field it fails on: no receptionist or an
    /// empty one is `invalid_field` on `receptionist`, then a delay outside 10 to 20 on
    /// `receptionist.answer_after_s`, then a voice that isn't one of `voices` on
    /// `receptionist.voice`. A field present replaces the stored one, an absent one is kept
    /// (the delay, the quiet-hours choice and the voice while off too; suspected spam to the
    /// assistant is merged the same way, whether or not the assistant is on).
    public static func merge(_ stored: Receptionist, _ patch: ReceptionistPatch?) -> Result<Receptionist, SettingsRefusal> {
        guard let patch, !patch.isEmpty else { return .failure(SettingsRefusal(field: field, reason: .nothingToChange)) }
        if let s = patch.answerAfterS, !validAnswerAfter(s) {
            return .failure(SettingsRefusal(field: answerAfterField, reason: .answerAfter))
        }
        if let v = patch.voice, !validVoice(v) {
            return .failure(SettingsRefusal(field: voiceField, reason: .voice))
        }
        return .success(Receptionist(
            enabled: patch.enabled ?? stored.enabled,
            answerAfterS: patch.answerAfterS ?? stored.answerAfterS,
            duringQuietHours: patch.duringQuietHours ?? stored.duringQuietHours,
            available: stored.available,
            voice: patch.voice ?? stored.voice,
            spamToAssistant: patch.spamToAssistant ?? stored.spamToAssistant
        ))
    }

    /// What the other phones are told: turned on, or a new delay, quiet-hours choice or voice
    /// while on, `receptionist_on`; turned off `receptionist_off`; nothing else. Suspected spam to
    /// the assistant never sends a notice (contract 4.12): every labelled call shows the label.
    public static func notice(_ before: Receptionist, _ after: Receptionist) -> ServerChange? {
        if before.enabled != after.enabled { return after.enabled ? .receptionistOn : .receptionistOff }
        var unspammed = before
        unspammed.spamToAssistant = after.spamToAssistant
        if after.enabled && unspammed != after { return .receptionistOn }
        return nil
    }

    // MARK: Settings

    public static let section = "Assistant"
    public static let switchTitle = "Assistant"
    /// A delay Link refuses (it shouldn't happen: the app offers only 10 to 20).
    public static let delayRefused = "Link can't use that delay."
    /// A voice Link refuses (it shouldn't happen: the app offers only Link's voices).
    public static let voiceRefused = "Link can't use that voice."

    /// Under the switch: "Answers calls you don't pick up after 15 s" or the off line.
    public static func switchLine(_ r: Receptionist) -> String {
        r.enabled ? "Answers calls you don't pick up after \(seconds(r.answerAfterS))" : "Off: calls you don't pick up go to voicemail"
    }

    /// The plain lines under the switch: who answers, that callers' voices go to OpenAI, what
    /// it does and never does, and that Link keeps what it answers (contract 4.16).
    public static let how =
        "When you don't answer, an assistant answers for you. "
        + "Callers talk to OpenAI, so their voices go to OpenAI. "
        + "It speaks Dutch unless the caller uses another language, says it's your assistant and never pretends to be you. "
        + "It takes a message or puts the caller through. "
        + "Link keeps the message and a transcript of each call it answers, even with Transcripts off."

    public static let answerAfterTitle = "Answer after"
    /// Under the delay: why it is at most 20 s.
    public static let answerAfterLine = DialingProfile.current == .nlOdido
        ? "Odido's voicemail takes over at 30 s, so the assistant answers before that."
        : "Choose a delay shorter than your carrier’s voicemail timeout."

    public static let quietHoursTitle = "Also during quiet hours"
    public static let quietHoursOn = "Answers at once while quiet hours apply. Its messages then wait in Recents without a notification."
    public static let quietHoursOff = "During quiet hours callers go to voicemail"

    public static func quietHoursLine(_ r: Receptionist) -> String { r.duringQuietHours ? quietHoursOn : quietHoursOff }

    /// "15 s", kept on one line.
    public static func seconds(_ s: Int) -> String { "\(s)\u{00A0}s" }

    // MARK: Calls

    /// Where calls are shown, while the assistant has a call (state `assistant`).
    public static let answering = "The assistant is answering"
    /// The incoming screen of a call the assistant put through.
    public static let screened = "Screened by the assistant"
    /// The ringing stopped because the assistant answered.
    public static let answered = "The assistant answered"
    public static let answeredLine = "It takes a message or puts the caller through"
    /// A put-through no one took: the call went back to the assistant.
    public static let back = "Back to the assistant"
    public static let backLine = "It takes a message"

    // MARK: Recents and the call's detail

    /// The outcome as Recents says it: "Message from Jan de Vries", "Put through", …
    public static func outcome(_ a: HistoryAssistant) -> String {
        switch a.outcomeValue {
        case .message: a.message?.callerName.flatMap(nonBlank).map { "Message from \($0)" } ?? "Message"
        case .putThrough: "Put through"
        case .noMessage: "No message"
        case .failed: "Assistant failed"
        case .unknown: "Assistant"
        }
    }

    /// The outcome as a sentence: the title of the detail's card.
    public static func outcomeTitle(_ o: AssistantOutcome) -> String {
        switch o {
        case .message: "The assistant took a message"
        case .putThrough: "The assistant put the call through"
        case .noMessage: "The assistant answered; no message"
        case .failed: "The assistant stopped working"
        case .unknown: "The assistant answered"
        }
    }

    /// One call of a folded row and the opened row's detail: "the assistant took a message".
    public static func callLine(_ o: AssistantOutcome) -> String {
        switch o {
        case .message: "the assistant took a message"
        case .putThrough: "put through by the assistant"
        case .noMessage: "the assistant answered, no message"
        case .failed: "the assistant stopped working"
        case .unknown: "the assistant answered"
        }
    }

    /// The assistant took an urgent message on this call.
    public static func urgent(_ e: HistoryEntry) -> Bool { e.assistant?.message?.urgent == true }

    /// The opened row's link to an assistant call's detail.
    public static let openMessage = "Read message"
    public static let open = "Assistant"

    public static let urgentMark = "Urgent"
    public static let name = "Name"
    public static let reason = "About"
    public static let callBackOn = "Call back on"
    public static let callBack = "Call back"
    /// The detail's title for an assistant call without its history entry yet.
    public static let title = "Call with the assistant"

    /// The call-back number as the detail shows it: "06 1234 5678".
    public static func callbackDisplay(_ number: String) -> String { PhoneFormat.display(number) }

    // MARK: The `assistant.message` push (contract 5.6)

    /// contract.AssistantAlertTitle and AssistantAlertBody: fixed, never the name, the number or
    /// the reason.
    public static let alertTitle = "The assistant took a message"
    public static let alertBody = "Open Link to read it."

    static func nonBlank(_ s: String) -> String? {
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        return t.isEmpty ? nil : t
    }
}

/// A call the assistant has (contract 4.16, state `assistant`), shown where calls are shown:
/// "The assistant is answering · Anna de Vries". This phone isn't on it and can't take it
/// over; it learns of it from the event stream.
public struct AssistantCallUi: Sendable, Equatable, CustomStringConvertible {
    public var callId: String
    public var number: String?
    public var contact: ContactMatch?
    public var withheld: Bool
    /// The Pixel labelled the call suspected spam (contract 4.19): "Suspected spam" shows next to
    /// the caller.
    public var suspectedSpam: Bool

    public init(callId: String, number: String? = nil, contact: ContactMatch? = nil, withheld: Bool = false, suspectedSpam: Bool = false) {
        self.callId = callId
        self.number = number
        self.contact = contact
        self.withheld = withheld
        self.suspectedSpam = suspectedSpam
    }

    /// The caller of a call view: its number (when shown), its contact, withheld, and the label.
    public init(_ v: CallView, contact: ContactMatch?) {
        self.init(
            callId: v.callId, number: v.remote.shownNumber, contact: contact, withheld: v.remote.presentationValue == .restricted,
            suspectedSpam: v.suspectedSpam
        )
    }

    /// "Anna de Vries", "06 1234 5678", "Withheld number", "Unknown number".
    public var who: String {
        if number != nil, let contact { return contact.name }
        if let number { return PhoneFormat.display(number) }
        return withheld ? "Withheld number" : "Unknown number"
    }

    /// The bar's text.
    public var text: String { "\(ReceptionistRules.answering) · \(who)" }

    /// Never the number or the name.
    public var description: String {
        "AssistantCallUi(\(callId), number: \(Redact.number(number)), named: \(contact != nil)\(suspectedSpam ? ", suspected spam" : ""))"
    }
}

/// The assistant's part of a call's detail, from its history entry: what came of it and, for a
/// message, who, what about and the number to call back. Shown first, above the transcript.
public struct AssistantDetail: Sendable, Equatable, CustomStringConvertible {
    /// "The assistant took a message", "The assistant put the call through", …
    public var title: String
    public var urgent: Bool
    public var name: String?
    public var reason: String?
    /// The call-back number as given: dialled like a typed number.
    public var callbackNumber: String?
    /// "06 1234 5678".
    public var callbackDisplay: String?
    /// The assistant took a message (outcome `message`), with or without its fields: the card
    /// offers Call back.
    public var message: Bool
    /// Why Link won't call `callbackNumber`, under it: "Premium-rate numbers can't be called from Link."
    public var callbackRefused: String?

    public init(
        title: String, urgent: Bool = false, name: String? = nil, reason: String? = nil, callbackNumber: String? = nil, callbackDisplay: String? = nil,
        message: Bool = false, callbackRefused: String? = nil
    ) {
        self.title = title
        self.urgent = urgent
        self.name = name
        self.reason = reason
        self.callbackNumber = callbackNumber
        self.callbackDisplay = callbackDisplay
        self.message = message
        self.callbackRefused = callbackRefused
    }

    /// The detail of an entry's assistant part: a message's fields only for outcome `message`,
    /// blank ones left out.
    public init(_ a: HistoryAssistant) {
        let m = a.outcomeValue == .message ? a.message : nil
        let number = m?.callbackNumber.flatMap(ReceptionistRules.nonBlank)
        self.init(
            title: ReceptionistRules.outcomeTitle(a.outcomeValue),
            urgent: m?.urgent == true,
            name: m?.callerName.flatMap(ReceptionistRules.nonBlank),
            reason: m?.reason.flatMap(ReceptionistRules.nonBlank),
            callbackNumber: number,
            callbackDisplay: number.map(ReceptionistRules.callbackDisplay),
            message: m != nil,
            callbackRefused: FollowUpRules.refusal(message: number)?.message
        )
    }

    /// Never the name, the reason or the number.
    public var description: String { "AssistantDetail(\(title), urgent: \(urgent), name: \(name != nil), reason: \(reason != nil), callback: \(callbackNumber != nil))" }
}
