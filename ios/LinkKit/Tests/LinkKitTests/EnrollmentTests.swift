import Foundation
import XCTest
@testable import LinkKit

final class EnrollmentTests: XCTestCase {
    let pin = String(repeating: "A", count: 43)

    func testEnrollmentLinks() {
        guard case .ok(let target) = EnrollLink.parse("link://enroll?v=1&api=https%3A%2F%2F10.42.0.40%3A8443&code=ABCD-EFGH-JKMN&pin=\(pin)") else {
            return XCTFail("good link refused")
        }
        XCTAssertEqual(target.apiBase, "https://10.42.0.40:8443/")
        XCTAssertEqual(target.code, "ABCDEFGHJKMN")
        XCTAssertEqual(target.host, "10.42.0.40")
        XCTAssertEqual(target.pin, pin)

        for bad in [
            "link://enroll?v=2&api=10.0.0.1&code=ABCDEFGHJKMN&pin=\(pin)",
            "link://enroll?v=1&api=https://8.8.8.8&code=ABCDEFGHJKMN&pin=\(pin)",
            "link://enroll?v=1&api=10.0.0.1&code=SHORT&pin=\(pin)",
            "link://enroll?v=1&api=10.0.0.1&code=ABCDEFGHJKMN&pin=short",
            "https://example.com/enroll",
            "",
        ] {
            guard case .bad = EnrollLink.parse(bad) else { XCTFail("accepted \(bad)"); continue }
        }
    }

    func testEnrollmentCodesFollowCrockford() {
        XCTAssertEqual(EnrollLink.normalizeCode("o123-4567-89ab"), "0123456789AB")
        XCTAssertEqual(EnrollLink.normalizeCode("iIlL abcd efgh"), "1111ABCDEFGH")
        XCTAssertNil(EnrollLink.normalizeCode("ABCDEFGHJKMU")) // U isn't Crockford
        XCTAssertNil(EnrollLink.normalizeCode("ABCDEFGHJKM"))
        XCTAssertNil(EnrollLink.normalizeCode("ABCDEFGHJKMNP"))
        XCTAssertNil(EnrollLink.normalizeCode("ABCDEFGHJKMＮ")) // full-width
        XCTAssertEqual(EnrollLink.formatCode("ABCDEFGHJKMN"), "ABCD-EFGH-JKMN")
        XCTAssertEqual(EnrollLink.formatCode("ABC"), "ABC")
    }

    func testApiAddressesMustBePrivate() {
        XCTAssertEqual(EnrollLink.normalizeApi("10.42.0.40"), "https://10.42.0.40:8443/")
        XCTAssertEqual(EnrollLink.normalizeApi("192.168.178.20:9443"), "https://192.168.178.20:9443/")
        XCTAssertEqual(EnrollLink.normalizeApi("https://100.101.102.103"), "https://100.101.102.103:8443/")
        XCTAssertEqual(EnrollLink.normalizeApi("https://Link.tail1234.ts.net"), "https://link.tail1234.ts.net:8443/")
        XCTAssertNil(EnrollLink.normalizeApi("http://10.42.0.40"))
        XCTAssertNil(EnrollLink.normalizeApi("8.8.8.8"))
        XCTAssertNil(EnrollLink.normalizeApi("172.32.0.1"))
        XCTAssertNil(EnrollLink.normalizeApi("example.com"))
        XCTAssertNil(EnrollLink.normalizeApi("10.42.0.40/admin"))
        XCTAssertEqual(EnrollLink.host(of: "https://10.42.0.40:8443/"), "10.42.0.40")
    }

    func testPinShapes() {
        XCTAssertTrue(Pins.isWellFormed("q3VxTz8LKa2M-_" + String(repeating: "x", count: 29)))
        XCTAssertFalse(Pins.isWellFormed(String(repeating: "A", count: 42)))
        XCTAssertFalse(Pins.isWellFormed(String(repeating: "A", count: 42) + "=")) // padded
        XCTAssertFalse(Pins.isWellFormed(String(repeating: "A", count: 42) + "+")) // not url-safe
        XCTAssertEqual(Pins.displayPrefix("q3VxTz8LKa2Mrest"), "q3Vx Tz8L Ka2M")
        XCTAssertEqual(Pins.base64url(Data([0xfb, 0xff, 0xfe])), "-__-")
        XCTAssertEqual(Pins.base64url(Data([0x01])), "AQ")
    }

    /// SubjectPublicKeyInfo cut from real certificates (made with openssl: an ECDSA P-256
    /// one like the call service's, and an RSA one whose fields use long-form lengths).
    func testSubjectPublicKeyInfoFromCertificates() throws {
        for sample in CertificateSamples.all {
            let der = try XCTUnwrap(Data(base64Encoded: sample.certificate), sample.name)
            let want = try XCTUnwrap(Data(base64Encoded: sample.spki), sample.name)
            XCTAssertEqual(Pins.subjectPublicKeyInfo(certificateDER: Array(der)), Array(want), sample.name)
            XCTAssertTrue(Pins.isWellFormed(sample.pin), sample.name)
        }
    }

    func testSubjectPublicKeyInfoRefusesNonCertificates() throws {
        XCTAssertNil(Pins.subjectPublicKeyInfo(certificateDER: []))
        XCTAssertNil(Pins.subjectPublicKeyInfo(certificateDER: [0x30, 0x03, 0x02, 0x01, 0x01]))
        XCTAssertNil(Pins.subjectPublicKeyInfo(certificateDER: Array("hello".utf8)))
        // A truncated certificate.
        let der = try XCTUnwrap(Data(base64Encoded: CertificateSamples.all[0].certificate))
        XCTAssertNil(Pins.subjectPublicKeyInfo(certificateDER: Array(der.prefix(der.count / 2))))
    }
}
