import XCTest
@testable import LinkKit

/// Paste on the keypad (`PasteRules.number`); the Android app's PasteRulesTest has the
/// same cases.
final class PasteRulesTests: XCTestCase {
    func testDutchNumbersBecomeNational() {
        XCTAssertEqual(PasteRules.number("+31 6 12345678"), "0612345678")
        XCTAssertEqual(PasteRules.number("+31612345678"), "0612345678")
        XCTAssertEqual(PasteRules.number("0031 20 123 4567"), "0201234567")
        XCTAssertEqual(PasteRules.number("06-12 34 56 78"), "0612345678")
        XCTAssertEqual(PasteRules.number("020 - 123.45.67"), "0201234567")
        XCTAssertEqual(PasteRules.number("(020) 123 4567"), "0201234567")
        XCTAssertEqual(PasteRules.number("06/12345678"), "0612345678")
    }

    func testTheZeroInBracketsAfterTheCountryCodeGoes() {
        XCTAssertEqual(PasteRules.number("+31 (0)6 1234 5678"), "0612345678")
        XCTAssertEqual(PasteRules.number("+31(0)20-1234567"), "0201234567")
        XCTAssertEqual(PasteRules.number("0031 (0)6 12345678"), "0612345678")
        XCTAssertEqual(PasteRules.number("+44 (0)20 7946 0000"), "+442079460000")
    }

    func testOtherCountriesStayInternational() {
        XCTAssertEqual(PasteRules.number("+49 151 2345 6789"), "+4915123456789")
        XCTAssertEqual(PasteRules.number("0049 30 123456"), "+4930123456")
        XCTAssertEqual(PasteRules.number("+1 (555) 010-0199"), "+15550100199")
    }

    func testTheFirstNumberInTextIsTaken() {
        XCTAssertEqual(PasteRules.number("tel:+31612345678"), "0612345678")
        XCTAssertEqual(PasteRules.number("TEL:0201234567"), "0201234567")
        XCTAssertEqual(PasteRules.number("Call me on 06 1234 5678, or 020 123 4567"), "0612345678")
        XCTAssertEqual(PasteRules.number("Sanne: +31 6 1234 5678 (mobile)"), "0612345678")
        XCTAssertEqual(PasteRules.number("\n  0612345678  \n"), "0612345678")
        XCTAssertEqual(PasteRules.number("Odido voicemail 1233"), "1233")
    }

    func testNoBreakSpacesAreSeparators() {
        XCTAssertEqual(PasteRules.number("06\u{00A0}1234\u{00A0}5678"), "0612345678")
        XCTAssertEqual(PasteRules.number("+31\u{202F}6\u{202F}12345678"), "0612345678")
    }

    /// The cases that keep the two apps' rules in step (Android's PasteNumberTest).
    func testTheSameRunsAsAndroid() {
        XCTAssertEqual(PasteRules.number("tel:%2B31612345678"), "0612345678")
        XCTAssertEqual(PasteRules.number("TEL:+31-6-1234-5678"), "0612345678")
        XCTAssertEqual(PasteRules.number("06\u{2011}1234\u{2011}5678"), "0612345678")
        XCTAssertEqual(PasteRules.number("Kamer 12, bel 0612345678"), "0612345678", "a run under 3 digits is skipped")
        XCTAssertEqual(PasteRules.number("(+31) 6 1234 5678"), "0612345678")
        XCTAssertEqual(PasteRules.number("Tel. 0031 (0)6 1234 5678"), "0612345678")
        XCTAssertNil(PasteRules.number("Room 4, floor 2"))
        XCTAssertNil(PasteRules.number("1234 5678 9012 3456"))
    }

    func testStarAndHashAreKept() {
        XCTAssertEqual(PasteRules.number("*31#0612345678"), "*31#0612345678")
        XCTAssertEqual(PasteRules.number("#31# 06 1234 5678"), "#31#0612345678")
    }

    func testThreeToFifteenDigits() {
        XCTAssertNil(PasteRules.number(""))
        XCTAssertNil(PasteRules.number("no number here"))
        XCTAssertNil(PasteRules.number("12"))
        XCTAssertNil(PasteRules.number("+31"), "a country code alone")
        XCTAssertEqual(PasteRules.number("112"), "112", "3 digits; the call button refuses it")
        XCTAssertEqual(PasteRules.number("123456789012345"), "123456789012345")
        XCTAssertNil(PasteRules.number("1234567890123456"))
        XCTAssertNil(PasteRules.number("+ - ( )"))
        XCTAssertNil(PasteRules.number("*#"))
    }

    /// What paste gives goes on the keypad as if typed: the call button's rules decide.
    func testThePastedNumberGoesThroughTheNumberRules() {
        XCTAssertEqual(NumberRules.normalizeOutbound(PasteRules.number("+31 (0)6 1234 5678")!), .allowed(e164: "+31612345678"))
        XCTAssertEqual(NumberRules.normalizeOutbound(PasteRules.number("0900-1234567")!), .refused(.premium))
        XCTAssertEqual(NumberRules.normalizeOutbound(PasteRules.number("+49 151 2345 6789")!), .refused(.international))
    }
}
