import Foundation
#if canImport(CryptoKit)
import CryptoKit
#endif

/// AES-256-GCM, opened: CryptoKit on Apple platforms (`CryptoKitCallerCipher`). LinkKit
/// also builds on Linux, where there is no CryptoKit; there the rules below are tested
/// with a fake and the cipher itself only on macOS and in the app.
public protocol CallerCipher: Sendable {
    /// The plaintext, or nil when the tag doesn't authenticate.
    func open(key: Data, nonce: Data, ciphertext: Data, tag: Data, aad: Data) -> Data?
}

#if canImport(CryptoKit)
public struct CryptoKitCallerCipher: CallerCipher {
    public init() {}

    public func open(key: Data, nonce: Data, ciphertext: Data, tag: Data, aad: Data) -> Data? {
        guard let n = try? AES.GCM.Nonce(data: nonce),
              let box = try? AES.GCM.SealedBox(nonce: n, ciphertext: ciphertext, tag: tag)
        else { return nil }
        return try? AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: aad)
    }
}
#endif

/// The encrypted caller of a `call.incoming` push (docs/call-service-api.md 5.1; the phone's
/// side of `contract.EncryptCaller`, vectors in server/callsvc/contract/testdata/push_caller.json).
///
/// `caller` = base64url without padding of nonce (12) ‖ ciphertext (16) ‖ tag (16), AES-256-GCM
/// with the device's push key and the associated data `link-caller-v1:` + call id. The
/// plaintext is the number in ASCII padded with 0x00 to 16 bytes; all zeros means withheld or
/// unavailable. Opened in the PushKit handler without any network request.
public enum CallerSeal {
    public static let plaintextBytes = 16
    public static let nonceBytes = 12
    public static let tagBytes = 16
    public static let sealedBytes = nonceBytes + plaintextBytes + tagBytes
    /// 59 characters.
    public static let sealedLength = 59
    public static let keyBytes = 32
    /// 43 characters.
    public static let keyLength = 43
    public static let adPrefix = "link-caller-v1:"

    public enum Opened: Sendable, Equatable {
        case number(String)
        /// No number, and no word why: a push's empty caller (withheld or unavailable, which
        /// the push can't tell apart), or a view's unavailable caller. "Unknown number".
        case unknown
        /// The caller withheld the number: only a call view says so (`restricted`).
        case withheld
    }

    /// The cipher Link uses: CryptoKit where it exists.
    public static var system: CallerCipher? {
        #if canImport(CryptoKit)
        CryptoKitCallerCipher()
        #else
        nil
        #endif
    }

    /// The number in `caller`, or nil when it doesn't open with this key for this call (a
    /// wrong key after a reinstall, a tampered push, a malformed value): treated as absent.
    public static func open(_ caller: String, callId: String, pushKey: String, cipher: CallerCipher) -> Opened? {
        guard let key = base64URL(pushKey, length: keyLength, bytes: keyBytes) else { return nil }
        // Decoded on the stack, then cut into its three parts.
        let parts = withUnsafeTemporaryAllocation(of: UInt8.self, capacity: sealedBytes) { raw -> (Data, Data, Data)? in
            guard decode(caller, length: sealedLength, into: raw) else { return nil }
            return (
                Data(UnsafeBufferPointer(rebasing: raw[0..<nonceBytes])),
                Data(UnsafeBufferPointer(rebasing: raw[nonceBytes..<(nonceBytes + plaintextBytes)])),
                Data(UnsafeBufferPointer(rebasing: raw[(nonceBytes + plaintextBytes)...]))
            )
        }
        guard let (nonce, ciphertext, tag) = parts,
              let plain = cipher.open(key: key, nonce: nonce, ciphertext: ciphertext, tag: tag, aad: Data((adPrefix + callId).utf8)),
              plain.count == plaintextBytes
        else { return nil }
        let number = plain.prefix { $0 != 0 }
        if number.isEmpty { return .unknown }
        // The server only seals printable ASCII; anything else isn't a number it sent.
        guard number.allSatisfy({ $0 >= 0x20 && $0 <= 0x7E }) else { return nil }
        return .number(String(decoding: number, as: UTF8.self))
    }

    /// True when `key` has the push key's form (43 base64url characters, 32 bytes).
    public static func validKey(_ key: String) -> Bool { base64URL(key, length: keyLength, bytes: keyBytes) != nil }

    /// Strict base64url without padding, as Go's `RawURLEncoding.Strict()`: exactly `length`
    /// characters of `A–Z a–z 0–9 - _`, unused trailing bits zero, `bytes` bytes.
    static func base64URL(_ text: String, length: Int, bytes: Int) -> Data? {
        withUnsafeTemporaryAllocation(of: UInt8.self, capacity: bytes) { out in
            decode(text, length: length, into: out) ? Data(UnsafeBufferPointer(out)) : nil
        }
    }

    /// `base64URL` into `out`, which takes exactly the decoded bytes: false when `text` isn't
    /// `length` characters of strict base64url for `out.count` bytes. Reads the UTF-8 bytes;
    /// any byte outside the alphabet (every non-ASCII one too) refuses it.
    static func decode(_ text: String, length: Int, into out: UnsafeMutableBufferPointer<UInt8>) -> Bool {
        let u = text.utf8
        guard u.count == length else { return false }
        var buffer: UInt32 = 0
        var bits = 0
        var n = 0
        for c in u {
            let v: UInt32
            switch c {
            case 0x41...0x5A: v = UInt32(c - 0x41) // A–Z
            case 0x61...0x7A: v = UInt32(c - 0x61 + 26) // a–z
            case 0x30...0x39: v = UInt32(c - 0x30 + 52) // 0–9
            case 0x2D: v = 62 // -
            case 0x5F: v = 63 // _
            default: return false
            }
            buffer = (buffer << 6) | v
            bits += 6
            if bits >= 8 {
                bits -= 8
                guard n < out.count else { return false }
                out[n] = UInt8((buffer >> UInt32(bits)) & 0xFF)
                n += 1
                buffer &= (1 << UInt32(bits)) - 1
            }
        }
        // A lone 6-bit group can't be a byte; leftover bits must be zero.
        return bits < 6 && buffer == 0 && n == out.count
    }
}
