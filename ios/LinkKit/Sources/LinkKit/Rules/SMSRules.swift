import Foundation

// The Messages screens' rules (docs/sms.md section 5): Link's body limits, one SMS of at most
// 70 characters (a port of contract.ValidateSMSBody, tested against
// server/callsvc/contract/testdata/sms_body_rules.json),
// the recipient check with the texting words, and the conversation list and thread as the
// screens show them. Pure code: the Android app has the same rules in domain/Sms.kt.

/// Why a body can't be sent. The raw values are the server's `422` codes.
public enum SMSBodyRefusal: String, Sendable, CaseIterable {
    case empty = "sms_body_empty"
    case tooLong = "sms_body_too_long"
    case unsupportedChars = "sms_body_unsupported_chars"
}

/// A body as the composer sees it: normalised, counted, and refused or not.
public struct SMSBodyCheck: Sendable, Equatable {
    /// The body with `\r\n` and `\r` turned into `\n`: what Link sends.
    public var body: String
    /// Characters after the line-ending change (Unicode scalars, as the server counts runes).
    public var count: Int
    public var maxChars: Int
    public var refusal: SMSBodyRefusal?

    public var ok: Bool { refusal == nil }

    /// "12/70".
    public var counter: String { "\(count)/\(maxChars)" }

    /// The line under the composer; nothing for an empty body (Send is just off).
    public var error: String? {
        switch refusal {
        case .tooLong: SMSRules.tooLong(count: count, max: maxChars)
        case .unsupportedChars: SMSRules.unsupportedChars
        case .empty, nil: nil
        }
    }
}

/// One message with its parsed creation time (parsed once, not on every screen update).
public struct SMSEntry: Sendable, Equatable {
    public var message: SMSMessage
    public var createdAt: Date

    public init(_ message: SMSMessage) {
        self.message = message
        createdAt = Timestamp.parse(message.createdAt) ?? Date(timeIntervalSince1970: 0)
    }

    public var id: String { message.messageId }
}

/// A send this phone started and the server hasn't recorded as a message yet: running,
/// answered by nothing (“Not sure it was sent”), or refused before anything was sent.
/// Kept only in memory (docs/sms.md 5.3).
public struct SMSPending: Sendable, Equatable {
    public enum State: Sendable, Equatable {
        case sending
        case unsure
        case notSent(String)
    }

    /// The `Idempotency-Key`: the same for every try of this send.
    public var key: String
    /// E.164, as sent.
    public var to: String
    /// The normalised body, as sent.
    public var body: String
    public var startedAt: Date
    /// The phone's message counter when Send was tapped: only messages first seen after
    /// it can be this send's (docs/sms.md 5.3).
    public var seenMark: Int
    public var state: State
    public var checkFailed = false
    public var lookupClosed = false
    /// “Check now” or “Try again” is running.
    public var busy = false

    public init(key: String, to: String, body: String, startedAt: Date, seenMark: Int = 0, state: State = .sending, busy: Bool = false) {
        self.key = key
        self.to = to
        self.body = body
        self.startedAt = startedAt
        self.seenMark = seenMark
        self.state = state
        self.busy = busy
    }

    public var bubbleId: String { SMSRules.pendingPrefix + key }
}

/// What a bubble's buttons do.
public enum SMSAction: String, Sendable, CaseIterable {
    case checkNow, tryAgain, delete

    public var label: String {
        switch self {
        case .checkNow: "Check now"
        case .tryAgain: "Try again"
        case .delete: "Delete"
        }
    }
}

public enum SMSTone: Sendable, Equatable { case plain, warn, error }

/// A message bubble in a conversation.
public struct SMSBubble: Sendable, Equatable, Identifiable {
    /// The message id, or `pending:<key>` for a send the server hasn't recorded.
    public var id: String
    public var outgoing: Bool
    public var body: String
    /// "21:04", "21:05 · This phone", "Sending…", "Not sure it was sent", "Not sent · …".
    public var status: String
    public var tone: SMSTone
    public var actions: [SMSAction]
    public var busy: Bool
    /// After Check now or Try again: what came of it.
    public var note: String?

    /// The long press offers Delete: a message the server has, or a send it refused (not
    /// one still on its way or not sure, which may yet turn up as a message).
    public var deletable: Bool { !id.hasPrefix(SMSRules.pendingPrefix) || actions.contains(.delete) }

    public init(id: String, outgoing: Bool, body: String, status: String, tone: SMSTone = .plain, actions: [SMSAction] = [], busy: Bool = false, note: String? = nil) {
        self.id = id
        self.outgoing = outgoing
        self.body = body
        self.status = status
        self.tone = tone
        self.actions = actions
        self.busy = busy
        self.note = note
    }
}

public enum SMSThreadItem: Sendable, Equatable, Identifiable {
    case day(String)
    case bubble(SMSBubble)

    public var id: String {
        switch self {
        case .day(let label): "day:" + label
        case .bubble(let b): b.id
        }
    }
}

/// The last message of a conversation when something went wrong with it.
public enum SMSTrouble: Sendable, Equatable {
    case notSure, notSent

    public var text: String {
        switch self {
        case .notSure: SMSRules.notSure
        case .notSent: SMSRules.notSent
        }
    }
}

/// One row of the Messages list.
public struct SMSConversationRow: Sendable, Equatable, Identifiable {
    public var id: String { peer }
    public var peer: String
    /// The contact's name, the number in the Dutch format, or the sender's name ("Odido").
    public var title: String
    /// The title is a contact's name.
    public var isContact: Bool = false
    /// One line of the last message: "You: On my way!" or the received text.
    public var preview: String
    public var time: String
    public var unread: Int
    public var trouble: SMSTrouble?
    public var lastAt: Date
}

/// Busy flag and note of a message's Check now / Try again.
public struct SMSNote: Sendable, Equatable {
    public var busy: Bool
    public var text: String?

    public init(busy: Bool = false, text: String? = nil) {
        self.busy = busy
        self.text = text
    }
}

/// Dates as the Messages screens show them, in one time zone (the phone's, or a fixed one in
/// tests), in en_GB words. Worked out with integers (`CivilClock`): no `Calendar` or
/// `DateFormatter` per message; the zone's offsets and today's day are found when the
/// calendar is made.
public struct SMSCalendar: Sendable {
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

    /// Equal for calendars that word every text alike (the same zone and local day).
    public var key: CalendarKey { CalendarKey(timeZone: timeZone, day: clock.today) }

    /// Whole days from `date`'s day to today's (0 today, 1 yesterday).
    func daysAgo(_ date: Date) -> Int { clock.today - clock.local(date).day }

    func sameYear(_ date: Date) -> Bool { clock.year(of: clock.local(date).day) == clock.year }

    /// "21:05".
    func time(_ date: Date) -> String { CivilText.time(clock.local(date).second) }

    /// The Messages list's time: "21:05", "Yesterday", "Mon", "8 Dec", "8 Dec 2025".
    public func listTime(_ date: Date) -> String {
        let (day, second) = clock.local(date)
        let days = clock.today - day
        if days <= 0 { return CivilText.time(second) }
        if days == 1 { return "Yesterday" }
        let names = CivilNames.enGB
        if days < 7 { return names.shortWeekdays[Civil.weekday(day)] }
        return CivilText.dayMonth(day, names: names, withYear: clock.year(of: day) != clock.year)
    }

    /// A conversation's day header: "Today", "Yesterday", "Tue 8 Dec" ("Tue 8 Dec 2025" in another year).
    public func header(_ date: Date) -> String { header(day: clock.local(date).day) }

    /// `header` of local day number `day`.
    func header(day: Int) -> String {
        let days = clock.today - day
        if days <= 0 { return "Today" }
        if days == 1 { return "Yesterday" }
        let names = CivilNames.enGB
        return names.shortWeekdays[Civil.weekday(day)] + " " + CivilText.dayMonth(day, names: names, withYear: clock.year(of: day) != clock.year)
    }
}

public enum SMSRules {
    public static let defaultMaxChars = 70
    public static let pendingPrefix = "pending:"

    // MARK: Texts (docs/sms.md 5.1–5.3)

    public static let notSure = "Not sure it was sent"
    public static let notSent = "Not sent"
    public static let sending = "Sending…"
    public static let thisPhone = "This phone"
    public static let unsupportedChars = "Emoji and some symbols can't be sent by SMS."
    public static let stillNotConfirmed = "Still not confirmed. Link checks again shortly."
    public static let stillChecking = "Still checking with the Pixel. Try again in a moment."
    public static let serverUnreachable = "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?"
    public static let emptyTitle = "No messages yet"
    public static let emptyBody = "Texts to and from your mobile number show here, on every phone with Link."
    public static let pickConversation = "Pick a conversation, or start a new message."

    public static func tooLong(count: Int, max: Int) -> String { "Too long for one SMS: \(count) of \(max) characters." }

    /// The banner on Messages (and in place of the composer when it's off).
    public static func banner(_ status: SMSAvailability?, offline: Bool) -> String? {
        if offline { return serverUnreachable }
        switch status {
        case .unconfigured?: return "Texts are off or the Pixel isn't set up yet."
        case .unsupported?: return "The Pixel can't send or receive SMS."
        case .unavailable?: return "Can't reach the Pixel for SMS right now."
        default: return nil
        }
    }

    /// Off only when the server says SMS isn't set up or can't work through the Pixel. While
    /// the Pixel is out of reach it stays on: a send then gets a definite “Not sent”.
    public static func composerOn(_ status: SMSAvailability?) -> Bool {
        status != .unconfigured && status != .unsupported
    }

    // MARK: Body limits

    /// `\r\n` and `\r` become `\n` (as the server's two replacements do).
    public static func normalizeLineEndings(_ raw: String) -> String {
        var out = String.UnicodeScalarView()
        var afterCR = false
        for s in raw.unicodeScalars {
            if s == "\r" {
                out.append("\n")
                afterCR = true
                continue
            }
            if s == "\n" && afterCR {
                afterCR = false
                continue
            }
            afterCR = false
            out.append(s)
        }
        return String(out)
    }

    /// Port of `contract.ValidateSMSBody`: the normalised body, or why it's refused.
    public static func validate(_ raw: String, maxChars: Int = defaultMaxChars) -> (body: String?, refusal: SMSBodyRefusal?) {
        let c = check(raw, maxChars: maxChars)
        return c.ok ? (c.body, nil) : (nil, c.refusal)
    }

    public static func check(_ raw: String, limits: SMSLimits) -> SMSBodyCheck {
        check(raw, maxChars: limits.maxChars)
    }

    /// The same order as the server: empty, then characters, then length.
    public static func check(_ raw: String, maxChars: Int = defaultMaxChars) -> SMSBodyCheck {
        let max = maxChars > 0 ? maxChars : defaultMaxChars
        let body = normalizeLineEndings(raw)
        let count = body.unicodeScalars.count
        var out = SMSBodyCheck(body: body, count: count, maxChars: max, refusal: nil)
        if body.unicodeScalars.allSatisfy(\.properties.isWhitespace) {
            out.refusal = .empty
        } else if !body.unicodeScalars.allSatisfy(allowed) {
            out.refusal = .unsupportedChars
        } else if count > max {
            out.refusal = .tooLong
        }
        return out
    }

    /// The characters Link sends (contract.ValidateSMSBody): the BMP (one UTF-16 unit each, so
    /// 70 fit one SMS), without control characters (but `\n`), the replacement character,
    /// joiners, variation selectors and the emoji and pictograph blocks.
    static func allowed(_ s: Unicode.Scalar) -> Bool {
        let r = s.value
        if r == 0x0A { return true }
        if r > 0xFFFF { return false }
        if r < 0x20 || (r >= 0x7F && r <= 0x9F) || r == 0xFFFD { return false }
        switch r {
        case 0x200D, 0x20E3: return false
        case 0xFE00...0xFE0F: return false
        case 0x2600...0x27BF: return false
        case 0x231A, 0x231B, 0x23E9...0x23F3, 0x23F8...0x23FA: return false
        case 0x25AA, 0x25AB, 0x25B6, 0x25C0, 0x25FB...0x25FE: return false
        case 0x2934, 0x2935, 0x2B05...0x2B07, 0x2B1B, 0x2B1C, 0x2B50, 0x2B55: return false
        case 0x3030, 0x303D, 0x3297, 0x3299: return false
        default: return true
        }
    }

    // MARK: Recipients

    /// The Pixel accepts full numbers for SMS. Voicemail is a call-only destination.
    public static func recipient(_ raw: String) -> NumberCheck {
        recipient(raw, profile: .current)
    }

    static func recipient(_ raw: String, profile: DialingProfile) -> NumberCheck {
        let check = NumberRules.normalizeOutbound(raw, profile: profile)
        return check == .allowed(e164: NumberRules.voicemail) ? .refused(.notAllowed) : check
    }

    /// The keypad's refusals in texting words.
    public static func recipientMessage(_ refusal: NumberRefusal) -> String {
        switch refusal {
        case .emergency: "Emergency numbers can't be texted from Link."
        case .premium: "Premium-rate numbers can't be texted from Link."
        case .international: DialingProfile.current.destinationHint
        case .notAllowed: "This number can't be texted from Link."
        case .invalid: "That isn't a phone number."
        }
    }

    /// Instead of the composer when the sender can't be texted back; nil when it can.
    public static func replyBlock(peer: String) -> String? {
        switch recipient(peer) {
        case .allowed:
            return nil
        case .refused(let refusal):
            if peer.unicodeScalars.contains(where: { CharacterSet.letters.contains($0) }) { return "You can't reply to \(peer)." }
            return recipientMessage(refusal)
        }
    }

    /// A number in the Dutch format ("06 1234 5678"); a sender's name ("Odido") as it is.
    public static func title(peer: String) -> String {
        looksLikeNumber(peer) ? PhoneFormat.display(peer) : peer
    }

    /// "Mobile" or "Landline" under a number's title.
    public static func subtitle(peer: String) -> String? {
        looksLikeNumber(peer) ? PhoneFormat.kindLabel(peer) : nil
    }

    /// The contact for a conversation's number; never for a sender's name ("Odido" has no key).
    public static func contact(peer: String, names: ContactNames) -> ContactMatch? {
        looksLikeNumber(peer) ? names.match(peer) : nil
    }

    /// The number may be called from Link (the conversation's call button).
    public static func callable(peer: String) -> Bool {
        if case .allowed = NumberRules.normalizeOutbound(peer) { return true }
        return false
    }

    /// A number (digits, `+`, spaces) rather than a sender's name.
    public static func looksLikeNumber(_ peer: String) -> Bool {
        let digits = peer.filter { $0.isASCII && $0.isNumber }.count
        return digits >= 3 && peer.allSatisfy { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == " ") }
    }

    // MARK: Errors

    /// The reason after "Not sent · " (and in notes), for a refused send or retry.
    public static func reason(_ e: APIError, body: String = "", maxChars: Int = defaultMaxChars, onSend: Bool = true) -> String {
        switch e.code {
        case "sms_unavailable": return "Couldn't reach the Pixel."
        case "sms_unsupported": return "The Pixel can't send SMS."
        case "rate_limited": return "Too many messages in a short time. Try again in \(e.retryAfterS ?? 60) s."
        case "device_disabled": return "This phone is paused on the server."
        case "sms_reconcile_required":
            return onSend ? "An earlier try with the same text is still being checked. Try again in a moment." : stillChecking
        case "sms_already_sent" where onSend: return "An earlier try with the same text was sent after all."
        case SMSBodyRefusal.tooLong.rawValue: return tooLong(count: body.unicodeScalars.count, max: maxChars)
        case SMSBodyRefusal.unsupportedChars.rawValue: return unsupportedChars
        case SMSBodyRefusal.empty.rawValue: return "Type a message first."
        default:
            if let refusal = NumberRefusal(code: e.code) { return recipientMessage(refusal) }
            return "The server refused it (\(e.code))."
        }
    }

    // MARK: Matching an answer-less send

    /// Which answer-less sends (running or “not sure”) turned up as a message anyway: same
    /// recipient and body, sent by this phone, first seen on this phone after the tap
    /// (`firstSeen` numbers each message id when the phone first sees it), created from
    /// 2 minutes before the tap on, and not already claimed. Returns pending key → message
    /// id; the earliest send takes the earliest message.
    public static func claims(
        _ pending: [SMSPending], entries: [SMSEntry], firstSeen: [String: Int], selfDeviceId: String?, claimed: Set<String>
    ) -> [String: String] {
        guard let selfDeviceId else { return [:] }
        var taken = claimed
        var out: [String: String] = [:]
        let candidates = entries
            .filter { $0.message.directionValue == .outbound && $0.message.sentBy?.deviceId == selfDeviceId }
            .sorted { ($0.createdAt, $0.id) < ($1.createdAt, $1.id) }
        for p in pending.sorted(by: { ($0.startedAt, $0.key) < ($1.startedAt, $1.key) }) {
            if case .notSent = p.state { continue }
            let earliest = p.startedAt.addingTimeInterval(-120)
            if let m = candidates.first(where: {
                !taken.contains($0.id) && (firstSeen[$0.id] ?? Int.min) > p.seenMark
                    && $0.message.peer == p.to && $0.message.body == p.body && $0.createdAt >= earliest
            }) {
                out[p.key] = m.id
                taken.insert(m.id)
            }
        }
        return out
    }

    // MARK: Unread

    /// A received message newer than the phone's first load and than the last time its
    /// conversation was open on this phone.
    public static func unread(_ e: SMSEntry, readUpTo: [String: Date], baseline: Date?) -> Bool {
        guard e.message.directionValue == .inbound, let baseline, e.createdAt > baseline else { return false }
        guard let read = readUpTo[e.message.peer] else { return true }
        return e.createdAt > read
    }

    public static func unreadCount(_ entries: [SMSEntry], readUpTo: [String: Date], baseline: Date?) -> Int {
        entries.filter { unread($0, readUpTo: readUpTo, baseline: baseline) }.count
    }

    // MARK: The list

    public static func conversations(
        _ entries: [SMSEntry], pending: [SMSPending], readUpTo: [String: Date], baseline: Date?, calendar: SMSCalendar,
        names: ContactNames = .none
    ) -> [SMSConversationRow] {
        let summary = summarize(entries, pending: pending, readUpTo: readUpTo, baseline: baseline)
        return rows(summary, entries: entries, pending: pending, calendar: calendar, names: names)
    }

    /// The newest message or pending send of a conversation: where it is, not yet its text.
    struct Last: Equatable {
        var at: Date
        var id: String
        /// Its index in the entries, or in the pending sends when `pending`.
        var index: Int
        var pending: Bool
    }

    /// Every conversation's newest message (or pending send) and its unread count.
    struct Summary: Equatable {
        var last: [String: Last] = [:]
        var unread: [String: Int] = [:]
    }

    /// What the list needs from the messages, without making any text: the newest of each
    /// peer (by time, then id; pending sends after any message of the same second) and how
    /// many are unread.
    static func summarize(_ entries: [SMSEntry], pending: [SMSPending], readUpTo: [String: Date], baseline: Date?) -> Summary {
        var s = Summary()
        func offer(_ peer: String, _ l: Last) {
            if let cur = s.last[peer], (cur.at, cur.id) >= (l.at, l.id) { return }
            s.last[peer] = l
        }
        for (i, e) in entries.enumerated() {
            offer(e.message.peer, Last(at: e.createdAt, id: e.id, index: i, pending: false))
            if unread(e, readUpTo: readUpTo, baseline: baseline) { s.unread[e.message.peer, default: 0] += 1 }
        }
        for (i, p) in pending.enumerated() {
            offer(p.to, Last(at: p.startedAt, id: "~" + p.key, index: i, pending: true))
        }
        return s
    }

    /// The list's rows from a summary of these entries and pending sends: a preview made for
    /// each conversation's newest only.
    static func rows(
        _ summary: Summary, entries: [SMSEntry], pending: [SMSPending], calendar: SMSCalendar, names: ContactNames
    ) -> [SMSConversationRow] {
        var out: [SMSConversationRow] = []
        out.reserveCapacity(summary.last.count)
        for (peer, l) in summary.last {
            let text: String
            let trouble: SMSTrouble?
            if l.pending {
                let p = pending[l.index]
                text = preview(p.body, outgoing: true)
                trouble = switch p.state {
                case .sending: nil
                case .unsure: .notSure
                case .notSent: .notSent
                }
            } else {
                let m = entries[l.index].message
                let outgoing = m.directionValue == .outbound
                text = preview(m.body, outgoing: outgoing)
                trouble = !outgoing ? nil : m.statusValue == .uncertain ? .notSure : m.statusValue == .failed ? .notSent : nil
            }
            let contact = contact(peer: peer, names: names)
            out.append(SMSConversationRow(
                peer: peer, title: contact?.name ?? title(peer: peer), isContact: contact != nil, preview: text,
                time: calendar.listTime(l.at), unread: summary.unread[peer] ?? 0, trouble: trouble, lastAt: l.at
            ))
        }
        return out.sorted { ($0.lastAt, $0.peer) > ($1.lastAt, $1.peer) }
    }

    /// One line: line breaks become spaces; "You: " before what your mobile number sent.
    static func preview(_ body: String, outgoing: Bool) -> String {
        let line = body.split(whereSeparator: \.isNewline).joined(separator: " ")
        return outgoing ? "You: " + line : line
    }

    // MARK: A conversation

    public static func thread(
        peer: String, entries: [SMSEntry], pending: [SMSPending], notes: [String: SMSNote], selfDeviceId: String?, calendar: SMSCalendar
    ) -> [SMSThreadItem] {
        var dated: [(at: Date, order: String, entry: Int)] = []
        for (i, e) in entries.enumerated() where e.message.peer == peer {
            dated.append((e.createdAt, e.id, i))
        }
        for (i, p) in pending.enumerated() where p.to == peer {
            dated.append((p.startedAt, "~" + p.key, -1 - i))
        }
        dated.sort { ($0.at, $0.order) < ($1.at, $1.order) }
        var out: [SMSThreadItem] = []
        out.reserveCapacity(dated.count + 8)
        var label: String?
        var lastDay: Int?
        let clock = calendar.clock
        for d in dated {
            let local = clock.local(d.at)
            if local.day != lastDay {
                let next = calendar.header(day: local.day)
                if next != label {
                    out.append(.day(next))
                    label = next
                }
                lastDay = local.day
            }
            if d.entry >= 0 {
                let e = entries[d.entry]
                out.append(.bubble(bubble(e, note: notes[e.id], selfDeviceId: selfDeviceId, time: CivilText.time(local.second))))
            } else {
                out.append(.bubble(bubble(pending[-1 - d.entry])))
            }
        }
        return out
    }

    static func bubble(_ e: SMSEntry, note: SMSNote?, selfDeviceId: String?, time: String) -> SMSBubble {
        let m = e.message
        var b = SMSBubble(id: e.id, outgoing: m.directionValue == .outbound, body: m.body, status: time, busy: note?.busy ?? false, note: note?.text)
        guard b.outgoing else { return b }
        switch m.statusValue {
        case .uncertain:
            b.status = notSure
            b.tone = .warn
            b.actions = [.checkNow]
        case .failed:
            b.status = notSent
            b.tone = .error
            b.actions = [.tryAgain]
        default:
            if let by = m.sentBy {
                b.status = time + " · " + (by.deviceId == selfDeviceId ? thisPhone : by.name)
            }
        }
        return b
    }

    static func bubble(_ p: SMSPending) -> SMSBubble {
        switch p.state {
        case .sending:
            return SMSBubble(id: p.bubbleId, outgoing: true, body: p.body, status: sending, busy: true)
        case .unsure:
            let status = p.checkFailed ? "Couldn’t confirm delivery. Check the Pixel before sending again." : notSure
            return SMSBubble(id: p.bubbleId, outgoing: true, body: p.body, status: status, tone: .warn, actions: p.lookupClosed ? [.delete] : [.checkNow], busy: p.busy)
        case .notSent(let reason):
            return SMSBubble(id: p.bubbleId, outgoing: true, body: p.body, status: notSent + " · " + reason, tone: .error, actions: [.tryAgain, .delete], busy: p.busy)
        }
    }
}
