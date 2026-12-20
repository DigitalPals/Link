import Foundation
import XCTest
@testable import LinkKit

final class NumberRulesTests: XCTestCase {
    struct Vector: Decodable {
        var `in`: String
        var want: String?
        var error: String?
        var incoming: String?
    }

    func vectors() throws -> [Vector] {
        try JSONDecoder().decode([Vector].self, from: try Repo.data("server/callsvc/contract/testdata/outbound_numbers.json"))
    }

    /// The same table Go's TestNormalizeOutbound and Android's NumberRulesTest read, so
    /// the iPhone refuses exactly what the server would.
    func testMatchesTheServerVectors() throws {
        let all = try vectors()
        XCTAssertGreaterThanOrEqual(all.count, 40, "expected the shared vectors")
        for v in all {
            let got = NumberRules.normalizeOutbound(v.in)
            if let code = v.error, !code.isEmpty {
                guard let refusal = NumberRefusal(code: code) else { XCTFail("unknown code \(code)"); continue }
                XCTAssertEqual(got, .refused(refusal), "input \(v.in.debugDescription)")
            } else {
                XCTAssertEqual(got, .allowed(e164: v.want ?? ""), "input \(v.in.debugDescription)")
            }
        }
    }

    func testDialingProfiles() throws {
        let data = try Repo.data("server/callsvc/contract/testdata/dialing_profiles.json")
        let table = try JSONDecoder().decode([String: [Vector]].self, from: data)
        XCTAssertEqual(Set(table.keys), ["nl-odido", "nl-generic", "be-generic"])
        for (name, examples) in table {
            let profile = try XCTUnwrap(DialingProfile(rawValue: name))
            for vector in examples {
                let actual = NumberRules.normalizeOutbound(vector.in, profile: profile)
                if let code = vector.error, !code.isEmpty {
                    XCTAssertEqual(actual, .refused(try XCTUnwrap(NumberRefusal(code: code))))
                } else {
                    XCTAssertEqual(actual, .allowed(e164: try XCTUnwrap(vector.want)))
                }
                let sms: NumberCheck = vector.want == NumberRules.voicemail ? .refused(.notAllowed) : actual
                XCTAssertEqual(SMSRules.recipient(vector.in, profile: profile), sms)
                if let number = vector.incoming {
                    XCTAssertEqual(NumberRules.normalizeOutbound(number, profile: profile), .allowed(e164: number))
                    XCTAssertEqual(SMSRules.recipient(number, profile: profile), .allowed(e164: number))
                }
            }
        }
        XCTAssertEqual(DialingProfile.configured(nil), .nlOdido)
        for setting in ["", "BE", "be-odido", "nl-odido "] {
            let profile = DialingProfile.configured(setting)
            XCTAssertEqual(profile, .disabled)
            XCTAssertEqual(NumberRules.normalizeOutbound("1233", profile: profile), .refused(.notAllowed))
            XCTAssertEqual(NumberRules.normalizeOutbound("+31612345678", profile: profile), .refused(.notAllowed))
        }
        for i in 0...12 { XCTAssertNil(NumberRules.liveRefusal(String("+32470123456".prefix(i)), profile: .beGeneric)) }
        XCTAssertEqual(NumberRules.liveRefusal("101", profile: .beGeneric), .emergency)
        XCTAssertEqual(NumberRules.liveRefusal("+32900", profile: .beGeneric), .premium)
        XCTAssertEqual(NumberRules.liveRefusal("0470", profile: .beGeneric), .international)
        XCTAssertEqual(NumberRules.liveRefusal("+31", profile: .beGeneric), .international)
    }

    func testIncomingBelgianCallAndTextMatchOnlyTheInternationalContact() throws {
        let call = try LinkJSON.decode(CallView.self, from: Repo.fixture("call_inbound_ringing_be.json"))
        let sms = try LinkJSON.decode(SMSMessageResponse.self, from: Repo.fixture("sms_inbound_response_be.json")).message
        let caller = try XCTUnwrap(call.remote.shownNumber)
        XCTAssertEqual(caller, "+32470123456")
        XCTAssertEqual(caller, sms.peer)
        let names = ContactNames([
            ContactCard(id: "1", name: "Local", starred: true, phones: [ContactPhone("0470 12 34 56")]),
            ContactCard(id: "2", name: "International", phones: [ContactPhone("+32 470 12 34 56")]),
        ])
        XCTAssertEqual(names.match(caller)?.name, "International")
        XCTAssertEqual(SMSRules.contact(peer: sms.peer, names: names)?.name, "International")
        XCTAssertEqual(names.match("0470123456")?.name, "Local")
        XCTAssertEqual(SMSRules.replyBlock(peer: sms.peer) == nil, DialingProfile.current == .beGeneric)
    }

    func testEveryRefusalCodeIsKnownAndCovered() throws {
        let codes = Set(try vectors().compactMap { $0.error }.filter { !$0.isEmpty })
        XCTAssertEqual(codes, Set(NumberRefusal.allCases.map(\.rawValue)))
    }

    func testMessagesMatchTheDesign() {
        XCTAssertEqual(NumberRefusal.premium.message, "Premium-rate numbers can't be called from Link.")
        XCTAssertEqual(NumberRefusal.international.message, "Only Dutch numbers are supported.")
        XCTAssertEqual(NumberRefusal.notAllowed.message, "This number can't be called from Link.")
        XCTAssertEqual(NumberRefusal.invalid.message, "That isn't a phone number.")
        XCTAssertTrue(NumberRefusal.emergency.message.contains("Emergency"))
    }

    func testLiveRefusalWhileTyping() {
        XCTAssertEqual(NumberRules.liveRefusal("112"), .emergency)
        XCTAssertEqual(NumberRules.liveRefusal("0900"), .premium)
        XCTAssertEqual(NumberRules.liveRefusal("+49"), .international)
        XCTAssertNil(NumberRules.liveRefusal("06123"))
        XCTAssertNil(NumberRules.liveRefusal("020"))
        XCTAssertNil(NumberRules.liveRefusal(""))
    }

    func testFormatsDutchNumbers() {
        XCTAssertEqual(PhoneFormat.format("0201234567"), "020 123 4567")
        XCTAssertEqual(PhoneFormat.format("0612345678"), "06 1234 5678")
        XCTAssertEqual(PhoneFormat.format("0111123456"), "0111 123 456")
        XCTAssertEqual(PhoneFormat.format("0851234567"), "085 123 4567")
        XCTAssertEqual(PhoneFormat.format("08001234567"), "0800 123 4567")
        XCTAssertEqual(PhoneFormat.format("+31201234567"), "+31 20 123 4567")
        XCTAssertEqual(PhoneFormat.format(PhoneFormat.toNational("+31201234567")), "020 123 4567")
        XCTAssertEqual(PhoneFormat.display("+31612345678"), "06 1234 5678")
        XCTAssertEqual(PhoneFormat.display(NumberRules.voicemail), "Voicemail")
        XCTAssertEqual(PhoneFormat.display("+318001234"), "0800 1234")
        XCTAssertEqual(PhoneFormat.display("+3180012345"), "0800 12345")
        XCTAssertEqual(PhoneFormat.display("+31800123456"), "0800 123 456")
    }

    func testFormatsWhileTyping() {
        XCTAssertEqual(PhoneFormat.format("06"), "06")
        XCTAssertEqual(PhoneFormat.format("06123"), "06 123")
        XCTAssertEqual(PhoneFormat.format("02012"), "020 12")
        XCTAssertEqual(PhoneFormat.format(""), "")
        XCTAssertEqual(PhoneFormat.format("*#06#"), "*#06#")
    }

    func testKindLabels() {
        XCTAssertEqual(PhoneFormat.kindLabel("+31612345678"), "Mobile")
        XCTAssertEqual(PhoneFormat.kindLabel("+31201234567"), "Landline")
        XCTAssertNil(PhoneFormat.kindLabel("+31851234567"))
        XCTAssertNil(PhoneFormat.kindLabel("+31881234567"))
    }

    /// Same cases as Go's TestRedactNumber.
    func testRedactsLikeTheServer() {
        let cases = [
            "+31612345678": "+31*******78",
            "0612345678": "061*****78",
            "+31201234567": "+31*******67",
            "": "(none)",
            "anonymous": "(withheld)",
            "Anonymous": "(withheld)",
            "12345": "*****",
            "112": "***",
        ]
        for (input, want) in cases { XCTAssertEqual(Redact.number(input), want, input) }
        XCTAssertEqual(Redact.number(nil), "(none)")
        for n in ["+31612345678", "+31201234567", "0031612345678", "0612345678", "+4930123456"] {
            let r = Redact.number(n)
            let chars = Array(n)
            for i in 0...(chars.count - 4) {
                let part = String(chars[i..<(i + 4)])
                XCTAssertFalse(r.contains(part), "\(r) leaks \(part)")
            }
        }
    }
}
