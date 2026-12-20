import Foundation

// Call transcripts (contract 4.12 and 4.14, docs/transcripts.md): while the shared setting is
// on, Link records each call, has it transcribed and summarised at home, and gives the apps
// the result. Transcripts and summaries are private: kept in memory only, never logged.

/// A call's transcript state, in its history entry and in `GET /v1/calls/{call_id}/transcript`.
public enum TranscriptState: String, Sendable, CaseIterable {
    /// Recorded; waiting for the worker, or the worker is on it.
    case pending
    /// Stored, with the summary and the conversation; the audio is deleted.
    case ready
    /// No transcript could be made; the audio is deleted.
    case failed
    case unknown
}

/// Who spoke a segment: the owner (`owner`), the other party (`remote`), or the AI receptionist
/// that answered for the owner (`assistant`, a later feature).
public enum TranscriptSpeaker: String, Sendable, CaseIterable {
    case owner, remote, assistant, unknown
}

/// The `transcripts` group of the shared settings: off by default. A server that never stored
/// it answers off.
public struct Transcripts: Codable, Sendable, Equatable {
    public var enabled: Bool

    public init(enabled: Bool) {
        self.enabled = enabled
    }
}

/// The fields of the transcripts group a `PATCH` changes.
public struct TranscriptsPatch: Codable, Sendable, Equatable {
    public var enabled: Bool?

    public init(enabled: Bool? = nil) {
        self.enabled = enabled
    }

    public var isEmpty: Bool { enabled == nil }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(enabled, forKey: .enabled)
    }
}

/// One turn of the conversation: milliseconds from the start of the recording.
public struct TranscriptSegment: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case speaker
        case startMs = "start_ms"
        case endMs = "end_ms"
        case text
    }

    public var speaker: String
    public var startMs: Int64
    public var endMs: Int64
    public var text: String

    public init(speaker: String, startMs: Int64, endMs: Int64, text: String) {
        self.speaker = speaker
        self.startMs = startMs
        self.endMs = endMs
        self.text = text
    }

    public var speakerValue: TranscriptSpeaker { wire(speaker, TranscriptSpeaker.unknown) }
}

/// `GET /v1/calls/{call_id}/transcript`. `language` and `summary` come only while `ready`
/// (`summary` is absent for a call without speech); `segments` is empty unless `ready`.
/// `editable` says the segments can be corrected (absent from an older server: they can't), and
/// `summary_pending` that a new summary is on its way after a correction or a regenerate; the
/// transcript stays `ready` meanwhile and a `transcript` event says when it is done.
public struct TranscriptResponse: Codable, Sendable, Equatable, CustomStringConvertible {
    enum CodingKeys: String, CodingKey {
        case callId = "call_id"
        case state, language, summary, segments, editable
        case summaryPending = "summary_pending"
    }

    public var callId: String
    public var state: String
    public var language: String?
    public var summary: String?
    public var segments: [TranscriptSegment]
    public var editable: Bool?
    public var summaryPending: Bool?

    public init(
        callId: String, state: String, language: String? = nil, summary: String? = nil, segments: [TranscriptSegment] = [],
        editable: Bool? = nil, summaryPending: Bool? = nil
    ) {
        self.callId = callId
        self.state = state
        self.language = language
        self.summary = summary
        self.segments = segments
        self.editable = editable
        self.summaryPending = summaryPending
    }

    /// Ready, and Link takes corrections of its segments.
    public var canEdit: Bool { stateValue == .ready && editable == true }
    /// A new summary is being made: the old one (if any) is out of date.
    public var summaryUpdating: Bool { stateValue == .ready && summaryPending == true }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        callId = try c.decode(String.self, forKey: .callId)
        state = try c.decode(String.self, forKey: .state)
        language = try c.decodeIfPresent(String.self, forKey: .language)
        summary = try c.decodeIfPresent(String.self, forKey: .summary)
        segments = try c.decodeIfPresent([TranscriptSegment].self, forKey: .segments) ?? []
        editable = try c.decodeIfPresent(Bool.self, forKey: .editable)
        summaryPending = try c.decodeIfPresent(Bool.self, forKey: .summaryPending)
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(callId, forKey: .callId)
        try c.encode(state, forKey: .state)
        try c.encodeIfPresent(language, forKey: .language)
        try c.encodeIfPresent(summary, forKey: .summary)
        try c.encode(segments, forKey: .segments)
        try c.encodeIfPresent(editable, forKey: .editable)
        try c.encodeIfPresent(summaryPending, forKey: .summaryPending)
    }

    public var stateValue: TranscriptState { wire(state, TranscriptState.unknown) }

    /// Never the summary or the text: they are private.
    public var description: String { "TranscriptResponse(\(callId), \(state), \(segments.count) segments)" }
}

/// The event stream's `transcript` event: a call's transcript changed state. The call id and
/// the state only, never text.
public struct TranscriptEvent: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case callId = "call_id"
        case state
    }

    public var callId: String
    public var state: String

    public init(callId: String, state: String) {
        self.callId = callId
        self.state = state
    }

    public var stateValue: TranscriptState { wire(state, TranscriptState.unknown) }
}

/// `PUT /v1/calls/{call_id}/transcribe` (contract 4.14): record this call for a transcript, or not.
public struct TranscribeRequest: Codable, Sendable, Equatable {
    public var enabled: Bool

    public init(enabled: Bool) {
        self.enabled = enabled
    }
}

/// The 200 answer to `PUT /v1/calls/{call_id}/transcribe`: the call as this phone sees it now.
public struct TranscribeResponse: Codable, Sendable, Equatable {
    public var call: CallView
}

/// `PATCH /v1/calls/{call_id}/transcript`: one segment corrected, or a new summary asked for.
/// A correction names the segment by `index` (from 0) and carries its text as this phone shows
/// it (`expected`): a transcript changed meanwhile answers `409 transcript_changed`. `remember`
/// is a name or word to spell this way in later transcripts too, only when the owner asks for it.
/// Never logged: the texts are private.
public enum TranscriptEditRequest: Encodable, Sendable, Equatable, CustomStringConvertible {
    case segment(index: Int, expected: String, text: String, remember: String?)
    case regenerate

    enum CodingKeys: String, CodingKey {
        case index, expected, text, remember, regenerate
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        switch self {
        case .segment(let index, let expected, let text, let remember):
            try c.encode(index, forKey: .index)
            try c.encode(expected, forKey: .expected)
            try c.encode(text, forKey: .text)
            try c.encodeIfPresent(remember, forKey: .remember)
        case .regenerate:
            try c.encode(true, forKey: .regenerate)
        }
    }

    /// Never the text.
    public var description: String {
        switch self {
        case .segment(let index, _, _, let remember): "TranscriptEditRequest(segment \(index), remember: \(remember != nil))"
        case .regenerate: "TranscriptEditRequest(regenerate)"
        }
    }
}

/// `GET` and `PUT /v1/vocabulary`: the owner's own spellings of names and words, used by every
/// transcript made at home. Kept on Link apart from the calls, so they stay when calls are
/// deleted. A `PUT` sends the whole new list with the version it was made from; a list changed
/// meanwhile answers `409 vocabulary_changed`. Never logged.
public struct Vocabulary: Codable, Sendable, Equatable, CustomStringConvertible {
    public var version: Int64
    public var terms: [String]

    public init(version: Int64, terms: [String]) {
        self.version = version
        self.terms = terms
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decode(Int64.self, forKey: .version)
        terms = try c.decodeIfPresent([String].self, forKey: .terms) ?? []
    }

    /// Never the terms.
    public var description: String { "Vocabulary(version \(version), \(terms.count) terms)" }
}
