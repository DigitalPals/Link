import Foundation
import XCTest
@testable import LinkKit

/// The caller in a `call.incoming` push (contract 5.1), against the server's vectors in
/// server/callsvc/contract/testdata/push_caller.json. AES-GCM itself is CryptoKit's, so the
/// vectors are opened where CryptoKit exists (macOS, the iPhone); everywhere the format
/// (lengths, base64url, the call id bound in, the padding) is checked with a fake cipher.
final class CallerSealTests: XCTestCase {
    struct Vectors: Decodable {
        struct Sealed: Decodable {
            var key: String
            var call_id: String
            var nonce: String
            var number: String
            var caller: String
        }
        struct Refused: Decodable {
            var key: String
            var call_id: String
            var caller: String
            var why: String
        }
        var vectors: [Sealed]
        var failures: [Refused]
    }

    /// Records what it was asked to open and answers `plaintext`.
    final class FakeCipher: CallerCipher, @unchecked Sendable {
        var plaintext: Data?
        var opened: [(key: Data, nonce: Data, ciphertext: Data, tag: Data, aad: Data)] = []
        init(_ plaintext: Data?) { self.plaintext = plaintext }
        func open(key: Data, nonce: Data, ciphertext: Data, tag: Data, aad: Data) -> Data? {
            opened.append((key, nonce, ciphertext, tag, aad))
            return plaintext
        }
    }

    func vectors() throws -> Vectors {
        try JSONDecoder().decode(Vectors.self, from: try Repo.data("server/callsvc/contract/testdata/push_caller.json"))
    }

    static func padded(_ number: String) -> Data {
        var d = Data(number.utf8)
        d.append(Data(count: CallerSeal.plaintextBytes - d.count))
        return d
    }

    func testSplitsTheSealAndBindsTheCallId() throws {
        let v = try XCTUnwrap(try vectors().vectors.first)
        let cipher = FakeCipher(Self.padded(v.number))
        XCTAssertEqual(CallerSeal.open(v.caller, callId: v.call_id, pushKey: v.key, cipher: cipher), .number("+31612345678"))
        let call = try XCTUnwrap(cipher.opened.first)
        XCTAssertEqual(call.key, Data((0..<32).map { UInt8($0) }))
        XCTAssertEqual(call.nonce, CallerSeal.base64URL(v.nonce, length: 16, bytes: 12))
        XCTAssertEqual(call.ciphertext.count, 16)
        XCTAssertEqual(call.tag.count, 16)
        XCTAssertEqual(call.nonce + call.ciphertext + call.tag, CallerSeal.base64URL(v.caller, length: 59, bytes: 44))
        XCTAssertEqual(String(decoding: call.aad, as: UTF8.self), "link-caller-v1:3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70")
    }

    func testThePlaintextRules() {
        let caller = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI"
        let key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        func open(_ plain: Data?) -> CallerSeal.Opened? {
            CallerSeal.open(caller, callId: Views.id, pushKey: key, cipher: FakeCipher(plain))
        }
        XCTAssertEqual(open(Data(count: 16)), .unknown, "all zeros: withheld or unavailable, which it can't tell apart")
        XCTAssertEqual(open(Self.padded("+123456789012345")), .number("+123456789012345"))
        XCTAssertEqual(open(Self.padded("1233")), .number("1233"))
        XCTAssertNil(open(nil), "doesn't authenticate")
        XCTAssertNil(open(Data(count: 15)), "not 16 bytes")
        XCTAssertNil(open(Self.padded("+31\u{01}612")), "not printable ASCII")
    }

    /// Malformed values never reach the cipher.
    func testRefusesMalformedValuesBeforeOpening() throws {
        let formats: Set<String> = ["too_short", "too_long", "padded", "not_base64url"]
        let failures = try vectors().failures.filter { formats.contains($0.why) }
        XCTAssertEqual(Set(failures.map(\.why)), formats)
        for f in failures {
            let cipher = FakeCipher(Self.padded("+31612345678"))
            XCTAssertNil(CallerSeal.open(f.caller, callId: f.call_id, pushKey: f.key, cipher: cipher), f.why)
            XCTAssertTrue(cipher.opened.isEmpty, f.why)
        }
        let v = try XCTUnwrap(try vectors().vectors.first)
        // Short, long, unused bits set ("…Hh9"), padded, empty.
        let keys = [String(v.key.dropLast()), v.key + "A", String(v.key.dropLast()) + "9", v.key + "=", ""]
        for key in keys {
            let cipher = FakeCipher(Self.padded("+31612345678"))
            XCTAssertNil(CallerSeal.open(v.caller, callId: v.call_id, pushKey: key, cipher: cipher), "key \(key)")
            XCTAssertFalse(CallerSeal.validKey(key), "key \(key)")
        }
        XCTAssertTrue(CallerSeal.validKey(v.key))
        XCTAssertTrue(CallerSeal.validKey("ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"))
    }

    #if canImport(CryptoKit)
    func testOpensTheServerVectors() throws {
        let all = try vectors().vectors
        XCTAssertGreaterThanOrEqual(all.count, 5)
        for v in all {
            let want: CallerSeal.Opened = v.number.isEmpty ? .unknown : .number(v.number)
            XCTAssertEqual(CallerSeal.open(v.caller, callId: v.call_id, pushKey: v.key, cipher: CryptoKitCallerCipher()), want, v.caller)
        }
    }

    func testRefusesTheServerFailures() throws {
        let all = try vectors().failures
        XCTAssertGreaterThanOrEqual(all.count, 9)
        for f in all {
            XCTAssertNil(CallerSeal.open(f.caller, callId: f.call_id, pushKey: f.key, cipher: CryptoKitCallerCipher()), f.why)
        }
    }

    func testTheSystemCipherIsCryptoKit() {
        XCTAssertTrue(CallerSeal.system is CryptoKitCallerCipher)
    }
    #endif
}
