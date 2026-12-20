import LinkKit
import XCTest

final class DialingProfileTests: XCTestCase {
    func testBuiltAppUsesItsDialingProfile() throws {
        let name = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "LinkDialingProfile") as? String)
        let profile = try XCTUnwrap(DialingProfile(rawValue: name))
        XCTAssertNotEqual(profile, .disabled)
        XCTAssertEqual(DialingProfile.current, profile)
        XCTAssertEqual(NumberRules.normalizeOutbound("1233"),
                       profile.hasVoicemailShortcut ? .allowed(e164: "1233") : .refused(.notAllowed))
        XCTAssertEqual(SMSRules.recipient("1233"), .refused(.notAllowed))
        let mobile = "+32470123456"
        if profile == .beGeneric {
            XCTAssertEqual(NumberRules.normalizeOutbound(mobile), .allowed(e164: mobile))
            XCTAssertEqual(SMSRules.recipient(mobile), .allowed(e164: mobile))
            XCTAssertEqual(PhoneFormat.kind(mobile), .mobile)
            XCTAssertEqual(ContactNumber.dialable("0470 12 34 56"), "0470123456")
            XCTAssertEqual(PasteRules.number("+31 6 1234 5678"), "+31612345678")
            XCTAssertEqual(PhoneFormat.display("1233"), "1233")
        } else {
            XCTAssertEqual(NumberRules.normalizeOutbound(mobile), .refused(.international))
        }
    }
}
