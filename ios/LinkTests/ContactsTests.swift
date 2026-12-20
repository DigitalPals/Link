import Contacts
import LinkKit
import LinkUI
import XCTest
@testable import Link

/// The address book as Link reads it (made-up contacts, nothing from the simulator's).
final class ContactsDirectoryTests: XCTestCase {
    func contact(given: String = "", family: String = "", company: String = "", phones: [(String?, String)]) -> CNContact {
        let c = CNMutableContact()
        c.givenName = given
        c.familyName = family
        c.organizationName = company
        c.phoneNumbers = phones.map { CNLabeledValue(label: $0.0, value: CNPhoneNumber(stringValue: $0.1)) }
        return c.copy() as! CNContact
    }

    func testCardsCarryTheNameAndTheNumbersLabels() throws {
        let card = try XCTUnwrap(ContactsDirectory.card(contact(
            given: "Sanne", family: "Visser",
            phones: [(CNLabelPhoneNumberMobile, "06 12 34 56 78"), (CNLabelPhoneNumberiPhone, "+31 20 123 4567"), ("Boat", "0101234567"), (nil, "0301234567")]
        )))
        XCTAssertEqual(card.name, "Sanne Visser")
        XCTAssertEqual(card.givenName, "Sanne", "a favourite's tile")
        XCTAssertFalse(card.starred, "iOS has no public favourites")
        XCTAssertEqual(card.phones.map(\.number), ["06 12 34 56 78", "+31 20 123 4567", "0101234567", "0301234567"])
        XCTAssertEqual(card.phones.map(\.label), ["Mobile", "iPhone", "Boat", nil])
        let names = ContactNames([card])
        let mobile = ContactMatch(name: "Sanne Visser", label: "Mobile")
        XCTAssertEqual(names.match("0612345678"), mobile)
        XCTAssertEqual(names.match("+31612345678"), DialingProfile.current.isDutch ? mobile : nil)
    }

    func testACompanyIsNamedByItsName() {
        let company = ContactsDirectory.card(contact(company: "Huisarts De Linde", phones: [(nil, "020 123 4567")]))
        XCTAssertEqual(company?.name, "Huisarts De Linde")
        XCTAssertNil(company?.givenName, "the tile shows the whole name")
        XCTAssertNil(ContactsDirectory.card(contact(phones: [(nil, "020 123 4567")])), "no name")
        XCTAssertNil(ContactsDirectory.card(contact(given: "Daan", phones: [])), "no number")
    }

    /// A number from a push is looked up in its forms, each once (`+31…` is its own key).
    func testALookupAsksEachFormOnce() {
        if DialingProfile.current.isDutch {
            XCTAssertEqual(ContactsDirectory.forms("+31612345678"), ["+31612345678", "0612345678"])
            XCTAssertEqual(ContactsDirectory.forms("0612345678"), ["0612345678", "+31612345678"])
            XCTAssertEqual(ContactsDirectory.forms("06 12 34 56 78"), ["06 12 34 56 78", "+31612345678", "0612345678"])
        } else {
            XCTAssertEqual(ContactsDirectory.forms("+31612345678"), ["+31612345678"])
            XCTAssertEqual(ContactsDirectory.forms("0612345678"), ["0612345678"])
            XCTAssertEqual(ContactsDirectory.forms("0470 12 34 56"), ["0470 12 34 56", "0470123456"])
            XCTAssertEqual(ContactsDirectory.forms("+32470123456"), ["+32470123456"])
        }
        XCTAssertEqual(ContactsDirectory.forms("+4930123456"), ["+4930123456"])
        XCTAssertEqual(ContactsDirectory.forms("Odido"), [])
    }

    @MainActor
    func testPermissionStates() {
        XCTAssertEqual(IOSPlatform.state(CNAuthorizationStatus.authorized), .granted)
        XCTAssertEqual(IOSPlatform.state(CNAuthorizationStatus.limited), .limited)
        XCTAssertEqual(IOSPlatform.state(CNAuthorizationStatus.denied), .denied)
        XCTAssertEqual(IOSPlatform.state(CNAuthorizationStatus.restricted), .denied)
        XCTAssertEqual(IOSPlatform.state(CNAuthorizationStatus.notDetermined), .undetermined)
    }
}

@MainActor
final class MissedCallNoticeTests: XCTestCase {
    func testTheNoticeNamesAContact() {
        var call = CallUi(callId: Fixtures.callId, direction: .inbound, phase: .ended, number: "+31612345678", numberLoaded: true)
        XCTAssertEqual(MissedCallNotices.content(call).body, DialingProfile.current.isDutch ? "06 1234 5678" : "+31612345678")
        call.contact = ContactMatch(name: "Sanne Visser", label: "Mobile")
        XCTAssertEqual(MissedCallNotices.content(call).body, "Sanne Visser")
        XCTAssertEqual(MissedCallNotices.content(call).title, "Missed call")
        let withheld = CallUi(callId: Fixtures.callId, direction: .inbound, phase: .ended, withheld: true, numberLoaded: true)
        XCTAssertEqual(MissedCallNotices.content(withheld).body, "Withheld number")
        // No number and not withheld: as the ringing call read.
        let unknown = CallUi(callId: Fixtures.callId, direction: .inbound, phase: .ended, numberLoaded: true)
        XCTAssertEqual(MissedCallNotices.content(unknown).body, "Unknown number")
        // Ended before anything was known of the caller.
        let notLoaded = CallUi(callId: Fixtures.callId, direction: .inbound, phase: .ended)
        XCTAssertEqual(MissedCallNotices.content(notLoaded).body, "")
    }
}
