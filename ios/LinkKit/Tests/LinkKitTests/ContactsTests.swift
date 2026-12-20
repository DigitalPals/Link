import Foundation
import XCTest
@testable import LinkKit

final class ContactNumberTests: XCTestCase {
    struct Vector: Decodable {
        var `in`: String
        var key: String?
    }

    /// The same table Go's TestContactKey and Android's tests read, so a name shows for
    /// exactly the numbers the contract says match.
    func testMatchesTheServerVectors() throws {
        let all = try JSONDecoder().decode([Vector].self, from: try Repo.data("server/callsvc/contract/testdata/contact_numbers.json"))
        XCTAssertGreaterThanOrEqual(all.count, 70, "expected the shared vectors")
        for v in all {
            XCTAssertEqual(ContactNumber.key(v.in), v.key, "input \(v.in.debugDescription)")
        }
    }

    func testAPickedNumberIsDialledByItsKey() {
        XCTAssertEqual(ContactNumber.dialable("+31 (0)6 12345678"), "+31612345678")
        XCTAssertEqual(ContactNumber.dialable("tel:020-1234567;ext=12"), "+31201234567")
        XCTAssertEqual(ContactNumber.dialable("12 33"), "1233")
        // Without a key, as written: the number rules then refuse it as if typed.
        XCTAssertEqual(ContactNumber.dialable(" *21# "), "*21#")
    }
}

final class ContactNamesTests: XCTestCase {
    func testSeveralContactsWithOneNumber() {
        let names = ContactNames([
            ContactCard(id: "b", name: "Bram", phones: [ContactPhone("06 12345678", label: "Mobile")]),
            ContactCard(id: "a", name: "anne", phones: [ContactPhone("+31612345678", label: "Work")]),
            ContactCard(id: "y", name: "Anne", phones: [ContactPhone("0201234567", label: "Home")]),
            ContactCard(id: "z", name: "Zoë", starred: true, phones: [ContactPhone("020 123 4567")]),
            ContactCard(id: "2", name: "Kim", phones: [ContactPhone("0401234567", label: "Second")]),
            ContactCard(id: "1", name: "Kim", phones: [ContactPhone("0401234567", label: "First")]),
            ContactCard(id: "c", name: "Cas", phones: [ContactPhone("0101234567", label: "Mobile"), ContactPhone("+31 10 123 4567", label: "Work")]),
            ContactCard(id: "e", name: "  ", phones: [ContactPhone("0301234567")]),
        ])
        // The name, case-insensitive, before the id.
        XCTAssertEqual(names.match("+31612345678"), ContactMatch(name: "anne", label: "Work"))
        // A favourite first.
        XCTAssertEqual(names.match("0201234567"), ContactMatch(name: "Zoë"))
        // The same name: the contact id.
        XCTAssertEqual(names.match("+31401234567")?.label, "First")
        // Within one contact, its first number with the key.
        XCTAssertEqual(names.match("010-1234567")?.label, "Mobile")
        // A contact without a name gives none.
        XCTAssertNil(names.match("0301234567"))
        XCTAssertNil(names.match("Odido"))
        XCTAssertNil(names.match(nil))
        XCTAssertEqual(names.count, 4)
        XCTAssertTrue(ContactNames.none.isEmpty)
    }

    func testTheTextsAroundAName() {
        XCTAssertEqual(ContactText.numberLine("+31612345678", label: "Mobile"), "06 1234 5678 · Mobile")
        XCTAssertEqual(ContactText.numberLine("+31201234567", label: nil), "020 123 4567 · Landline")
        XCTAssertEqual(ContactText.numberLine("+31201234567", label: ""), "020 123 4567 · Landline")
        XCTAssertEqual(ContactText.numberLine("1233", label: nil), "Voicemail")
        XCTAssertEqual(ContactText.label("mobile"), "Mobile")
        XCTAssertEqual(ContactText.label("home fax"), "Home fax")
        XCTAssertEqual(ContactText.label("iPhone"), "iPhone")
        XCTAssertEqual(ContactText.label("Boat"), "Boat")
        XCTAssertNil(ContactText.label(" "))
        XCTAssertNil(ContactText.label(nil))
    }
}
