import Foundation
import XCTest
@testable import LinkKit

/// WhatsApp on Link (contract 4.20, 5.8): the wire types against the shared fixtures, and the
/// text and number rules against the vectors the Go and Kotlin code run too.
final class WhatsAppTests: XCTestCase {
    /// Every WhatsApp fixture the app reads or writes, decoded and encoded back field for field.
    /// `WireTests.testEveryFixtureIsReadOrDeliberatelySkipped` reads them through this list.
    static var roundTrips: [String: (Data) throws -> Data] { [
        "whatsapp_status.json": { try roundTrip(WhatsAppStatus.self, $0) },
        "whatsapp_status_unlinked.json": { try roundTrip(WhatsAppStatus.self, $0) },
        "whatsapp_settings_request.json": { try roundTrip(WhatsAppSettingsPatch.self, $0) },
        "whatsapp_link_code.json": { try roundTrip(WhatsAppLinkCode.self, $0) },
        "whatsapp_unlink_request.json": { try roundTrip(WhatsAppUnlinkRequest.self, $0) },
        "whatsapp_unlink_response.json": { try roundTrip(WhatsAppUnlinkResponse.self, $0) },
        "whatsapp_chats_response.json": { try roundTrip(WhatsAppChatsResponse.self, $0) },
        "whatsapp_chat_response.json": { try roundTrip(WhatsAppChatResponse.self, $0) },
        "whatsapp_messages_response.json": { try roundTrip(WhatsAppMessagesResponse.self, $0) },
        "whatsapp_history_page.json": { try roundTrip(WhatsAppMessagesResponse.self, $0) },
        "whatsapp_message_response.json": { try roundTrip(WhatsAppMessageResponse.self, $0) },
        "whatsapp_send_response_queued.json": { try roundTrip(WhatsAppMessageResponse.self, $0) },
        "whatsapp_send_request.json": { try roundTrip(SendWhatsAppRequest.self, $0) },
        "whatsapp_send_number_request.json": { try roundTrip(SendWhatsAppRequest.self, $0) },
        "whatsapp_read_request.json": { try roundTrip(WhatsAppReadRequest.self, $0) },
        "whatsapp_typing_request.json": { try roundTrip(WhatsAppTypingRequest.self, $0) },
        "whatsapp_search_request.json": { try roundTrip(WhatsAppSearchRequest.self, $0) },
        "whatsapp_search_response.json": { try roundTrip(WhatsAppSearchResponse.self, $0) },
        "whatsapp_lookup_request.json": { try roundTrip(WhatsAppLookupRequest.self, $0) },
        "whatsapp_lookup_response.json": { try roundTrip(WhatsAppLookupResponse.self, $0) },
        "whatsapp_changes_response.json": { try roundTrip(WhatsAppChanges.self, $0) },
        "whatsapp_event_status.json": { try roundTrip(WhatsAppEvent.self, $0) },
        "whatsapp_event_chat.json": { try roundTrip(WhatsAppEvent.self, $0) },
        "whatsapp_event_message.json": { try roundTrip(WhatsAppEvent.self, $0) },
        "whatsapp_event_removed.json": { try roundTrip(WhatsAppEvent.self, $0) },
        "whatsapp_event_typing.json": { try roundTrip(WhatsAppEvent.self, $0) },
        "push_registration_apns_whatsapp.json": { try roundTrip(PushRegistration.self, $0) },
        "whatsapp_photo.json": { try roundTrip(WhatsAppPhoto.self, $0) },
        "whatsapp_send_photo.json": { try roundTrip(SendWhatsAppPhotoRequest.self, $0) },
        "whatsapp_suggestions.json": { try roundTrip(WhatsAppSuggestions.self, $0) },
        "whatsapp_suggestions_request.json": { try roundTrip(WhatsAppSuggestionsRequest.self, $0) },
    ] }

    /// The other WhatsApp fixtures iOS reads: the error bodies and the alert push.
    static var reads: [String: (Data) throws -> Void] { [
        "error_whatsapp_not_on_whatsapp.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "whatsapp_not_on_whatsapp") },
        "error_whatsapp_paused.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "whatsapp_paused") },
        "error_whatsapp_resync_required.json": {
            XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "whatsapp_resync_required")
        },
        "error_whatsapp_send_abandoned.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "whatsapp_send_abandoned") },
        "error_whatsapp_unavailable.json": { json in
            let e = try LinkJSON.decode(ErrorResponse.self, from: json).error
            XCTAssertEqual(e.code, "whatsapp_unavailable")
            XCTAssertEqual(e.retryAfterS, 30)
        },
        "push_apns_whatsapp_received.json": { XCTAssertNotNil(WhatsAppAlertPush.parse(json: $0)) },
    ] }

    /// What `WireTests` checks for every WhatsApp fixture: each round-trips, the rest decode.
    static var fixtureReads: [String: (Data) throws -> Void] {
        var all = reads
        for (name, trip) in roundTrips {
            all[name] = { data in try assertSameJSON(try trip(data), data, name) }
        }
        return all
    }

    static func roundTrip<T: Codable>(_ type: T.Type, _ data: Data) throws -> Data {
        try LinkJSON.encode(try LinkJSON.decode(type, from: data))
    }

    func testEveryWhatsAppFixtureRoundTrips() throws {
        for (name, trip) in Self.roundTrips.sorted(by: { $0.key < $1.key }) {
            let data = try Repo.fixture(name)
            try assertSameJSON(try trip(data), data, name)
        }
        let onDisk = Set(try Repo.fixtureNames().filter { $0.contains("whatsapp") })
        let here = Set(Self.roundTrips.keys).union(Self.reads.keys)
        // FCM is Android's.
        XCTAssertEqual(onDisk.subtracting(here), ["push_fcm_whatsapp_received.json", "push_registration_fcm_whatsapp.json"])
    }

    /// Every value of the contract's enums has its own case here, not the fallback
    /// (testdata/whatsapp_enums.json, which the Go tests keep equal to openapi.json).
    func testEnumsCoverTheContract() throws {
        struct File: Decodable { var enums: [String: [String]] }
        let file = try JSONDecoder().decode(File.self, from: try Repo.data("server/callsvc/contract/testdata/whatsapp_enums.json"))
        XCTAssertEqual(file.enums.count, 8)
        func values(_ name: String) -> [String] { file.enums[name] ?? [] }
        func raw<E: RawRepresentable & CaseIterable>(_: E.Type) -> [String] where E.RawValue == String {
            E.allCases.map(\.rawValue).filter { $0 != "unknown" }
        }
        XCTAssertEqual(values("WhatsAppState"), raw(WhatsAppState.self))
        XCTAssertEqual(values("WhatsAppChatKind"), raw(WhatsAppChatKind.self))
        XCTAssertEqual(values("WhatsAppMessageKind"), raw(WhatsAppMessageKind.self))
        XCTAssertEqual(values("WhatsAppMessageStatus"), raw(WhatsAppMessageStatus.self))
        XCTAssertEqual(values("WhatsAppFailure"), raw(WhatsAppFailure.self))
        XCTAssertEqual(values("WhatsAppOrigin"), raw(WhatsAppOrigin.self))
        XCTAssertEqual(values("WhatsAppTypingState"), raw(WhatsAppTypingState.self))
        XCTAssertEqual(values("WhatsAppEventKind"), raw(WhatsAppEventKind.self))
    }

    func testStatusReadsTheStates() throws {
        let status = try LinkJSON.decode(WhatsAppStatus.self, from: try Repo.fixture("whatsapp_status.json"))
        XCTAssertEqual(status.stateValue, .connected)
        XCTAssertTrue(status.stateValue.linked)
        XCTAssertEqual(status.account?.numberRedacted, "+31*******78")
        XCTAssertEqual([status.unreadChats, status.unreadMessages, status.limits.maxTextChars], [2, 3, 1000])
        let unlinked = try LinkJSON.decode(WhatsAppStatus.self, from: try Repo.fixture("whatsapp_status_unlinked.json"))
        XCTAssertEqual(unlinked.stateValue, .unlinked)
        XCTAssertTrue(unlinked.stateValue.canLink)
        XCTAssertFalse(unlinked.stateValue.canRead)
        XCTAssertNil(unlinked.account)
        // A state from a newer server is never taken for linked.
        XCTAssertEqual(WhatsAppStatus(state: "migrating", readReceipts: true).stateValue, .unavailable)
        XCTAssertEqual(WhatsAppState.allCases.filter(\.linked), [.connecting, .connected, .disconnected, .blocked, .paused])
        XCTAssertEqual(WhatsAppState.allCases.filter(\.canLink), [.unlinked, .linking, .accountMismatch, .loggedOut])
        XCTAssertFalse(WhatsAppState.loggedOut.canRead)
        XCTAssertTrue(WhatsAppState.loggedOut.canUnlink)
        XCTAssertFalse(WhatsAppState.unavailable.canUnlink)
    }

    func testMessagesReadSafely() throws {
        let page = try LinkJSON.decode(WhatsAppMessagesResponse.self, from: try Repo.fixture("whatsapp_messages_response.json"))
        XCTAssertEqual(page.messages.count, 6)
        XCTAssertEqual(page.messages[0].createdSeq, 118)
        XCTAssertNotNil(page.nextBefore)
        let uncertain = page.messages[1]
        XCTAssertEqual(uncertain.statusValue, .uncertain)
        XCTAssertEqual(uncertain.originValue, .link)
        XCTAssertEqual(uncertain.sentBy?.name, "iPhone Duo")
        let voice = page.messages[2]
        XCTAssertEqual(voice.kindValue, .voice)
        XCTAssertEqual(voice.durationS, 14)
        XCTAssertNil(voice.text)
        let revoked = page.messages[3]
        XCTAssertEqual(revoked.revoked, true)
        XCTAssertNil(revoked.text)
        XCTAssertEqual(page.messages[4].originValue, .primary)
        XCTAssertEqual(page.messages[4].statusValue, .read)
        XCTAssertTrue(page.messages[4].statusValue.acknowledged)
        XCTAssertEqual(page.messages[5].kindValue, .photo)
        let changes = try LinkJSON.decode(WhatsAppChanges.self, from: try Repo.fixture("whatsapp_changes_response.json"))
        let failed = try XCTUnwrap(changes.messages.last)
        XCTAssertEqual(failed.statusValue, .failed)
        XCTAssertEqual(failed.failureValue, .offlineTooLong)
        XCTAssertFalse(changes.more)
        XCTAssertEqual(changes.removedMessageIds.count, 1)
        // Values from a newer server degrade safely: never delivered, never failed.
        var newer = uncertain
        newer.kind = "hologram"
        newer.status = "beamed"
        newer.failure = "solar_flare"
        newer.origin = "watch"
        XCTAssertEqual(newer.kindValue, .other)
        XCTAssertEqual(newer.statusValue, .uncertain)
        XCTAssertEqual(newer.failureValue, .unknown)
        XCTAssertEqual(newer.originValue, .unknown)
        let chats = try LinkJSON.decode(WhatsAppChatsResponse.self, from: try Repo.fixture("whatsapp_chats_response.json"))
        XCTAssertEqual(chats.chats.map(\.kindValue), [.direct, .group, .direct])
        XCTAssertEqual(chats.chats[1].members, 3)
        let search = try LinkJSON.decode(WhatsAppSearchResponse.self, from: try Repo.fixture("whatsapp_search_response.json"))
        XCTAssertNil(search.hits[0].message, "a chat hit first")
        XCTAssertEqual(search.hits[1].message?.sender?.name, "Sam Visser")
        let lookup = try LinkJSON.decode(WhatsAppLookupResponse.self, from: try Repo.fixture("whatsapp_lookup_response.json"))
        XCTAssertTrue(lookup.onWhatsApp)
    }

    func testEventsDecodeApartFromTheCallEvents() throws {
        let kinds: [(String, WhatsAppEventKind)] = [
            ("whatsapp_event_status.json", .status), ("whatsapp_event_chat.json", .chat), ("whatsapp_event_message.json", .message),
            ("whatsapp_event_removed.json", .removed), ("whatsapp_event_typing.json", .typing),
        ]
        for (name, kind) in kinds {
            let sse = SSEEvent(id: "41", event: "whatsapp", data: String(decoding: try Repo.fixture(name), as: UTF8.self))
            XCTAssertEqual(WhatsAppEvent.decode(sse)?.kindValue, kind, name)
            XCTAssertNil(LinkEvent.decode(sse), "\(name): the call stream skips it, as an older app does")
        }
        let typing = try XCTUnwrap(WhatsAppEvent.decode(SSEEvent(
            id: nil, event: "whatsapp", data: String(decoding: try Repo.fixture("whatsapp_event_typing.json"), as: UTF8.self)
        ))?.typing)
        XCTAssertEqual(typing.stateValue, .typing)
        XCTAssertEqual(typing.senderName, "Noor Bakker")
        XCTAssertNil(WhatsAppEvent.decode(SSEEvent(id: nil, event: "sms", data: #"{"kind":"status"}"#)))
        XCTAssertNil(WhatsAppEvent.decode(SSEEvent(id: nil, event: "whatsapp", data: "not json")))
        XCTAssertEqual(WhatsAppEvent.decode(SSEEvent(id: nil, event: "whatsapp", data: #"{"kind":"reaction","extra":1}"#))?.kindValue, .unknown)
    }

    func testPushCarriesOnlyTheChatAndNeverRings() throws {
        let fixture = try Repo.fixture("push_apns_whatsapp_received.json")
        let push = try XCTUnwrap(WhatsAppAlertPush.parse(json: fixture))
        XCTAssertEqual(push.chatId, "wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718")
        XCTAssertEqual(push.expiresAt, Date(timeIntervalSince1970: 1_797_673_861))
        XCTAssertEqual(push.sentAt, Date(timeIntervalSince1970: 1_797_673_261))
        XCTAssertEqual(push.dedupeKey, "wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718|1797673261000|whatsapp.received")
        // The existing alert and VoIP parsers don't take it: no switch over them changes, and it can't ring.
        XCTAssertNil(AlertPush.parse(json: fixture))
        guard case .unusable = VoIPPushParser.parse(json: fixture) else { return XCTFail("a WhatsApp push must never ring") }
        // Fixed words only; no number, name or text.
        let object = try XCTUnwrap(try JSONSerialization.jsonObject(with: fixture) as? [String: Any])
        let alert = try XCTUnwrap((object["aps"] as? [String: Any])?["alert"] as? [String: Any])
        XCTAssertEqual(alert["title"] as? String, "New WhatsApp message")
        XCTAssertEqual(alert["body"] as? String, "Open Link to read it.")
        XCTAssertEqual((object["aps"] as? [String: Any])?["thread-id"] as? String, WhatsAppAlertPush.threadId)
        // FCM writes strings; the same parser takes them.
        let fcm = try XCTUnwrap(try JSONSerialization.jsonObject(with: try Repo.fixture("push_fcm_whatsapp_received.json")) as? [String: Any])
        XCTAssertEqual(WhatsAppAlertPush.parse(fcm), push)
        // Anything else is refused: another version, a bad chat id, a call's or a text's field.
        var payload = object
        payload["v"] = 2
        XCTAssertNil(WhatsAppAlertPush.parse(payload))
        payload = object
        payload["chat_id"] = "31612345678@s.whatsapp.net"
        XCTAssertNil(WhatsAppAlertPush.parse(payload))
        for field in ["call_id", "message_id", "reason", "caller"] {
            payload = object
            payload[field] = "x"
            XCTAssertNil(WhatsAppAlertPush.parse(payload), field)
        }
        payload = object
        payload["sent_at_ms"] = -1
        XCTAssertNil(WhatsAppAlertPush.parse(payload))
        payload = object
        payload["future_field"] = "fine"
        XCTAssertEqual(WhatsAppAlertPush.parse(payload), push, "fields it doesn't know are ignored")
    }

    func testWhatsAppAlertRejectsMalformedTimestampsAndVersions() throws {
        let fixture = try Repo.fixture("push_apns_whatsapp_received.json")
        let object = try XCTUnwrap(try JSONSerialization.jsonObject(with: fixture) as? [String: Any])
        for field in ["v", "expires_at", "sent_at_ms"] {
            for bad in [0, -1, false, true, "0", "+1", 1.5, Double.infinity, Double.nan, 1e30, "9223372036854775808"] as [Any] {
                var invalid = object
                invalid[field] = bad
                XCTAssertNil(WhatsAppAlertPush.parse(invalid), "\(field) = \(bad)")
            }
        }
        var oversized = object
        oversized["sent_at_ms"] = Int64.max
        XCTAssertNil(WhatsAppAlertPush.parse(oversized))
        var alert = try XCTUnwrap(WhatsAppAlertPush.parse(object))
        alert.sentAt = Date(timeIntervalSince1970: 1e30)
        XCTAssertEqual(alert.dedupeKey, "\(alert.chatId)|0|whatsapp.received")
    }

    func testRequestsEncodeLikeTheContract() throws {
        try assertSameJSON(
            try LinkJSON.encode(SendWhatsAppRequest(chatId: "wc_1c2d3e4f5a6b7c8d9e0fa1b2c3d4e5f6", text: "Sending it now")),
            try Repo.fixture("whatsapp_send_request.json"), "send to a chat"
        )
        try assertSameJSON(
            try LinkJSON.encode(SendWhatsAppRequest(to: "+31 6 4567 8901", text: "Hi Lotte, this is Alex 👋")),
            try Repo.fixture("whatsapp_send_number_request.json"), "send to a number"
        )
        try assertSameJSON(try LinkJSON.encode(WhatsAppSettingsPatch(paused: true)), try Repo.fixture("whatsapp_settings_request.json"), "pause")
        try assertSameJSON(try LinkJSON.encode(WhatsAppUnlinkRequest()), try Repo.fixture("whatsapp_unlink_request.json"), "unlink")
        try assertSameJSON(
            try LinkJSON.encode(WhatsAppReadRequest(through: "wm_8e7d6c5b4a39281706f5e4d3c2b1a090", throughSeq: 118)), try Repo.fixture("whatsapp_read_request.json"), "read"
        )
        try assertSameJSON(try LinkJSON.encode(WhatsAppTypingRequest.typing), try Repo.fixture("whatsapp_typing_request.json"), "typing")
        try assertSameJSON(try LinkJSON.encode(WhatsAppSearchRequest(query: "texel")), try Repo.fixture("whatsapp_search_request.json"), "search")
        try assertSameJSON(try LinkJSON.encode(WhatsAppLookupRequest(to: "+31645678901")), try Repo.fixture("whatsapp_lookup_request.json"), "lookup")
        try assertSameJSON(
            try LinkJSON.encode(PushRegistration.voip(
                token: "7c1d2e3f4a5b6c7d8e9f0a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d", environment: .production,
                alertToken: "0a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f9", appVersion: "1.7.0 (1500)", whatsappAlerts: true
            )),
            try Repo.fixture("push_registration_apns_whatsapp.json"), "push registration with WhatsApp alerts"
        )
        // Without the opt-in the field is left out, so an older server still takes the registration.
        let plain = String(decoding: try LinkJSON.encode(PushRegistration.voip(token: "abcd", environment: .sandbox)), as: UTF8.self)
        XCTAssertFalse(plain.contains("whatsapp"))
    }

    func testNothingPrivateInDescriptions() throws {
        let page = try LinkJSON.decode(WhatsAppMessagesResponse.self, from: try Repo.fixture("whatsapp_messages_response.json"))
        let search = try LinkJSON.decode(WhatsAppSearchResponse.self, from: try Repo.fixture("whatsapp_search_response.json"))
        let code = try LinkJSON.decode(WhatsAppLinkCode.self, from: try Repo.fixture("whatsapp_link_code.json"))
        let typing = try XCTUnwrap(try LinkJSON.decode(WhatsAppEvent.self, from: try Repo.fixture("whatsapp_event_typing.json")).typing)
        let printed = [
            String(describing: page), String(reflecting: page), String(describing: search), String(describing: code), String(reflecting: code),
            String(describing: typing),
            String(describing: SendWhatsAppRequest(to: "+31645678901", text: "Meet me at the canal")),
            String(describing: WhatsAppSearchRequest(query: "texel")),
            String(describing: WhatsAppLookupRequest(to: "+31645678901")),
            String(describing: WhatsAppRules.checkText("Meet me at the canal")),
        ].joined(separator: "\n")
        for secret in [
            "Anna", "+31612345678", "+31645678901", "canal", "Parking", "Sam Visser", "Texel", "texel", "Noor", "EXAMPLEonlyRef",
        ] {
            XCTAssertFalse(printed.contains(secret), secret)
        }
    }

    // MARK: - Rules

    struct TextVector: Decodable {
        enum CodingKeys: String, CodingKey {
            case about, input = "in", pad, want, problem
        }

        var about: String
        var input: String
        var pad: Int?
        var want: String?
        var problem: String?
    }

    struct NumberVector: Decodable {
        enum CodingKeys: String, CodingKey {
            case about, input = "in", want
        }

        var about: String
        var input: String
        var want: String?
    }

    struct Vectors: Decodable {
        var text: [TextVector]
        var numbers: [NumberVector]
    }

    func testTheSharedVectors() throws {
        let v = try JSONDecoder().decode(Vectors.self, from: try Repo.data("server/callsvc/contract/testdata/whatsapp_rules.json"))
        XCTAssertGreaterThanOrEqual(v.text.count, 20)
        XCTAssertGreaterThanOrEqual(v.numbers.count, 20)
        for t in v.text {
            let pad = String(repeating: "a", count: t.pad ?? 0)
            let check = WhatsAppRules.checkText(pad + t.input)
            if let want = t.want {
                // Compared as scalars: "\r\n" is one Character in Swift, two scalars on the wire.
                XCTAssertEqual(check.text.map { Array($0.unicodeScalars) }, Array((pad + want).unicodeScalars), t.about)
            } else {
                XCTAssertEqual(check.problem?.rawValue, t.problem, t.about)
            }
        }
        for n in v.numbers {
            XCTAssertEqual(WhatsAppRules.normalizeNumber(n.input), n.want, n.about)
        }
    }

    func testSpacesMatchWhiteSpace() {
        var expected: Set<UInt32> = [0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x20, 0x85, 0xa0, 0x1680, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000]
        expected.formUnion(0x2000...0x200a)
        for cp in UInt32(0)...0x3000 {
            XCTAssertEqual(WhatsAppRules.isSpace(cp), expected.contains(cp), String(cp, radix: 16))
            if let scalar = Unicode.Scalar(cp) {
                XCTAssertEqual(WhatsAppRules.isSpace(cp), scalar.properties.isWhitespace, String(cp, radix: 16))
            }
        }
    }

    func testIds() {
        XCTAssertTrue(WhatsAppRules.isChatId("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718"))
        XCTAssertFalse(WhatsAppRules.isChatId("wm_4f1d2c3b5a6978e0a1b2c3d4e5f60718"))
        XCTAssertFalse(WhatsAppRules.isChatId("120363012345678901@g.us"))
        XCTAssertFalse(WhatsAppRules.isChatId("wc_4f1d2c3b5a6978e0a1b2c3d4e5f6071"))
        XCTAssertTrue(WhatsAppRules.isMessageId("wm_8e7d6c5b4a39281706f5e4d3c2b1a090"))
        XCTAssertFalse(WhatsAppRules.isMessageId("wm_8E7D6C5B4A39281706F5E4D3C2B1A090"))
        XCTAssertFalse(WhatsAppRules.isMessageId("wm_8e7d6c5b4a39281706f5e4d3c2b1a09é"))
    }
}
