import Foundation

/// The mark a Recents row shows for its calls' transcripts: quiet, and none for failed.
public enum TranscriptMark: Sendable, Equatable {
    case ready
    case pending
}

/// One turn of a call's conversation as the detail shows it.
public struct TranscriptTurn: Sendable, Equatable, Identifiable, CustomStringConvertible {
    public enum Who: Sendable, Equatable {
        case owner, remote, assistant
    }

    /// Its place in the conversation.
    public var id: Int
    public var who: Who
    /// "You", the contact's name or the number, or "Assistant".
    public var name: String
    /// "0:02", "1:04:09": from the start of the recording.
    public var time: String
    public var text: String

    public init(id: Int, who: Who, name: String, time: String, text: String) {
        self.id = id
        self.who = who
        self.name = name
        self.time = time
        self.text = text
    }

    /// Never the text: it is private.
    public var description: String { "TranscriptTurn(\(who), \(time))" }
}

/// Call transcripts (contract 4.12 and 4.14, docs/transcripts.md): the merge and notice of the
/// `transcripts` settings group, a port of `contract.MergeTranscripts` and
/// `contract.TranscriptsNotice` tested against server/callsvc/contract/testdata/
/// transcripts_rules.json, the marks in Recents, and every word Settings and the call's
/// detail show about them, the same as Android's. Pure: the text passes through and is never
/// logged.
public enum TranscriptRules {
    public static let field = "transcripts"
    /// A server that never stored the group: off.
    public static let defaultTranscripts = Transcripts(enabled: false)

    /// A patch merged into the stored group, or the field it fails on: no transcripts or an
    /// empty one is `invalid_field` on `transcripts`.
    public static func merge(_ stored: Transcripts, _ patch: TranscriptsPatch?) -> Result<Transcripts, SettingsRefusal> {
        guard let enabled = patch?.enabled else { return .failure(SettingsRefusal(field: field, reason: .nothingToChange)) }
        var next = stored
        next.enabled = enabled
        return .success(next)
    }

    /// What the other phones are told: `transcripts_on`, `transcripts_off`, or nothing when
    /// nothing changed.
    public static func notice(_ before: Transcripts, _ after: Transcripts) -> ServerChange? {
        guard before.enabled != after.enabled else { return nil }
        return after.enabled ? .transcriptsOn : .transcriptsOff
    }

    // MARK: Settings

    public static let section = "Calls"
    public static let switchTitle = "Transcripts"
    public static let switchOn = "Calls are recorded, transcribed and summarised at home"
    public static let switchOff = "Off: calls aren't recorded"

    /// Under the switch, on or off.
    public static func switchLine(_ t: Transcripts) -> String { t.enabled ? switchOn : switchOff }

    /// The plain lines under the switch: what happens, and what doesn't.
    public static let how =
        "Link records each call on both sides and has it transcribed and summarised on its own computer at home. "
        + "The audio is deleted afterwards. Nobody on the call hears an announcement."

    // MARK: Recents

    /// A history entry's own mark: ready and pending show; failed and none don't.
    public static func mark(_ e: HistoryEntry) -> TranscriptMark? {
        switch e.transcriptValue {
        case .ready?: .ready
        case .pending?: .pending
        default: nil
        }
    }

    /// A folded row's mark: ready when any call has one, else pending when any is on its way.
    public static func mark(_ entries: [HistoryEntry]) -> TranscriptMark? {
        let marks = entries.compactMap(mark)
        if marks.contains(.ready) { return .ready }
        if marks.contains(.pending) { return .pending }
        return nil
    }

    /// A call with a transcript in any state: its detail can open (failed says why there is none).
    public static func has(_ e: HistoryEntry) -> Bool { e.transcript != nil }

    /// The mark for VoiceOver, and the opened row's button while it's on its way.
    public static let markReady = "Transcript"
    public static let markPending = "Transcribing…"

    public static func markText(_ m: TranscriptMark) -> String {
        switch m {
        case .ready: markReady
        case .pending: markPending
        }
    }

    // MARK: The call's detail

    public static let title = "Call transcript"
    public static let summary = "Summary"
    public static let conversation = "Conversation"
    public static let open = "Transcript"
    public static let owner = "You"
    public static let assistant = "Assistant"
    /// The other party of a withheld or unknown number.
    public static let otherPerson = "Other person"

    public static let pending = "Transcribing at home…"
    public static let pendingLine = "The summary and transcript show here when they're ready."
    public static let failed = "No transcript"
    public static let failedLine = "Link couldn't make a transcript of this call."
    public static let notFound = "No transcript"
    public static let notFoundLine = "This call has no transcript, or it was deleted."
    public static let noSpeech = "No one spoke in this call."
    public static let cantReach = "Can't reach the Link server."
    public static let paused = "This phone is paused on the server."
    public static let tryAgain = "Try again"
    public static let copy = "Copy"
    public static let share = "Share"
    public static let copied = "Summary copied"

    /// Treat unknown speakers as the other party so they never appear as "You".
    public static func who(_ speaker: TranscriptSpeaker) -> TranscriptTurn.Who {
        switch speaker {
        case .owner: .owner
        case .assistant: .assistant
        case .remote, .unknown: .remote
        }
    }

    /// "0:02", "12:40", "1:04:09".
    public static func time(_ ms: Int64) -> String {
        let s = max(0, ms) / 1000
        let h = s / 3600
        let m = (s % 3600) / 60
        let sec = s % 60
        func two(_ n: Int64) -> String { n < 10 ? "0\(n)" : "\(n)" }
        return h > 0 ? "\(h):\(two(m)):\(two(sec))" : "\(m):\(two(sec))"
    }

    /// The other party's name in the conversation: the contact's name, the number as the app
    /// shows it elsewhere, or "Other person" without a number.
    public static func remoteName(_ e: HistoryEntry, names: ContactNames) -> String {
        guard let number = e.remote.shownNumber else { return otherPerson }
        return names.match(number)?.name ?? PhoneFormat.display(number)
    }

    /// The conversation, in the order Link sends it: each turn named "You", the other party
    /// (`remoteName`) or Assistant.
    public static func turns(_ t: TranscriptResponse, remoteName: String) -> [TranscriptTurn] {
        t.segments.enumerated().map { i, s in
            let who = who(s.speakerValue)
            let name = switch who {
            case .owner: owner
            case .remote: remoteName
            case .assistant: assistant
            }
            return TranscriptTurn(id: i, who: who, name: name, time: time(s.startMs), text: s.text)
        }
    }

    /// What a share of the summary carries: who and when, then the summary.
    public static func shareText(title: String, when: String?, summary: String) -> String {
        guard let when, !when.isEmpty else { return "\(title)\n\n\(summary)" }
        return "\(title) · \(when)\n\n\(summary)"
    }
}
