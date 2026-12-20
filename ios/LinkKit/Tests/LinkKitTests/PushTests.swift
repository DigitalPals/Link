import Foundation
import XCTest
@testable import LinkKit

final class PushTests: XCTestCase {
    let id = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"

    func incoming(_ extra: [String: Any] = [:]) -> [String: Any] {
        var p: [String: Any] = ["v": 1, "kind": "call.incoming", "call_id": id, "expires_at": 1000, "sent_at_ms": 940_000]
        for (k, v) in extra { p[k] = v }
        return p
    }

    func testParsesTheFixture() throws {
        let parsed = VoIPPushParser.parse(json: try Repo.fixture("push_apns_incoming.json"))
        XCTAssertEqual(parsed, .ok(VoIPPush(
            callId: id,
            expiresAt: Date(timeIntervalSince1970: 1_796_936_705),
            sentAt: Date(timeIntervalSince1970: 1_796_936_645.123),
            caller: "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI"
        )))
    }

    /// A push without a caller (a phone without a push key) or with an empty one is as before.
    func testTheCallerIsOptional() {
        let none = VoIPPush(callId: id, expiresAt: Date(timeIntervalSince1970: 1000), sentAt: Date(timeIntervalSince1970: 940))
        XCTAssertEqual(VoIPPushParser.parse(incoming()), .ok(none))
        XCTAssertEqual(VoIPPushParser.parse(incoming(["caller": ""])), .ok(none))
        XCTAssertEqual(VoIPPushParser.parse(incoming(["caller": 5])), .ok(none))
    }

    /// The ring the push starts (contract 4.2, "Rings"): a number, also as a string; anything
    /// else is no ring, and the push still rings as before rings.
    func testTheRingIsOptional() {
        let at = Date(timeIntervalSince1970: 1000), sent = Date(timeIntervalSince1970: 940)
        XCTAssertEqual(VoIPPushParser.parse(incoming(["ring": 1])), .ok(VoIPPush(callId: id, expiresAt: at, sentAt: sent, ring: 1)))
        XCTAssertEqual(
            VoIPPushParser.parse(incoming(["ring": "2", "screened": true])),
            .ok(VoIPPush(callId: id, expiresAt: at, sentAt: sent, screened: true, ring: 2))
        )
        for odd: Any in [0, -1, "x", "", "1.0"] {
            XCTAssertEqual(VoIPPushParser.parse(incoming(["ring": odd])), .ok(VoIPPush(callId: id, expiresAt: at, sentAt: sent)), "\(odd)")
        }
    }

    func testAlertPushes() throws {
        XCTAssertEqual(AlertPush.parse(json: try Repo.fixture("push_apns_sms_received.json")), .sms(messageId: "c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f"))
        XCTAssertEqual(AlertPush.parse(json: try Repo.fixture("push_apns_line_status.json")), .line(issue: "trunk_unregistered", status: "down"))
        XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "sms.received"]), .sms(messageId: nil))
        XCTAssertEqual(AlertPush.parse(["v": "1", "kind": "line.status", "issue": "sms_unavailable", "status": "restored"]),
                       .line(issue: "sms_unavailable", status: "restored"))
        XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "line.status", "issue": "gateway_no_service", "status": "down"]),
                       .line(issue: "gateway_no_service", status: "down"))
        // Not Link's alert pushes: a missed-call notice, another version or kind, a VoIP payload.
        XCTAssertNil(AlertPush.parse([:]))
        XCTAssertNil(AlertPush.parse(["v": 2, "kind": "sms.received"]))
        XCTAssertNil(AlertPush.parse(["v": 1, "kind": "line.status", "issue": "trunk_unregistered"]))
        XCTAssertNil(AlertPush.parse(incoming()))
        XCTAssertNil(AlertPush.parse(json: Data("[]".utf8)))
    }

    /// `gateway.changed` (contract section 5): every change the contract has, and one it may
    /// add later, which still shows the server's text instead of being dropped.
    func testGatewayAlertPushes() throws {
        XCTAssertEqual(AlertPush.parse(json: try Repo.fixture("push_apns_gateway_changed.json")), .gateway(change: .paired))
        let wireValues: [String: GatewayChange] = [
            "paired": .paired, "removed": .removed, "calls_on": .callsOn, "calls_off": .callsOff, "sms_on": .smsOn, "sms_off": .smsOff,
            "call_missed": .callMissed, "warning": .warning, "recovered": .recovered,
        ]
        XCTAssertEqual(Set(wireValues.values), Set(GatewayChange.allCases).subtracting([.unknown]))
        for (value, change) in wireValues {
            XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "gateway.changed", "change": value]), .gateway(change: change), value)
        }
        XCTAssertEqual(AlertPush.parse(["v": "1", "kind": "gateway.changed", "change": "teleported"]), .gateway(change: .unknown))
        XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "gateway.changed", "change": 7]), .gateway(change: .unknown))
        XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "gateway.changed"]), .gateway(change: .unknown))
        XCTAssertNil(AlertPush.parse(["v": 2, "kind": "gateway.changed", "change": "paired"]))
        // Every Gateway notice comes with a sound.
        XCTAssertFalse(AlertPush.gateway(change: .paired).quiet)
        XCTAssertFalse(AlertPush.gateway(change: .callsOff).quiet)
        XCTAssertFalse(AlertPush.gateway(change: .callMissed).quiet)
    }

    /// `server.changed` (docs/server-settings.md A): every change the contract has, and one it
    /// may add later, which still shows the server's text and still reads the settings again.
    func testServerAlertPushes() throws {
        XCTAssertEqual(AlertPush.parse(json: try Repo.fixture("push_apns_server_changed.json")), .server(change: .quietHoursOn))
        let wireValues: [String: ServerChange] = [
            "quiet_hours_on": .quietHoursOn, "quiet_hours_scheduled": .quietHoursScheduled, "quiet_hours_off": .quietHoursOff,
            "battery_care_on": .batteryCareOn, "battery_care_off": .batteryCareOff, "transcripts_on": .transcriptsOn,
            "transcripts_off": .transcriptsOff, "receptionist_on": .receptionistOn, "receptionist_off": .receptionistOff,
            "phone_added": .phoneAdded,
            "phone_disabled": .phoneDisabled, "phone_enabled": .phoneEnabled, "phone_removed": .phoneRemoved,
            "enrollment_code_created": .enrollmentCodeCreated,
            "server_restart": .serverRestart,
            "openai_unavailable": .openaiUnavailable,
            "transcription_stalled": .transcriptionStalled,
            "summaries_failing": .summariesFailing,
            "budget_warning": .budgetWarning,
            "ai_settings": .aiSettings,
        ]
        XCTAssertEqual(Set(wireValues.values), Set(ServerChange.allCases).subtracting([.unknown]))
        for (value, change) in wireValues {
            XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "server.changed", "server_change": value]), .server(change: change), value)
            XCTAssertEqual(change.aboutPhones, value.hasPrefix("phone_") || value == "enrollment_code_created", value)
        }
        XCTAssertEqual(AlertPush.parse(json: try Repo.fixture("push_apns_server_changed_phone_removed.json")), .server(change: .phoneRemoved))
        XCTAssertEqual(AlertPush.parse(["v": "1", "kind": "server.changed", "server_change": "voicemail_on"]), .server(change: .unknown))
        XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "server.changed"]), .server(change: .unknown))
        // The Gateway's `change` isn't the settings' field.
        XCTAssertEqual(AlertPush.parse(["v": 1, "kind": "server.changed", "change": "quiet_hours_on"]), .server(change: .unknown))
        XCTAssertNil(AlertPush.parse(["v": 2, "kind": "server.changed", "server_change": "quiet_hours_on"]))
        XCTAssertFalse(AlertPush.server(change: .quietHoursOff).quiet)
    }

    /// The notices' words are the contract's (contract.ServerAlertText), in its order, and the
    /// same as the APNs alerts the fixtures carry.
    func testServerAlertTexts() throws {
        struct Alerts: Decodable {
            struct Alert: Decodable {
                var server_change: String
                var title: String
                var body: String
            }

            var alerts: [Alert]
        }
        let file = try LinkJSON.decode(Alerts.self, from: try Repo.data("server/callsvc/contract/testdata/server_alerts.json"))
        XCTAssertEqual(file.alerts.map(\.server_change), ServerChange.allCases.filter { $0 != .unknown }.map(\.rawValue), "every change, in order")
        for alert in file.alerts {
            let change = try XCTUnwrap(ServerChange(rawValue: alert.server_change), alert.server_change)
            XCTAssertEqual(change.alertText?.title, alert.title, alert.server_change)
            XCTAssertEqual(change.alertText?.body, alert.body, alert.server_change)
        }
        XCTAssertNil(ServerChange.unknown.alertText)
        for (fixture, change) in [("push_apns_server_changed.json", ServerChange.quietHoursOn), ("push_apns_server_changed_phone_removed.json", .phoneRemoved)] {
            let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: try Repo.fixture(fixture)) as? [String: Any])
            let alert = try XCTUnwrap((json["aps"] as? [String: Any])?["alert"] as? [String: String])
            XCTAssertEqual(alert["title"], change.alertText?.title, fixture)
            XCTAssertEqual(alert["body"], change.alertText?.body, fixture)
        }
    }

    func testParsesNumbersAsNumbersOrStrings() {
        let want = VoIPPushParse.ok(VoIPPush(callId: id, expiresAt: Date(timeIntervalSince1970: 1000), sentAt: Date(timeIntervalSince1970: 940)))
        XCTAssertEqual(VoIPPushParser.parse(incoming()), want)
        XCTAssertEqual(VoIPPushParser.parse(incoming(["v": "1", "expires_at": "1000", "sent_at_ms": "940000"])), want)
        XCTAssertEqual(VoIPPushParser.parse(incoming(["v": NSNumber(value: 1), "expires_at": NSNumber(value: 1000)])), want)
        // sent_at_ms is optional.
        var noSent = incoming()
        noSent["sent_at_ms"] = nil
        XCTAssertEqual(VoIPPushParser.parse(noSent), .ok(VoIPPush(callId: id, expiresAt: Date(timeIntervalSince1970: 1000), sentAt: nil)))
    }

    /// An unusable push is still reported to CallKit: under the call id when it is one.
    func testUnusablePushesKeepTheCallIdWhenTheyCan() {
        let uuid = UUID(uuidString: id)!
        XCTAssertEqual(VoIPPushParser.parse(incoming(["v": 2])), .unusable(uuid: uuid))
        XCTAssertEqual(VoIPPushParser.parse(incoming(["kind": "call.ended"])), .unusable(uuid: uuid))
        XCTAssertEqual(VoIPPushParser.parse(incoming(["expires_at": "soon"])), .unusable(uuid: uuid))
        // Upper-case ids aren't the server's call ids (it always sends lower case).
        XCTAssertEqual(VoIPPushParser.parse(incoming(["call_id": id.uppercased()])), .unusable(uuid: uuid))
        for bad in [incoming(["call_id": "not-a-uuid"]), [:], ["aps": ["alert": "hi"]]] {
            guard case .unusable = VoIPPushParser.parse(bad) else { XCTFail("accepted \(bad)"); continue }
        }
        guard case .unusable = VoIPPushParser.parse(json: Data("not json".utf8)) else { return XCTFail("accepted junk") }
    }

    func testCallIdIsTheCallKitUUID() {
        XCTAssertEqual(VoIPPush(callId: id, expiresAt: Date(), sentAt: nil).uuid, UUID(uuidString: id))
        XCTAssertEqual(VoIPPush(callId: id, expiresAt: Date(), sentAt: nil).uuid.uuidString.lowercased(), id)
    }

    func testDedupeOncePerCallAndKind() {
        var d = PushDedupe(keep: 1)
        let t0 = Date(timeIntervalSince1970: 0)
        XCTAssertTrue(d.firstTime(PushDedupe.key(callId: id), now: t0))
        XCTAssertFalse(d.firstTime(PushDedupe.key(callId: id), now: t0.addingTimeInterval(0.01)))
        XCTAssertTrue(d.firstTime(PushDedupe.key(callId: id, kind: "call.ended"), now: t0.addingTimeInterval(0.02)))
        // Survives a restart through snapshot/restore, and forgets after `keep`.
        var restored = PushDedupe(keep: 1)
        restored.restore(d.snapshot, now: t0.addingTimeInterval(0.5))
        XCTAssertFalse(restored.firstTime(PushDedupe.key(callId: id), now: t0.addingTimeInterval(0.6)))
        XCTAssertTrue(restored.firstTime(PushDedupe.key(callId: id), now: t0.addingTimeInterval(2)))
        XCTAssertEqual(PushDedupe().keep, 24 * 60 * 60)
    }

    func testPolicy() {
        let push = VoIPPush(callId: id, expiresAt: Date(timeIntervalSince1970: 1000), sentAt: nil)
        let before = Date(timeIntervalSince1970: 999)
        func decide(firstTime: Bool = true, current: String? = nil, busy: Bool = false, enrolled: Bool = true, now: Date = before) -> VoIPPushAction {
            VoIPPushPolicy.decide(push, firstTime: firstTime, currentCallId: current, lineBusy: busy, enrolled: enrolled, now: now)
        }
        XCTAssertEqual(decide(), .ring)
        XCTAssertEqual(decide(current: id), .alreadyShown)
        XCTAssertEqual(decide(firstTime: false, current: id), .alreadyShown)
        XCTAssertEqual(decide(enrolled: false), .reportAndEnd(.failed))
        XCTAssertEqual(decide(firstTime: false), .reportAndEnd(.remoteEnded))
        XCTAssertEqual(decide(now: Date(timeIntervalSince1970: 1000)), .reportAndEnd(.unanswered))
        XCTAssertEqual(decide(current: "another", busy: true), .reportAndEnd(.failed))
    }
}
