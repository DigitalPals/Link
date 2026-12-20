import Foundation

// The hand-off to the assistant on iOS (contract 4.14 and 4.16): Decline sends a ringing call to
// it, the live transcript of what it says, picking the call up, and the per-call Transcribe
// switch. Pure rules and words; what is said passes through and is never logged.

extension ReceptionistRules {
    // MARK: Decline sends to the assistant

    /// Settings › Assistant: this iPhone's own choice (CallKit's screen has no room for another
    /// button, so Decline does it). On by default, shown while Link can run the assistant.
    public static let declineTitle = "Decline sends to the assistant"

    public static func declineLine(_ on: Bool) -> String {
        on ? "Decline lets the assistant answer the call" : "Decline only stops this iPhone ringing"
    }

    /// The ringing stopped because this phone sent the call to the assistant.
    public static let sent = "Sent to the assistant"

    /// contract.MaxAssistantFirstNameRunes.
    public static let maxFirstName = 40

    /// The contact's first name as the assistant gets it: trimmed, 1 to 40 characters on one
    /// line (as `contract.AssistantRequest.Validate`); nil for none, or one Link would refuse.
    public static func firstName(_ raw: String?) -> String? {
        guard let raw else { return nil }
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, name.unicodeScalars.count <= maxFirstName else { return nil }
        let refused = name.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) || $0 == "\u{FFFD}" }
        return refused ? nil : name
    }

    // MARK: The screened ring on CallKit's screen

    /// The longest caller line CallKit gets for a screened ring.
    public static let screenedCallerMax = 40

    /// CallKit has one line for the caller: "Jan · over de factuur" (who, then the reason the
    /// caller gave the assistant), cut at a word with "…" when it is long. `who` alone without
    /// a reason.
    public static func screenedCaller(who: String, reason: String?) -> String {
        guard let reason = reason.flatMap(nonBlank) else { return who }
        let head = "\(who) · "
        let room = screenedCallerMax - head.count
        let oneLine = reason.split(whereSeparator: \.isNewline).joined(separator: " ")
        // A long name leaves no room: the name alone.
        guard room >= 8 else { return who }
        return head + shortened(oneLine, to: room)
    }

    /// `text` within `max` characters: whole, or cut after the last whole word that fits (or
    /// mid-word when one word is longer), with "…".
    static func shortened(_ text: String, to max: Int) -> String {
        guard text.count > max else { return text }
        let cut = text.prefix(max - 1)
        if let space = cut.lastIndex(of: " "), cut.distance(from: cut.startIndex, to: space) >= max / 2 {
            return String(cut[..<space]).trimmingCharacters(in: .whitespaces) + "…"
        }
        return String(cut).trimmingCharacters(in: .whitespaces) + "…"
    }

    // MARK: The call with the assistant (the live view)

    /// The ringing call went to the assistant; it is connecting.
    public static let connecting = "The assistant is picking up"
    /// The assistant puts the caller through: the phones ring.
    public static let puttingThrough = "Putting the caller through"
    public static let pickedUpElsewhere = "Picked up on another phone"
    public static let pickedUpHere = "Picked up on this iPhone"
    public static let ended = "The call ended"
    public static let nothingSaid = "Nothing said yet."
    /// An older Link (404 on the live transcript) or one that lost it.
    public static let noLiveTranscript = "Link can't show what is said on this call."
    public static let liveUnreachable = "Can't reach the Link server. Trying again…"
    public static let pickUp = "Pick up"
    public static let pickUpLine = "Take the call over from the assistant"
    /// The view of the open call: a short line under the caller.
    public static let liveTitle = "Call with the assistant"
    /// The caller while the call isn't read yet.
    public static let caller = "Caller"

    // MARK: Picking up

    public static let couldntPickUp = "Couldn't pick up"
    /// A pick-up that didn't connect: the caller stays with the assistant.
    public static let carriesOn = "The assistant carries on"

    /// Why picking up didn't work, from the call service's code.
    public static func pickupRefusal(_ code: String, httpStatus: Int) -> CallEnd {
        switch code {
        case "call_answered_elsewhere": CallEnd(couldntPickUp, pickedUpElsewhere)
        case "call_ended", "not_found": CallEnd(couldntPickUp, ended)
        case "invalid_call_state": CallEnd(couldntPickUp, "The assistant doesn't have the call now")
        case "device_disabled": CallEnd(couldntPickUp, "This phone is paused on the server")
        default: httpStatus == 503 ? CallEnd(couldntPickUp, "The line isn't available right now") : CallEnd(couldntPickUp)
        }
    }
}

/// One turn of the live transcript as the screen shows it: the caller on the left under their
/// name, the assistant under "Assistant"; `final` false while it is still being said.
public struct LiveTurn: Sendable, Equatable, Identifiable, CustomStringConvertible {
    /// The segment's index.
    public var id: Int
    public var who: TranscriptTurn.Who
    public var name: String
    /// "0:05" from when the assistant answered.
    public var time: String
    public var text: String
    public var final: Bool

    public init(id: Int, who: TranscriptTurn.Who, name: String, time: String, text: String, final: Bool) {
        self.id = id
        self.who = who
        self.name = name
        self.time = time
        self.text = text
        self.final = final
    }

    /// Never the text.
    public var description: String { "LiveTurn(\(id), \(who), final: \(final))" }
}

/// Where the call the live view shows is, from its view as this phone sees it.
public enum LiveCallPhase: Sendable, Equatable {
    /// Nothing read yet.
    case loading
    /// Sent to the assistant; it is connecting (state `ringing`, `device: assistant`).
    case connecting
    /// The assistant talks with the caller: it can be picked up.
    case assistant
    /// The assistant puts the caller through: the phones ring.
    case screening
    /// Another phone answered the put-through or picked the call up.
    case pickedUpElsewhere
    /// This phone has the call (the call screen covers the view).
    case pickedUpHere
    /// Over, or no longer there (404).
    case ended
    /// The first read got no answer.
    case unreachable
}

public enum LiveTranscriptRules {
    /// Puts `incoming` in place by index into `current` (sorted by index). A segment only moves
    /// forward: a final one never changes, and an open one keeps the longer text, so an older
    /// GET answer and newer events merge alike in any order. `gap`: an index is missing below
    /// the highest (an event was missed), so the whole transcript is read again.
    public static func merge(_ current: [LiveSegment], _ incoming: [LiveSegment]) -> (segments: [LiveSegment], gap: Bool) {
        var byIndex: [Int: LiveSegment] = [:]
        for s in current { byIndex[s.index] = s }
        for s in incoming where s.index >= 0 {
            if let had = byIndex[s.index] {
                byIndex[s.index] = advanced(had, s)
            } else {
                byIndex[s.index] = s
            }
        }
        let segments = byIndex.values.sorted { $0.index < $1.index }
        let gap = segments.enumerated().contains { i, s in s.index != i }
        return (segments, gap)
    }

    /// The more advanced of two copies of one segment.
    static func advanced(_ a: LiveSegment, _ b: LiveSegment) -> LiveSegment {
        if a.final != b.final { return a.final ? a : b }
        if a.final { return a }
        return b.text.count >= a.text.count ? b : a
    }

    /// The segments as turns: the caller under `remoteName`, the assistant under "Assistant".
    public static func turns(_ segments: [LiveSegment], remoteName: String) -> [LiveTurn] {
        segments.map { s in
            let assistant = s.speakerValue == .assistant
            return LiveTurn(
                id: s.index, who: assistant ? .assistant : .remote, name: assistant ? TranscriptRules.assistant : remoteName,
                time: TranscriptRules.time(s.startMs), text: s.text, final: s.final
            )
        }
    }

    /// The phase of the call `v` (nil: not read yet).
    public static func phase(of v: CallView?) -> LiveCallPhase {
        guard let v else { return .loading }
        if v.stateValue == .ended { return .ended }
        switch v.deviceValue {
        case .answered: return .pickedUpHere
        case .answeredElsewhere: return .pickedUpElsewhere
        default: break
        }
        switch v.stateValue {
        case .assistant: return .assistant
        case .screening: return .screening
        case .ringing: return v.deviceValue == .assistant ? .connecting : .loading
        case .answering, .connected: return .pickedUpElsewhere
        default: return .loading
        }
    }

    /// What the view says under the caller.
    public static func status(_ phase: LiveCallPhase) -> String? {
        switch phase {
        case .loading, .unreachable: nil
        case .connecting: ReceptionistRules.connecting
        case .assistant: ReceptionistRules.answering
        case .screening: ReceptionistRules.puttingThrough
        case .pickedUpElsewhere: ReceptionistRules.pickedUpElsewhere
        case .pickedUpHere: ReceptionistRules.pickedUpHere
        case .ended: ReceptionistRules.ended
        }
    }
}

/// The in-call screen's and the keypad's Transcribe switch (contract 4.14, "Transcribing one call").
public enum TranscribeSwitch: Sendable, Equatable {
    /// On, and it can still go off (before the call connects).
    case on
    case off
    /// On while connected: the recording can't be partly undone, so it stays on.
    case locked
}

public enum TranscribeRules {
    public static let title = "Transcribe"
    public static let onLine = "This call is recorded for a transcript"
    public static let lockedLine = "Recording for a transcript; it stays on"

    /// A change Link didn't make: under the switch, which shows what Link has.
    public static func couldntChange(to on: Bool) -> String {
        on ? "Couldn't turn Transcribe on" : "Couldn't turn Transcribe off"
    }

    /// The switch for `call`: only while Link has transcripts (`shown`) and the call's view
    /// carries `transcribe`; nil hides it. On before the call connects can go off; on once
    /// connected, or once Link says it records the call, is locked; off can go on at any time
    /// while the call is live.
    public static func state(_ call: CallUi, shown: Bool) -> TranscribeSwitch? {
        guard shown, call.isLive, let on = call.transcribe else { return nil }
        if !on { return .off }
        return call.phase == .connected || call.transcribeLocked ? .locked : .on
    }

    /// Whether the switch may go to `on` now.
    public static func allowed(_ on: Bool, _ call: CallUi) -> Bool {
        guard call.isLive, call.transcribe != nil else { return false }
        if on || call.transcribe == false { return true }
        return call.phase != .connected && !call.transcribeLocked
    }
}
