import Foundation

public enum CallPhase: String, Sendable, Equatable { case ringing, answering, calling, connected, ended }

public enum RouteType: String, Sendable, Equatable { case earpiece, speaker, bluetooth, wired }

public struct AudioRoute: Sendable, Equatable, Identifiable, Hashable {
    public var id: String
    public var type: RouteType
    public var name: String

    public init(id: String, type: RouteType, name: String) {
        self.id = id
        self.type = type
        self.name = name
    }
}

/// The call screen's audio button. With only the phone's earpiece and its speaker it is one
/// tap: Speaker on or off (like the Phone app); with a Bluetooth or wired headset there it
/// is a menu of the outputs.
public enum AudioButton: Sendable, Equatable {
    /// Tapping selects `target` (the speaker, or the earpiece when the speaker is on).
    case speaker(on: Bool, target: AudioRoute)
    case menu
    /// No routes yet.
    case none

    public static func make(routes: [AudioRoute], current: AudioRoute?) -> AudioButton {
        guard !routes.isEmpty else { return .none }
        guard routes.allSatisfy({ $0.type == .earpiece || $0.type == .speaker }),
              let speaker = routes.first(where: { $0.type == .speaker }),
              let earpiece = routes.first(where: { $0.type == .earpiece })
        else { return .menu }
        let on = current?.type == .speaker
        return .speaker(on: on, target: on ? earpiece : speaker)
    }
}

/// How a call ended, as the call screens and notifications say it.
public struct CallEnd: Sendable, Equatable {
    public var title: String
    public var detail: String?
    public var missed: Bool

    public init(_ title: String, _ detail: String? = nil, missed: Bool = false) {
        self.title = title
        self.detail = detail
        self.missed = missed
    }
}

/// Everything the incoming and in-call screens draw.
public struct CallUi: Sendable, Equatable {
    public var callId: String
    public var direction: Direction
    public var phase: CallPhase
    /// E.164 number (or `1233`) once known; nil while loading or when withheld.
    public var number: String?
    /// The contact with this number in the phone's address book, if any.
    public var contact: ContactMatch?
    public var withheld: Bool
    public var numberLoaded: Bool
    public var connectedAt: Date?
    public var muted: Bool
    public var route: AudioRoute?
    public var routes: [AudioRoute]
    public var codec: String?
    public var dtmf: String
    public var serverReachable: Bool
    public var end: CallEnd?
    /// The ring of a call the assistant put through (contract 4.16): the incoming screen says
    /// "Screened by the assistant". `screenedName` and `screenedReason` are what the caller
    /// told the assistant, from the call view only (never from the push); nil until it comes.
    public var screened: Bool
    public var screenedName: String?
    public var screenedReason: String?
    /// This phone took the call over from the assistant (contract 4.16): CallKit has it as an
    /// outgoing call, and it joins like an answered one.
    public var pickup: Bool
    /// Whether the call is recorded for a transcript (contract 4.14), as this phone last set or
    /// saw it; nil while the server hasn't said (an older server, or before its first view).
    public var transcribe: Bool?
    /// Link is recording the call (its view says `connected` with `transcribe` on, or it answered
    /// `409 transcribe_locked`): the switch shows on and locked, even before this phone's own
    /// leg says it connected.
    public var transcribeLocked: Bool
    /// The Transcribe change this phone asked for that Link didn't make ("Couldn't turn
    /// Transcribe off"); the switch shows what Link has. Nil once another change is asked for.
    public var transcribeError: String?
    /// Google Phone on the Pixel labelled the call suspected spam (contract 4.19), from its call
    /// view: the screens and CallKit say so next to the caller. Once set it stays set.
    public var suspectedSpam: Bool
    /// Link is waiting for the Pixel's audio (`CallRules.audioPending`): the
    /// screens keep saying "Connecting…" while the call itself, its leg and its buttons are
    /// connected. What the call had at its end stays.
    public var audioPending: Bool

    public init(
        callId: String, direction: Direction, phase: CallPhase, number: String? = nil, contact: ContactMatch? = nil,
        withheld: Bool = false, numberLoaded: Bool = false, connectedAt: Date? = nil, muted: Bool = false, route: AudioRoute? = nil,
        routes: [AudioRoute] = [], codec: String? = nil, dtmf: String = "", serverReachable: Bool = true,
        end: CallEnd? = nil, screened: Bool = false, screenedName: String? = nil, screenedReason: String? = nil,
        pickup: Bool = false, transcribe: Bool? = nil, transcribeLocked: Bool = false, transcribeError: String? = nil,
        suspectedSpam: Bool = false, audioPending: Bool = false
    ) {
        self.callId = callId
        self.direction = direction
        self.phase = phase
        self.number = number
        self.contact = contact
        self.withheld = withheld
        self.numberLoaded = numberLoaded
        self.connectedAt = connectedAt
        self.muted = muted
        self.route = route
        self.routes = routes
        self.codec = codec
        self.dtmf = dtmf
        self.serverReachable = serverReachable
        self.end = end
        self.screened = screened
        self.screenedName = screenedName
        self.screenedReason = screenedReason
        self.pickup = pickup
        self.transcribe = transcribe
        self.transcribeLocked = transcribeLocked
        self.transcribeError = transcribeError
        self.suspectedSpam = suspectedSpam
        self.audioPending = audioPending
    }

    public var isIncoming: Bool { direction == .inbound }
    public var isLive: Bool { phase != .ended }

    /// The caller as the call screens and CallKit name it: the contact's name, the
    /// number ("Voicemail" for 1233), "Withheld number", "Unknown number" once the caller
    /// is known to have no number, or "Link" while a push without a caller waits for the
    /// stream.
    public var callerTitle: String { knownCaller ?? "Link" }

    /// `callerTitle` without the "Link" placeholder, nil while nothing is known of the
    /// caller: what the missed-call notice and the ended screen name the caller with.
    public var knownCaller: String? {
        if number != nil, let contact { return contact.name }
        if let number { return PhoneFormat.display(number) }
        if withheld { return "Withheld number" }
        if numberLoaded { return "Unknown number" }
        return nil
    }

    /// The caller as CallKit's screen names it: `callerTitle`, except for a screened ring once
    /// the call view says why the caller called: "Jan de Vries · over de factuur" (the contact's
    /// name, else the name the caller gave, else the number; then the reason), since CallKit has
    /// one line for the caller. A call labelled suspected spam puts the label first:
    /// "Suspected spam · 06 1234 5678", "Suspected spam · Jan de Vries · over de factuur".
    public var systemTitle: String {
        let named = number != nil && contact != nil
        let reason = screened ? screenedReason : nil
        let who = reason == nil || named ? callerTitle : (screenedName ?? callerTitle)
        if suspectedSpam {
            return SpamRules.systemCaller(who, isName: named || (reason != nil && screenedName != nil), reason: reason)
        }
        guard let reason else { return callerTitle }
        return ReceptionistRules.screenedCaller(who: who, reason: reason)
    }

    /// Under a contact's name: "06 1234 5678 · Mobile"; nil without a contact.
    public var numberLine: String? {
        guard let number, let contact else { return nil }
        return ContactText.numberLine(number, label: contact.label)
    }
}

/// Pure rules for following a call through server views, pushes and local timers.
/// Server views only move forward: the highest `version` wins, so repeats from the
/// push, the event stream and polling are harmless (contract 4.1).
public enum CallRules {
    /// At the same version an end wins: after a restart Link ends a call at the version it had
    /// saved plus one, which a view this phone saw may have reached already.
    public static func newer(_ current: CallView?, _ incoming: CallView) -> Bool {
        guard let current else { return true }
        if incoming.version == current.version {
            return incoming.stateValue == .ended && current.stateValue != .ended
        }
        return incoming.version > current.version
    }

    /// A view of the call from before the assistant put it through (contract 4.16), as far as it
    /// tells: not ended and without `assistant.screening`, which the put-through sets and every
    /// later view keeps (also back with the assistant). Still ringing, with the assistant, or
    /// another phone's pick-up, which can fail and give the call back to the assistant.
    public static func beforePutThrough(_ view: CallView) -> Bool {
        view.stateValue != .ended && view.stateValue != .screening && view.assistant?.screening == nil
    }

    /// Remember the wait from the join response. SIP can connect before the next call event.
    public static func audioPending(_ view: CallView) -> Bool {
        guard view.audioPending else { return false }
        switch view.deviceValue {
        case .answered: return view.stateValue == .answering || view.stateValue == .connected
        case .originator: return view.stateValue == .pending || view.stateValue == .dialing || view.stateValue == .connected
        default: return false
        }
    }

    /// For a call this phone is ringing for: has the server told it to stop?
    public static func stopsRinging(_ view: CallView) -> Bool {
        view.deviceValue != .ringing || view.stateValue == .ended
    }

    public static func phase(of view: CallView) -> CallPhase {
        if view.stateValue == .ended { return .ended }
        if view.directionValue == .inbound {
            switch view.deviceValue {
            case .ringing: return .ringing
            case .answered: return view.stateValue == .connected ? .connected : .answering
            default: return .ended
            }
        }
        return view.stateValue == .connected ? .connected : .calling
    }

    /// The end summary for a view that stopped this phone ringing or ended its call. `screened`:
    /// the ring was a put-through, so the assistant has the call back.
    public static func end(of view: CallView, screened: Bool = false) -> CallEnd {
        switch view.deviceValue {
        case .answeredElsewhere: answeredElsewhere
        case .assistant: screened ? assistantBack : assistantAnswered
        case .declined: CallEnd("Declined")
        case .cleared: missed(view.endReasonValue, assistantAnswered: view.assistant != nil)
        default: endedCall(view.directionValue, view.endReasonValue)
        }
    }

    /// How CallKit is told the call ended, for a view that ended it (contract 5, app obligations).
    public static func systemReason(of view: CallView) -> SystemEndReason {
        switch view.deviceValue {
        // The assistant took the call: like another phone answering, never a missed call.
        case .answeredElsewhere, .assistant: return .answeredElsewhere
        case .declined: return .declinedElsewhere
        case .cleared: return view.endReasonValue == .timeout ? .unanswered : .remoteEnded
        default:
            switch view.endReasonValue {
            case .setupFailed, .answerFailed, .serviceRestart: return .failed
            case .timeout where view.directionValue == .inbound: return .unanswered
            default: return .remoteEnded
            }
        }
    }

    /// The ring deadline from the push passed without an answer.
    public static let ringTimeout = CallEnd("Missed call", "Nobody answered", missed: true)

    /// Another phone won; the contract never says which one.
    public static let answeredElsewhere = CallEnd("Answered on another phone")

    /// The assistant answered (contract 4.16): the ringing ends quietly, not as a missed call;
    /// the call shows in Recents with what came of it.
    public static let assistantAnswered = CallEnd(ReceptionistRules.answered, ReceptionistRules.answeredLine)

    /// A screened ring nobody took: the call went back to the assistant, quietly.
    public static let assistantBack = CallEnd(ReceptionistRules.back, ReceptionistRules.backLine)

    /// `assistantAnswered`: the assistant had answered the call (an `assistant` part), so an
    /// `assistant_failed` end means it stopped working, not that it couldn't answer.
    public static func missed(_ reason: EndReason?, assistantAnswered: Bool = false) -> CallEnd {
        CallEnd("Missed call", reasonText(reason, assistantAnswered: assistantAnswered), missed: true)
    }

    public static func endedCall(_ direction: Direction, _ reason: EndReason?) -> CallEnd {
        switch reason {
        case .remoteBusy: CallEnd("Busy")
        case .remoteUnavailable: CallEnd("Couldn't reach the number")
        case .timeout: direction == .outbound ? CallEnd("No answer") : missed(reason)
        case .setupFailed, .answerFailed: CallEnd("Couldn't connect the call")
        case .serviceRestart: CallEnd("Call ended", "The Link server restarted")
        case .lineBusy: CallEnd("Another call is using the line")
        default: CallEnd("Call ended")
        }
    }

    /// Lower-case reason, as used after "Missed call" and in recents details. `assistant_failed`
    /// (contract 4.16) without an answer from the assistant: it couldn't start, the call was
    /// missed and went back to the network (no promise of voicemail); after its answer: it
    /// stopped working mid-call.
    public static func reasonText(_ reason: EndReason?, assistantAnswered: Bool = false) -> String? {
        switch reason {
        case .callerCancelled: "the caller hung up"
        case .timeout: "nobody answered"
        case .noDevices: "no phone reachable"
        case .lineBusy: "line busy"
        case .answerFailed, .cancelled: "answering didn't connect"
        case .serviceRestart: "the Link server restarted"
        case .declined: "declined"
        case .quietHours: "quiet hours"
        case .assistant: "the assistant answered"
        case .assistantFailed: assistantAnswered ? "the assistant stopped working" : "the assistant couldn't answer"
        default: nil
        }
    }

    /// "HD voice · G.722" for wideband codecs, the plain name otherwise.
    public static func codecLabel(_ mime: String?) -> String? {
        guard let mime else { return nil }
        switch mime.lowercased() {
        case "g722": return "HD voice · G.722"
        case "opus": return "HD voice · Opus"
        case "pcma": return "G.711"
        case "pcmu": return "G.711 µ-law"
        default: return mime
        }
    }

    public static func isHd(_ mime: String?) -> Bool { ["g722", "opus"].contains(mime?.lowercased() ?? "") }

    /// "03:12" or "1:02:03".
    public static func timer(_ elapsed: TimeInterval) -> String {
        let s = max(0, Int(elapsed))
        let h = s / 3600, m = (s % 3600) / 60, sec = s % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, sec) : String(format: "%02d:%02d", m, sec)
    }
}

/// The keypad's status chip.
public enum LineStatus: String, Sendable, Equatable {
    case ready, offline, pushNotSetUp, paused, pinMismatch, checking

    public var label: String {
        switch self {
        case .ready: "Mobile · ready"
        case .offline: "Offline"
        case .pushNotSetUp: "Push not set up"
        case .paused: "Paused"
        case .pinMismatch: "Server key changed"
        case .checking: "Checking…"
        }
    }

    /// The banner at the top of every tab while the line isn't ready (tapping it opens
    /// Settings); nil when it is ready or still being checked. The keypad keeps its chip.
    public var banner: String? {
        switch self {
        case .offline: SMSRules.serverUnreachable
        case .paused: "This phone is paused on the server and won't ring."
        case .pushNotSetUp: "Push not set up: calls won't ring on this phone."
        case .pinMismatch: "Server key changed. Open Settings to check the connection, or sign out and enroll again."
        case .ready, .checking: nil
        }
    }

    public static func of(reachable: Bool?, pushRegistered: Bool?, disabled: Bool, pinMismatch: Bool = false) -> LineStatus {
        if pinMismatch { return .pinMismatch }
        if disabled { return .paused }
        guard let reachable else { return .checking }
        if !reachable { return .offline }
        if pushRegistered == false { return .pushNotSetUp }
        return .ready
    }
}
