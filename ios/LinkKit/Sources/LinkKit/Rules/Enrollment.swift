import Foundation

/// What enrolling needs: where the server is, the one-time code, and the key to trust.
public struct EnrollTarget: Sendable, Equatable {
    public var apiBase: String
    public var code: String
    public var pin: String

    public init(apiBase: String, code: String, pin: String) {
        self.apiBase = apiBase
        self.code = code
        self.pin = pin
    }

    public var host: String { URLComponents(string: apiBase)?.host ?? "" }
}

public enum EnrollParse: Sendable, Equatable {
    case ok(EnrollTarget)
    case bad(String)
}

public enum EnrollLink {
    static let crockford = Set("0123456789ABCDEFGHJKMNPQRSTVWXYZ")
    public static let codeLength = 12
    public static let defaultPort = 8443

    /// Port of `contract.NormalizeEnrollmentCode`.
    public static func normalizeCode(_ input: String) -> String? {
        var out = ""
        for raw in input {
            if raw == " " || raw == "-" { continue }
            var c = raw
            if let ascii = c.asciiValue, ascii >= UInt8(ascii: "a"), ascii <= UInt8(ascii: "z") {
                c = Character(UnicodeScalar(ascii - 32))
            }
            switch c {
            case "O": c = "0"
            case "I", "L": c = "1"
            default: break
            }
            guard c.isASCII, crockford.contains(c) else { return nil }
            out.append(c)
        }
        return out.count == codeLength ? out : nil
    }

    public static func formatCode(_ code: String) -> String {
        guard code.count == codeLength else { return code }
        let c = Array(code)
        return String(c[0..<4]) + "-" + String(c[4..<8]) + "-" + String(c[8...])
    }

    /// Parses `link://enroll?v=1&api=…&code=…&pin=…` from the QR code `link-callsvc enroll` prints.
    public static func parse(_ link: String) -> EnrollParse {
        guard let comps = URLComponents(string: link.trimmingCharacters(in: .whitespacesAndNewlines)),
              comps.scheme?.lowercased() == "link", comps.host?.lowercased() == "enroll"
        else { return .bad("not a Link enrollment code") }
        var q: [String: String] = [:]
        for item in comps.queryItems ?? [] where q[item.name] == nil { q[item.name] = item.value ?? "" }
        guard q["v"] == "1" else { return .bad("this enrollment code needs a newer Link") }
        guard let api = q["api"].flatMap({ normalizeApi($0) }) else { return .bad("the server address isn't a home or Tailscale address") }
        guard let code = q["code"].flatMap(normalizeCode) else { return .bad("the enrollment code is damaged") }
        guard let pin = q["pin"], Pins.isWellFormed(pin) else { return .bad("the server pin is damaged") }
        return .ok(EnrollTarget(apiBase: api, code: code, pin: pin))
    }

    /// Accepts what a person types ("10.42.0.40", "10.42.0.40:8443",
    /// "https://demo-pbx.tailnet.ts.net") and returns `https://host:port/`, or nil
    /// unless the host is a private LAN, Tailscale or *.ts.net address: the call
    /// service is never on the public internet. `defaultPort` is used when the input
    /// names none.
    public static func normalizeApi(_ input: String, defaultPort: Int = defaultPort) -> String? {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        let text = trimmed.contains("://") ? trimmed : "https://" + trimmed
        guard let comps = URLComponents(string: text), comps.scheme?.lowercased() == "https",
              let rawHost = comps.host, !rawHost.isEmpty
        else { return nil }
        let host = rawHost.lowercased()
        guard isPrivateHost(host) else { return nil }
        let path = comps.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard path.isEmpty, comps.query == nil, comps.fragment == nil, comps.user == nil else { return nil }
        let port = comps.port ?? defaultPort
        guard (1...65535).contains(port) else { return nil }
        return "https://\(host):\(port)/"
    }

    public static func isPrivateHost(_ host: String) -> Bool {
        if host.hasSuffix(".ts.net") { return true }
        guard let o = ipv4(host) else { return false }
        return o[0] == 10
            || (o[0] == 172 && (16...31).contains(o[1]))
            || (o[0] == 192 && o[1] == 168)
            || (o[0] == 100 && (64...127).contains(o[1]))
            || o[0] == 127
    }

    /// The host part of an API base URL, which is also the SIP host.
    public static func host(of apiBase: String) -> String { URLComponents(string: apiBase)?.host ?? "" }

    /// The four octets of a dotted IPv4 address ("10.42.0.40"), or nil for anything else.
    static func ipv4(_ host: String) -> [Int]? {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var o: [Int] = []
        for p in parts {
            guard let v = Int(p), (0...255).contains(v), String(v) == p else { return nil }
            o.append(v)
        }
        return o
    }
}

/// TLS to the call service trusts exactly one key: the server's SPKI pin from
/// enrollment (base64url SHA-256 of the SubjectPublicKeyInfo, no padding, as
/// `tlsutil.SPKIPin`). The SHA-256 itself is computed by the app (CryptoKit); the
/// certificate parsing and the comparison rules live here.
public enum Pins {
    /// A pin is 43 base64url characters (32 bytes, unpadded).
    public static func isWellFormed(_ pin: String) -> Bool {
        pin.count == 43 && pin.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_") }
    }

    /// "q3VxTz8LKa2M…" → "q3Vx Tz8L Ka2M": the first 12 characters in groups of four, for people to compare.
    public static func displayPrefix(_ pin: String) -> String {
        let c = Array(pin.prefix(12))
        return stride(from: 0, to: c.count, by: 4).map { String(c[$0..<min($0 + 4, c.count)]) }.joined(separator: " ")
    }

    /// base64url without padding, as Go's `base64.RawURLEncoding`.
    public static func base64url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// The DER bytes of a certificate's SubjectPublicKeyInfo (the input of the pin's
    /// SHA-256), or nil when `der` isn't an X.509 certificate.
    ///
    /// Certificate ::= SEQUENCE { tbsCertificate SEQUENCE { [0] version OPTIONAL,
    /// serialNumber INTEGER, signature SEQUENCE, issuer SEQUENCE, validity SEQUENCE,
    /// subject SEQUENCE, subjectPublicKeyInfo SEQUENCE, … }, … }
    public static func subjectPublicKeyInfo(certificateDER der: [UInt8]) -> [UInt8]? {
        // Each reader walks a slice of `der` itself: its ranges index `der`, nothing is copied
        // until the key's bytes are returned.
        var reader = DER(der[...])
        guard let cert = reader.next(), cert.tag == 0x30 else { return nil }
        var certBody = DER(der[cert.content])
        guard let tbs = certBody.next(), tbs.tag == 0x30 else { return nil }
        var fields = DER(der[tbs.content])
        var element = fields.next()
        if element?.tag == 0xA0 { element = fields.next() } // explicit version
        // serialNumber, signature, issuer, validity, subject
        let expected: [UInt8] = [0x02, 0x30, 0x30, 0x30, 0x30]
        for tag in expected {
            guard let e = element, e.tag == tag else { return nil }
            element = fields.next()
        }
        guard let spki = element, spki.tag == 0x30 else { return nil }
        return Array(der[spki.whole])
    }
}

/// A minimal DER reader: enough to walk a certificate's outer structure.
struct DER {
    struct Element {
        var tag: UInt8
        /// Range of the contents, as indices of the slice's base array.
        var content: Range<Int>
        /// Range of tag, length and contents.
        var whole: Range<Int>
    }

    private let bytes: ArraySlice<UInt8>
    private var offset: Int

    init(_ bytes: ArraySlice<UInt8>) {
        self.bytes = bytes
        offset = bytes.startIndex
    }

    mutating func next() -> Element? {
        let start = offset
        guard offset + 2 <= bytes.endIndex else { return nil }
        let tag = bytes[offset]
        // Multi-byte tags (low five bits all set) don't occur in the fields read here.
        if tag & 0x1F == 0x1F { return nil }
        var length = Int(bytes[offset + 1])
        offset += 2
        if length & 0x80 != 0 {
            let count = length & 0x7F
            guard count >= 1, count <= 4, offset + count <= bytes.endIndex else { return nil }
            length = 0
            for _ in 0..<count {
                length = (length << 8) | Int(bytes[offset])
                offset += 1
            }
        }
        guard length >= 0, offset + length <= bytes.endIndex else { return nil }
        let content = offset..<(offset + length)
        offset += length
        return Element(tag: tag, content: content, whole: start..<offset)
    }
}
