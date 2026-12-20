import Foundation

/// The WhatsApp rules both apps share with the server (contract.ValidateWhatsAppText,
/// contract.NormalizeWhatsAppNumber; docs/call-service-api.md 4.20). The Go, Kotlin and Swift
/// code all run server/callsvc/contract/testdata/whatsapp_rules.json.
public enum WhatsAppRules {
    /// Unicode scalar values a text Link sends may have.
    public static let maxTextChars = 1000

    /// Bytes a typed number may have.
    static let maxNumberInput = 32

    /// Link's own opaque chat id; never a JID or a number.
    public static func isChatId(_ s: String) -> Bool { opaqueId(s, prefix: "wc_") }

    public static func isMessageId(_ s: String) -> Bool { opaqueId(s, prefix: "wm_") }

    /// The prefix and 32 lowercase hex digits.
    static func opaqueId(_ s: String, prefix: String) -> Bool {
        let u = Array(s.utf8)
        guard u.count == 35, s.hasPrefix(prefix) else { return false }
        return u[3...].allSatisfy { ($0 >= 0x30 && $0 <= 0x39) || ($0 >= 0x61 && $0 <= 0x66) }
    }

    /// Why a text can't be sent; the app words its own message for each.
    public enum TextProblem: String, Sendable, Equatable {
        case empty
        case tooLong = "too_long"
        case unsupported
    }

    /// A checked text: as it will be sent, or the problem.
    public enum TextCheck: Sendable, Equatable, CustomStringConvertible {
        case ok(String)
        case problem(TextProblem)

        public var text: String? { if case .ok(let t) = self { t } else { nil } }
        public var problem: TextProblem? { if case .problem(let p) = self { p } else { nil } }

        /// Never the text.
        public var description: String {
            switch self {
            case .ok(let t): "TextCheck.ok(\(t.unicodeScalars.count) scalars)"
            case .problem(let p): "TextCheck.problem(\(p.rawValue))"
            }
        }
    }

    /// Checks a text, in this order: CRLF and CR become LF; a control character other than tab
    /// and LF (U+0000–U+001F, U+007F–U+009F) or U+FFFD is unsupported (a Swift string can't
    /// hold a lone surrogate: one read from outside is already U+FFFD); only White_Space
    /// characters is empty; more than `maxTextChars` Unicode scalar values is too long. Nothing
    /// is trimmed: emoji and every other character are fine. Works on Unicode scalars, never on
    /// Characters, where "\r\n" is one.
    public static func checkText(_ raw: String) -> TextCheck {
        var out = String.UnicodeScalarView()
        var blank = true
        var count = 0
        var afterCR = false
        for s in raw.unicodeScalars {
            let v = s.value
            if v == 0x0a && afterCR {
                afterCR = false
                continue
            }
            afterCR = v == 0x0d
            let scalar = afterCR ? Unicode.Scalar(0x0a as UInt8) : s
            let cp = scalar.value
            if (cp < 0x20 && cp != 0x09 && cp != 0x0a) || (0x7f...0x9f).contains(cp) || cp == 0xfffd {
                return .problem(.unsupported)
            }
            if !isSpace(cp) { blank = false }
            count += 1
            out.append(scalar)
        }
        if blank { return .problem(.empty) }
        if count > maxTextChars { return .problem(.tooLong) }
        return .ok(String(out))
    }

    /// Unicode's White_Space property, spelled out as the Go and Kotlin code have it.
    public static func isSpace(_ cp: UInt32) -> Bool {
        switch cp {
        case 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x20, 0x85, 0xa0, 0x1680, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000: true
        default: (0x2000...0x200a).contains(cp)
        }
    }

    /// A number as typed or picked, in E.164, or nil: at most 32 bytes; "(0)" dropped; spaces,
    /// no-break spaces, "-", ".", "/", "(" and ")" ignored; "+" only first; "00" first means "+";
    /// a single "0" first is a Dutch number (+31); anything else without "+" is refused; the
    /// result is "+", a digit 1–9 and 7 to 14 more digits.
    public static func normalizeNumber(_ raw: String) -> String? {
        guard raw.utf8.count <= maxNumberInput else { return nil }
        var n = ""
        for s in raw.replacingOccurrences(of: "(0)", with: "").unicodeScalars {
            switch s {
            case " ", "\u{a0}", "-", ".", "/", "(", ")": continue
            case "+":
                guard n.isEmpty else { return nil }
                n.unicodeScalars.append(s)
            case "0"..."9": n.unicodeScalars.append(s)
            default: return nil
            }
        }
        let e164: String
        if n.hasPrefix("+") {
            e164 = n
        } else if n.hasPrefix("00") {
            e164 = "+" + n.dropFirst(2)
        } else if n.hasPrefix("0") {
            e164 = "+31" + n.dropFirst()
        } else {
            return nil
        }
        return validE164(e164) ? e164 : nil
    }

    /// "+", a digit 1–9 and 7 to 14 more digits.
    public static func validE164(_ s: String) -> Bool {
        let u = Array(s.utf8)
        guard (9...16).contains(u.count), u[0] == 0x2b, u[1] >= 0x31, u[1] <= 0x39 else { return false }
        return u[1...].allSatisfy { $0 >= 0x30 && $0 <= 0x39 }
    }
}

/// A `whatsapp.received` alert push (contract 5.8; fixture push_apns_whatsapp_received.json):
/// only the opaque chat with a new message, under the fixed words "New WhatsApp message" and
/// "Open Link to read it.". Parsed apart from `AlertPush`, whose `parse` returns nil for it,
/// so no existing `switch` over `AlertPush` changes; it is an alert, never a VoIP push, and
/// never rings. The app reads `GET /v1/whatsapp/changes` and opens the chat on a tap.
public struct WhatsAppAlertPush: Sendable, Equatable {
    public static let kind = "whatsapp.received"
    /// The notification thread every WhatsApp alert shares (`aps.thread-id`).
    public static let threadId = "whatsapp"

    public var chatId: String
    public var expiresAt: Date
    public var sentAt: Date

    public init(chatId: String, expiresAt: Date, sentAt: Date) {
        self.chatId = chatId
        self.expiresAt = expiresAt
        self.sentAt = sentAt
    }

    /// Once per (chat, sent time): the contract's delivery id entity is `<chat_id>:<sent_at_ms>`.
    public var dedupeKey: String {
        let milliseconds = Int64(exactly: (sentAt.timeIntervalSince1970 * 1000).rounded())
        return "\(chatId)|\(milliseconds ?? 0)|\(Self.kind)"
    }

    /// The notification's payload (`userInfo`); nil for anything else: an unknown `v`, a bad
    /// chat id or time, or a call's or SMS's field. Fields it doesn't know are ignored.
    public static func parse(_ payload: [String: Any]) -> WhatsAppAlertPush? {
        guard VoIPPushParser.int(payload["v"]) == 1, payload["kind"] as? String == kind else { return nil }
        guard !["call_id", "message_id", "reason", "caller"].contains(where: { payload[$0] != nil }) else { return nil }
        guard let chatId = payload["chat_id"] as? String, WhatsAppRules.isChatId(chatId),
              let expires = VoIPPushParser.int(payload["expires_at"]), expires > 0,
              let sent = VoIPPushParser.int(payload["sent_at_ms"]), sent > 0
        else { return nil }
        let sentAt = Date(timeIntervalSince1970: Double(sent) / 1000)
        // Reject values that would round to a different delivery id.
        guard Int64(exactly: (sentAt.timeIntervalSince1970 * 1000).rounded()) == sent else { return nil }
        return WhatsAppAlertPush(
            chatId: chatId, expiresAt: Date(timeIntervalSince1970: Double(expires)), sentAt: sentAt
        )
    }

    public static func parse(json: Data) -> WhatsAppAlertPush? {
        guard let object = try? JSONSerialization.jsonObject(with: json) as? [String: Any] else { return nil }
        return parse(object)
    }
}
