import Foundation

// The receptionist (contract 4.12, 4.16 and 5.6; docs/receptionist.md): with the shared setting
// on, an AI assistant answers the inbound calls nobody picked up. It takes a message, or puts
// the caller through and the phones ring again. What the caller told it (a name, a reason, a
// call-back number) reaches the phones only in authenticated API answers, never in a push, and
// is never logged: every type here prints without it.

/// The `receptionist` group of the shared settings: off by default, answering after 15 s, and
/// during quiet hours, with suspected spam going to the assistant. A server that never stored it
/// answers that default.
public struct Receptionist: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case enabled
        case answerAfterS = "answer_after_s"
        case duringQuietHours = "during_quiet_hours"
        case available
        case voice
        case spamToAssistant = "spam_to_assistant"
    }

    /// contract.DefaultReceptionistVoice: the voice of a server that never stored one, and of a
    /// server older than the voice.
    public static let defaultVoice = "cedar"

    public var enabled: Bool
    /// Seconds of ringing before the assistant answers: a whole number from 10 to 20.
    public var answerAfterS: Int
    /// It also answers, at once, the calls that arrive while quiet hours apply.
    public var duringQuietHours: Bool
    /// Read-only: Link can run the assistant (it has an OpenAI key), so a ringing call can be
    /// sent to it. False from a server older than that. Never sent in a `PATCH`.
    public var available: Bool
    /// The voice the assistant speaks with: one of GET /v1/assistant/voices.
    public var voice: String
    /// A ringing call the Pixel labels suspected spam goes to the assistant (contract 4.19): on
    /// by default, whether or not `enabled`. Nil from a server older than that: its switch
    /// hides, and a `PATCH` never carries it (that server would refuse it).
    public var spamToAssistant: Bool?

    public init(enabled: Bool, answerAfterS: Int, duringQuietHours: Bool, available: Bool = false,
                voice: String = Receptionist.defaultVoice, spamToAssistant: Bool? = nil) {
        self.enabled = enabled
        self.answerAfterS = answerAfterS
        self.duringQuietHours = duringQuietHours
        self.available = available
        self.voice = voice
        self.spamToAssistant = spamToAssistant
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        enabled = try c.decode(Bool.self, forKey: .enabled)
        answerAfterS = try c.decode(Int.self, forKey: .answerAfterS)
        duringQuietHours = try c.decode(Bool.self, forKey: .duringQuietHours)
        available = try c.decodeIfPresent(Bool.self, forKey: .available) ?? false
        voice = try c.decodeIfPresent(String.self, forKey: .voice) ?? Receptionist.defaultVoice
        spamToAssistant = try c.decodeIfPresent(Bool.self, forKey: .spamToAssistant)
    }
}

/// The fields of the receptionist group a `PATCH` changes: only those present are sent.
public struct ReceptionistPatch: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case enabled
        case answerAfterS = "answer_after_s"
        case duringQuietHours = "during_quiet_hours"
        case voice
        case spamToAssistant = "spam_to_assistant"
    }

    public var enabled: Bool?
    public var answerAfterS: Int?
    public var duringQuietHours: Bool?
    public var voice: String?
    /// Suspected spam to the assistant (contract 4.19): sent only to a server whose
    /// `receptionist` carries `spam_to_assistant`.
    public var spamToAssistant: Bool?

    public init(enabled: Bool? = nil, answerAfterS: Int? = nil, duringQuietHours: Bool? = nil, voice: String? = nil,
                spamToAssistant: Bool? = nil) {
        self.enabled = enabled
        self.answerAfterS = answerAfterS
        self.duringQuietHours = duringQuietHours
        self.voice = voice
        self.spamToAssistant = spamToAssistant
    }

    public var isEmpty: Bool { enabled == nil && answerAfterS == nil && duringQuietHours == nil && voice == nil && spamToAssistant == nil }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(enabled, forKey: .enabled)
        try c.encodeIfPresent(answerAfterS, forKey: .answerAfterS)
        try c.encodeIfPresent(duringQuietHours, forKey: .duringQuietHours)
        try c.encodeIfPresent(voice, forKey: .voice)
        try c.encodeIfPresent(spamToAssistant, forKey: .spamToAssistant)
    }
}

/// What the assistant learned before it put the caller through: the caller's name and the
/// reason for the call, as the caller said them, each absent when it didn't learn it.
public struct AssistantScreening: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case callerName = "caller_name"
        case reason
    }

    public var callerName: String?
    public var reason: String?

    public init(callerName: String? = nil, reason: String? = nil) {
        self.callerName = callerName
        self.reason = reason
    }

    /// Never the name or the reason.
    public var description: String { "AssistantScreening(name: \(callerName != nil), reason: \(reason != nil))" }
}

/// The assistant's part in a call it answered (`CallView.assistant`): when it answered and,
/// from the put-through on, the screening the ringing phones show.
public struct CallAssistant: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case answeredAt = "answered_at"
        case screening
    }

    public var answeredAt: String
    public var screening: AssistantScreening?

    public init(answeredAt: String, screening: AssistantScreening? = nil) {
        self.answeredAt = answeredAt
        self.screening = screening
    }

    public var description: String { "CallAssistant(\(answeredAt), \(screening.map(\.description) ?? "no screening"))" }
}

/// What came of a call the assistant answered.
public enum AssistantOutcome: String, Sendable, CaseIterable {
    /// It took a message (even when it stopped working afterwards).
    case message
    /// It put the caller through and a phone took the call.
    case putThrough = "put_through"
    /// The call ended without a message.
    case noMessage = "no_message"
    /// It stopped working before it took a message.
    case failed
    case unknown
}

/// The message the assistant took: the caller's name, the reason and a number to call back,
/// each as the caller gave them and absent when not given, and whether it is urgent.
/// `callbackNumber` holds digits with a leading + when the caller gave one; it is dialled like
/// a typed number.
public struct AssistantMessage: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case callerName = "caller_name"
        case reason
        case callbackNumber = "callback_number"
        case urgent
    }

    public var callerName: String?
    public var reason: String?
    public var callbackNumber: String?
    public var urgent: Bool

    public init(callerName: String? = nil, reason: String? = nil, callbackNumber: String? = nil, urgent: Bool = false) {
        self.callerName = callerName
        self.reason = reason
        self.callbackNumber = callbackNumber
        self.urgent = urgent
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        callerName = try c.decodeIfPresent(String.self, forKey: .callerName)
        reason = try c.decodeIfPresent(String.self, forKey: .reason)
        callbackNumber = try c.decodeIfPresent(String.self, forKey: .callbackNumber)
        urgent = try c.decodeIfPresent(Bool.self, forKey: .urgent) ?? false
    }

    /// Never the name, the reason or the number.
    public var description: String {
        "AssistantMessage(name: \(callerName != nil), reason: \(reason != nil), number: \(callbackNumber != nil), urgent: \(urgent))"
    }
}

/// The assistant's part in an ended call (`HistoryEntry.assistant`): when it answered, what
/// came of it, and the message, set exactly when the outcome is `message`.
public struct HistoryAssistant: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case answeredAt = "answered_at"
        case outcome
        case message
    }

    public var answeredAt: String
    public var outcome: String
    public var message: AssistantMessage?

    public init(answeredAt: String, outcome: String, message: AssistantMessage? = nil) {
        self.answeredAt = answeredAt
        self.outcome = outcome
        self.message = message
    }

    public var outcomeValue: AssistantOutcome { wire(outcome, AssistantOutcome.unknown) }

    public var description: String { "HistoryAssistant(\(answeredAt), \(outcome), \(message.map(\.description) ?? "no message"))" }
}

// Sending a call to the assistant, the live transcript and picking up (contract 4.16).

/// `POST /v1/calls/{call_id}/assistant`: the caller's given name from this phone's contacts,
/// so the assistant can greet them, and the ring Decline was pressed on (contract 4.2, "Rings");
/// both nil send `{}`. The name goes only into the assistant's prompt.
public struct AssistantRequest: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case firstName = "first_name"
        case ring
    }

    public var firstName: String?
    public var ring: Int?

    public init(firstName: String? = nil, ring: Int? = nil) {
        self.firstName = firstName
        self.ring = ring
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(firstName, forKey: .firstName)
        try c.encodeIfPresent(ring, forKey: .ring)
    }

    /// Never the name.
    public var description: String { "AssistantRequest(name: \(firstName != nil), ring: \(ring.map(String.init) ?? "none"))" }
}

/// The 200 answer to `POST /v1/calls/{call_id}/assistant`: the call as this phone sees it now.
public struct AssistantResponse: Codable, Sendable, Equatable {
    public var call: CallView
}

/// One turn of the live transcript: `index` dense from 0; `text` only grows until `final`.
public struct LiveSegment: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case index
        case speaker
        case startMs = "start_ms"
        case text
        case `final`
    }

    public var index: Int
    /// `remote` or `assistant`.
    public var speaker: String
    /// Milliseconds from when the assistant answered.
    public var startMs: Int64
    public var text: String
    public var `final`: Bool

    public init(index: Int, speaker: String, startMs: Int64, text: String, `final`: Bool) {
        self.index = index
        self.speaker = speaker
        self.startMs = startMs
        self.text = text
        self.final = `final`
    }

    public var speakerValue: TranscriptSpeaker { wire(speaker, TranscriptSpeaker.unknown) }

    /// Never the text: it is private.
    public var description: String { "LiveSegment(\(index), \(speaker), \(startMs), final: \(final))" }
}

/// `GET /v1/calls/{call_id}/live-transcript`: every segment so far, in index order.
public struct LiveTranscript: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case callId = "call_id"
        case segments
    }

    public var callId: String
    public var segments: [LiveSegment]

    public init(callId: String, segments: [LiveSegment]) {
        self.callId = callId
        self.segments = segments
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        callId = try c.decode(String.self, forKey: .callId)
        segments = try c.decodeIfPresent([LiveSegment].self, forKey: .segments) ?? []
    }
}

/// The `live_transcript` event: only the new or changed segments of `callId`. The app puts each
/// in place by its index, and reads `LiveTranscript` again after hello or a gap.
public struct LiveTranscriptEvent: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case callId = "call_id"
        case segments
    }

    public var callId: String
    public var segments: [LiveSegment]

    public init(callId: String, segments: [LiveSegment]) {
        self.callId = callId
        self.segments = segments
    }
}
