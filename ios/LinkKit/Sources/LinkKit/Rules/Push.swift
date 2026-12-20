import CoreFoundation
import Foundation

/// A decoded APNs VoIP push (contract section 5; fixture push_apns_incoming.json):
/// `{"v":1,"kind":"call.incoming","call_id":…,"caller":…,"expires_at":<unix s>,"sent_at_ms":<unix ms>}`.
/// iOS only ever gets `call.incoming` as a VoIP push: `call.ended` is never sent over APNs.
/// `"screened": true` marks the ring of a call the assistant put through (contract 4.16;
/// push_apns_incoming_screened.json): a second ring of the same call, never with the caller's
/// name or reason (the app reads those in the call view). `"ring"` says which ring of the call
/// it starts (contract 4.2, "Rings"; push_apns_incoming_ring.json, push_apns_incoming_screened_ring.json).
public struct VoIPPush: Sendable, Equatable {
    public var callId: String
    public var expiresAt: Date
    public var sentAt: Date?
    /// The caller's number sealed for this phone (contract 5.1; `CallerSeal`); nil for a
    /// phone without a push key.
    public var caller: String?
    /// The ring of a call the assistant put through.
    public var screened: Bool
    /// Which ring of the call the push starts: 1, or 2 with `screened`. Nil from a server
    /// before rings (then `screened` alone tells the rings apart).
    public var ring: Int?

    public init(callId: String, expiresAt: Date, sentAt: Date?, caller: String? = nil, screened: Bool = false, ring: Int? = nil) {
        self.callId = callId
        self.expiresAt = expiresAt
        self.sentAt = sentAt
        self.caller = caller
        self.screened = screened
        self.ring = ring
    }

    /// The CallKit UUID: the server's call id, or for a screened ring one made from it
    /// (`ScreenedRing.uuid`): it is a new CallKit call.
    public var uuid: UUID {
        let id = UUID(uuidString: callId)!
        return screened ? ScreenedRing.uuid(id) : id
    }

    /// The push's dedupe key: a screened ring is its own, so the second ring of a call isn't
    /// taken for a repeat of the first (the server's delivery id does the same, contract 5).
    public var dedupeKey: String { PushDedupe.key(callId: callId, screened: screened) }
}

/// The ring of a call the assistant put through (contract 4.16) is a second ring of the same
/// call: on iOS a new CallKit call, under a UUID made from the call id (every byte flipped
/// with a fixed mask), so it never meets the first ring's call in CallKit.
public enum ScreenedRing {
    static let mask: [UInt8] = [0x5A, 0x3C, 0x96, 0xA5, 0x0F, 0xF0, 0x69, 0xC3, 0x33, 0xCC, 0x55, 0xAA, 0x18, 0x81, 0x7E, 0xE7]

    /// The screened ring's CallKit UUID for a call id; the same id gives it back.
    public static func uuid(_ callId: UUID) -> UUID {
        var b = callId.uuid
        withUnsafeMutableBytes(of: &b) { raw in
            for i in 0..<16 { raw[i] ^= mask[i] }
        }
        return UUID(uuid: b)
    }
}

public enum VoIPPushParse: Sendable, Equatable {
    case ok(VoIPPush)
    /// Unknown `v` or kind, or bad fields. PushKit still requires a reported call:
    /// it is reported under `uuid` (the call id when it is one) and ended at once.
    case unusable(uuid: UUID)
}

public enum VoIPPushParser {
    static let uuidPattern = try! NSRegularExpression(pattern: "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    public static func isCallId(_ s: String) -> Bool {
        uuidPattern.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil
    }

    /// PushKit hands the payload over as a dictionary; numbers may arrive as `NSNumber`
    /// or (from other senders) as strings.
    public static func parse(_ payload: [String: Any]) -> VoIPPushParse {
        let rawId = payload["call_id"] as? String
        let fallback = rawId.flatMap(UUID.init(uuidString:)) ?? UUID()
        guard int(payload["v"]) == 1, payload["kind"] as? String == "call.incoming",
              let callId = rawId, isCallId(callId),
              let expires = int(payload["expires_at"])
        else { return .unusable(uuid: fallback) }
        let sent = int(payload["sent_at_ms"]).map { Date(timeIntervalSince1970: Double($0) / 1000) }
        let caller = (payload["caller"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        // A ring below 1 (never sent) is no ring: the push still rings, told apart by `screened`.
        let ring = int(payload["ring"]).flatMap { $0 >= 1 && $0 <= Int64(Int32.max) ? Int($0) : nil }
        return .ok(VoIPPush(
            callId: callId, expiresAt: Date(timeIntervalSince1970: Double(expires)), sentAt: sent, caller: caller,
            screened: flag(payload["screened"]), ring: ring
        ))
    }

    /// `true` (APNs), or `"1"`/`"true"` from other senders (FCM writes strings); absent is false.
    static func flag(_ value: Any?) -> Bool {
        switch value {
        case let b as Bool: b
        case let s as String: s == "1" || s.lowercased() == "true"
        case let n as NSNumber: n.intValue == 1
        default: false
        }
    }

    public static func parse(json: Data) -> VoIPPushParse {
        guard let object = try? JSONSerialization.jsonObject(with: json) as? [String: Any] else {
            return .unusable(uuid: UUID())
        }
        return parse(object)
    }

    static func int(_ value: Any?) -> Int64? {
        switch value {
        // JSON booleans bridge to NSNumber too. A direct Double-to-Int conversion can
        // trap on a malformed payload, and int64Value silently truncates fractions.
        case let n as NSNumber where CFGetTypeID(n) != CFBooleanGetTypeID(): Int64(exactly: n)
        case let s as String where s.utf8.allSatisfy({ (48...57).contains($0) }): Int64(s)
        default: nil
        }
    }
}

/// Handles each `(call_id, kind)` once. Entries are forgotten after `keep`; the set
/// is small and persisted by the caller through `snapshot()` / `restore(_:now:)`.
public struct PushDedupe: Sendable, Equatable {
    public var keep: TimeInterval
    private(set) var seen: [String: Date] = [:]

    public init(keep: TimeInterval = 24 * 60 * 60) { self.keep = keep }

    public static func key(callId: String, kind: String = "call.incoming") -> String { "\(callId)|\(kind)" }

    /// The key of a call's ring: the first ring's, or the screened ring's (`<call_id>:screened`,
    /// as the server's delivery id).
    public static func key(callId: String, screened: Bool) -> String {
        key(callId: screened ? "\(callId):screened" : callId)
    }

    /// True the first time `key` is seen (and records it).
    public mutating func firstTime(_ key: String, now: Date) -> Bool {
        prune(now)
        if seen[key] != nil { return false }
        seen[key] = now
        return true
    }

    public func contains(_ key: String) -> Bool { seen[key] != nil }

    public var snapshot: [String: Date] { seen }

    public mutating func restore(_ entries: [String: Date], now: Date) {
        seen = entries
        prune(now)
    }

    private mutating func prune(_ now: Date) {
        seen = seen.filter { now.timeIntervalSince($0.value) <= keep }
    }
}

/// How CallKit is told a call ended that the person didn't end on this phone
/// (CXCallEndedReason, without importing CallKit here).
public enum SystemEndReason: String, Sendable, Equatable {
    case failed, remoteEnded, unanswered, answeredElsewhere, declinedElsewhere
}

/// What to do with a VoIP push. Every push is reported to CallKit first (PushKit's
/// rule since iOS 13); this says what happens after the report.
public enum VoIPPushAction: Sendable, Equatable {
    /// A new call: ring, then learn the caller and follow the call.
    case ring
    /// The call is already on screen: the report gets `callUUIDAlreadyExists`, nothing else.
    case alreadyShown
    /// Report it and end it at once, with this reason.
    case reportAndEnd(SystemEndReason)
}

public enum VoIPPushPolicy {
    /// - Parameters:
    ///   - firstTime: the push's `(call_id, call.incoming)` wasn't handled before.
    ///   - currentCallId: the call on screen, if any (ringing, answering or in a call).
    ///   - lineBusy: another call is live on this phone.
    ///   - latest: the newest view of the push's call the server gave this phone (the stream, a
    ///     poll), if any. One that already stopped this ring (the push came late) ends it at
    ///     once, as that view tells: the assistant has it or another phone answered it.
    public static func decide(
        _ push: VoIPPush, firstTime: Bool, currentCallId: String?, lineBusy: Bool, enrolled: Bool, now: Date,
        latest: CallView? = nil
    ) -> VoIPPushAction {
        if currentCallId == push.callId { return .alreadyShown }
        if !enrolled { return .reportAndEnd(.failed) }
        if !firstTime { return .reportAndEnd(.remoteEnded) }
        if push.expiresAt <= now { return .reportAndEnd(.unanswered) }
        if let v = latest, v.callId == push.callId, ringOver(v, screened: push.screened) {
            // Over for this phone: as when another phone answered, unless the call ended.
            return .reportAndEnd(v.stateValue == .ended ? CallRules.systemReason(of: v) : .answeredElsewhere)
        }
        if lineBusy { return .reportAndEnd(.failed) }
        return .ring
    }

    /// The view says the ring a push announces is over for this phone: anything but that ring
    /// still ringing for it. The first ring rings only while the call rings (`ringing`); a
    /// put-through only during its own ring (`screening`, this phone ringing), and a view from
    /// before the put-through (the call with the assistant, or another phone's pick-up, which
    /// can fail and give it back) says nothing about it: the push is newer, and rings. Over: the screening finished (back with the assistant, another phone connected),
    /// the call ended, this phone stopped ringing.
    static func ringOver(_ v: CallView, screened: Bool) -> Bool {
        guard screened else { return !(v.stateValue == .ringing && v.deviceValue == .ringing) }
        if CallRules.beforePutThrough(v) { return false }
        return !(v.stateValue == .screening && v.deviceValue == .ringing)
    }
}

/// An APNs alert push (contract 5.2): the system shows its fixed text; the app only learns
/// what it was about when it is on screen or the notification is tapped. Never carries a
/// number, a name or a text (fixtures push_apns_sms_received.json, push_apns_line_status.json,
/// push_apns_gateway_changed.json, push_apns_server_changed.json).
public enum AlertPush: Sendable, Equatable {
    /// `sms.received`: a text arrived.
    case sms(messageId: String?)
    /// `line.status`: `issue` (`trunk_unregistered`, `asterisk_unreachable`, `sms_unavailable`,
    /// `gateway_no_service`) went `down` or was `restored`. The alert's words are
    /// `LineIssueText`'s.
    case line(issue: String, status: String)
    /// `gateway.changed`: the Link Gateway was paired or removed, a switch changed, or a call
    /// rang only on the Pixel (`call_missed`: “Missed call on the Pixel”). A change this app
    /// doesn't know is `.unknown`: the system shows the server's text anyway.
    case gateway(change: GatewayChange)
    /// `server.changed`: a shared setting (quiet hours) changed on another phone. A change
    /// this app doesn't know is `.unknown`: the system shows the server's text anyway, and
    /// the settings are read again either way.
    case server(change: ServerChange)
    /// `assistant.message` (contract 5.6): the assistant took a message on this call. Only the
    /// call id: the message is read in the call's history entry. Fixed words, as
    /// `ReceptionistRules.alertTitle` and `alertBody`.
    case assistantMessage(callId: String)
    /// `assistant.answered` (contract 5.7): the assistant is answering this call. Only the call
    /// id; fixed words ("The assistant is answering a call").
    case assistantAnswered(callId: String)

    /// The notification's payload (`userInfo`); nil for anything else (Link's own missed-call
    /// notifications, an unknown `v` or kind).
    public static func parse(_ payload: [String: Any]) -> AlertPush? {
        guard VoIPPushParser.int(payload["v"]) == 1, let kind = payload["kind"] as? String else { return nil }
        switch kind {
        case "sms.received":
            return .sms(messageId: (payload["message_id"] as? String).flatMap { $0.isEmpty ? nil : $0 })
        case "line.status":
            guard let issue = payload["issue"] as? String, let status = payload["status"] as? String else { return nil }
            return .line(issue: issue, status: status)
        case "gateway.changed":
            return .gateway(change: wire(payload["change"] as? String, GatewayChange.unknown))
        case "server.changed":
            return .server(change: wire(payload["server_change"] as? String, ServerChange.unknown))
        case "assistant.message":
            guard let id = payload["call_id"] as? String, VoIPPushParser.isCallId(id) else { return nil }
            return .assistantMessage(callId: id)
        case "assistant.answered":
            guard let id = payload["call_id"] as? String, VoIPPushParser.isCallId(id) else { return nil }
            return .assistantAnswered(callId: id)
        default:
            return nil
        }
    }

    public static func parse(json: Data) -> AlertPush? {
        guard let object = try? JSONSerialization.jsonObject(with: json) as? [String: Any] else { return nil }
        return parse(object)
    }

    /// Good news is quiet: a `line.status` `restored` alert comes without a sound (the
    /// server leaves it out), on screen too.
    public var quiet: Bool {
        if case .line(_, let status) = self { return status == "restored" }
        return false
    }

    /// What an alert push does while Link is on screen.
    public enum Presentation: Sendable, Equatable {
        /// The banner, as when Link is in the background.
        case show
        /// Nothing: the conversation it is about is open on screen.
        case hide
    }
}
