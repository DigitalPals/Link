import Foundation
import XCTest
@testable import LinkKit

/// `GET /v1/status` (contract 4.11): the fixtures, what they mean on the Status screen and
/// in the toolbar's signal bars, and when the model reads. The same rules as Android's.
@MainActor
final class StatusTests: XCTestCase {
    private let amsterdam = TimeZone(identifier: "Europe/Amsterdam")!
    private let now = date("2033-05-18T03:33:20Z")

    private func fixture(_ name: String) throws -> StatusResponse {
        try LinkJSON.decode(StatusResponse.self, from: try Repo.fixture(name))
    }

    func testFixturesRoundTripWithKnownValues() throws {
        for name in ["status_response.json", "status_response_no_service.json", "status_response_no_gateway.json"] {
            let data = try Repo.fixture(name)
            let status = try LinkJSON.decode(StatusResponse.self, from: data)
            // Every field is modelled: encoding the decoded status gives the fixture back.
            try assertSameJSON(try LinkJSON.encode(status), data, name)
            if let radio = status.gateway.radio {
                XCTAssertNotEqual(radio.serviceValue, .unknown, name)
                XCTAssertNotEqual(radio.ratValue, .unknown, name)
            }
            XCTAssertNotEqual(status.line.routeValue, .unknown, name)
            XCTAssertTrue(status.line.issues.allSatisfy(LineIssueText.issues.contains), name)
            XCTAssertEqual(status.phones.filter(\.thisDevice).count, 1, name)
        }
        let good = try fixture("status_response.json")
        XCTAssertEqual(good.gateway.radio, GatewayRadio(service: "in", level: 3, rat: "lte", rsrp: -98, rsrq: -11, sinr: 9, roaming: false, ageS: 4))
        XCTAssertEqual(
            good.gateway.battery,
            GatewayBattery(percent: 78, charge: "charging", deciC: 304, health: "good", cycles: 312, care: "on", careLimitPercent: 80)
        )
        XCTAssertEqual(good.gateway.battery?.healthValue, .good)
        XCTAssertEqual(good.gateway.battery?.careValue, .on)
        XCTAssertEqual(good.gateway.radioHistory.count, 4)
        let bare = try fixture("status_response_no_gateway.json")
        XCTAssertEqual(bare.gateway.stateValue, .unavailable)
        XCTAssertNil(bare.gateway.radio)
        XCTAssertNil(bare.phones[0].lastSeenAt)
    }

    func testLineAlertWordsAreTheContracts() throws {
        XCTAssertEqual(LineIssueText.text("gateway_no_service", "down")?.title, "Calls can't reach you")
        XCTAssertEqual(LineIssueText.text("gateway_no_service", "down")?.body, "The Pixel has no mobile signal. Calls to your number go to voicemail.")
        XCTAssertEqual(LineIssueText.text("gateway_no_service", "restored")?.title, "Mobile signal restored")
        XCTAssertEqual(LineIssueText.text("gateway_no_service", "restored")?.body, "The Pixel has mobile signal again.")
        // trunk_unregistered stays on the wire; it now means the Pixel's line to Link.
        XCTAssertEqual(LineIssueText.text("trunk_unregistered", "down")?.title, "Calls can't reach you")
        XCTAssertEqual(LineIssueText.text("trunk_unregistered", "down")?.body, "The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones.")
        XCTAssertEqual(LineIssueText.text("trunk_unregistered", "restored")?.title, "Pixel reconnected for calls")
        XCTAssertEqual(LineIssueText.text("trunk_unregistered", "restored")?.body, "The Pixel is connected to Link for calls again.")
        XCTAssertEqual(LineIssueText.text("sms_unavailable", "down")?.title, "Texts aren't working")
        XCTAssertEqual(LineIssueText.text("sms_unavailable", "down")?.body, "Link can't send or receive texts through the Pixel.")
        XCTAssertEqual(LineIssueText.text("sms_unavailable", "restored")?.title, "Texts work again")
        XCTAssertEqual(LineIssueText.text("sms_unavailable", "restored")?.body, "Link can send and receive texts again.")
        XCTAssertEqual(LineIssueText.text("asterisk_unreachable", "down")?.body, "The call service lost Asterisk. Calls won't ring your phones.")
        XCTAssertEqual(LineIssueText.text("asterisk_unreachable", "restored")?.body, "The call service reaches Asterisk again.")
        // The server's own alert (fixture push_apns_line_status.json) has the same words.
        let push = try XCTUnwrap(JSONSerialization.jsonObject(with: try Repo.fixture("push_apns_line_status.json")) as? [String: Any])
        let alert = try XCTUnwrap((push["aps"] as? [String: Any])?["alert"] as? [String: String])
        let words = try XCTUnwrap(LineIssueText.text(try XCTUnwrap(push["issue"] as? String), try XCTUnwrap(push["status"] as? String)))
        XCTAssertEqual(alert["title"], words.title)
        XCTAssertEqual(alert["body"], words.body)
        for issue in LineIssueText.issues {
            for status in ["down", "restored"] {
                let text = try XCTUnwrap(LineIssueText.text(issue, status), "\(issue) \(status)")
                XCTAssertFalse((text.title + text.body).contains("FRITZ"), "\(issue) \(status)")
            }
        }
        XCTAssertNil(LineIssueText.text("power_cut", "down"))
        XCTAssertNil(LineIssueText.text("trunk_unregistered", "flapping"))
    }

    func testBarsShowOnlyWithAPairedGateway() throws {
        let good = try fixture("status_response.json").gateway
        XCTAssertEqual(StatusRules.bars(good, stale: false), .init(bars: 3, label: "4G", noService: false, dim: false))
        XCTAssertEqual(StatusRules.bars(good, stale: false)?.description, "Pixel signal: 3 of 4 bars, 4G")
        XCTAssertEqual(StatusRules.bars(good, stale: true)?.dim, true)
        let out = try fixture("status_response_no_service.json").gateway
        XCTAssertEqual(StatusRules.bars(out, stale: false), .init(bars: 0, label: nil, noService: true, dim: false))
        XCTAssertEqual(StatusRules.bars(out, stale: false)?.description, "Pixel: no mobile service")
        XCTAssertNil(StatusRules.bars(try fixture("status_response_no_gateway.json").gateway, stale: false))
        XCTAssertNil(StatusRules.bars(nil, stale: false))
        var offline = good
        offline.online = false
        offline.radio = nil
        XCTAssertEqual(StatusRules.bars(offline, stale: false), .init(bars: 0, label: nil, noService: false, dim: true))
        XCTAssertEqual(StatusRules.bars(offline, stale: false)?.description, "Pixel signal not known")
        var nsa = good
        nsa.radio?.rat = "nr_nsa"
        nsa.radio?.level = 4
        XCTAssertEqual(StatusRules.bars(nsa, stale: false), .init(bars: 4, label: "5G", noService: false, dim: false))
        XCTAssertEqual(RadioTech.allCases.map(StatusRules.shortName), ["5G", "5G", "4G", "3G", "2G", nil, nil])
    }

    func testMobileLineAndTheStrip() throws {
        let good = try fixture("status_response.json").gateway
        XCTAssertEqual(StatusRules.mobile(good), .init("Mobile line", "Good signal · 4G", .good))
        XCTAssertEqual(StatusRules.details(good.radio), "RSRP\u{a0}\u{2212}98\u{a0}dBm · RSRQ\u{a0}\u{2212}11\u{a0}dB · SINR\u{a0}9\u{a0}dB")
        var roaming = good
        roaming.radio?.roaming = true
        XCTAssertEqual(StatusRules.mobile(roaming), .init("Mobile line", "Good signal · 4G · Roaming", .warn))
        XCTAssertEqual(StatusRules.mobile(try fixture("status_response_no_service.json").gateway), .init("Mobile line", "No service", .bad))

        let slots = StatusRules.strip(good.radioHistory, serverNow: now)
        XCTAssertEqual(slots.count, 288)
        // 03:30 is the newest slot, 03:10 four slots before it; 03:25 has no sample.
        XCTAssertEqual(Array(slots.suffix(5)), [.good, .good, .bad, nil, .good])
        XCTAssertEqual(slots.compactMap { $0 }.count, 4)
        let far = [GatewayRadioBucket(at: "2033-05-17T03:30:00Z", low: 3, high: 3, rat: "lte", noService: false),
                   GatewayRadioBucket(at: "2033-05-18T04:00:00Z", low: 3, high: 3, rat: "lte", noService: false)]
        XCTAssertTrue(StatusRules.strip(far, serverNow: now).allSatisfy { $0 == nil })
        // History that starts after the strip does says since when.
        XCTAssertEqual(StatusRules.stripSummary(good.radioHistory, serverNow: now, timeZone: amsterdam), "No service for 5 minutes since 05:10")
        let weak = [GatewayRadioBucket(at: "2033-05-18T03:30:00Z", low: 1, high: 3, rat: "lte", noService: false)]
        XCTAssertEqual(StatusRules.stripSummary(weak, serverNow: now, timeZone: amsterdam), "In service since 05:30")
        let yesterday = [GatewayRadioBucket(at: "2033-05-17T21:40:00Z", low: 3, high: 3, rat: "lte", noService: false)] + weak
        XCTAssertEqual(StatusRules.stripSummary(yesterday, serverNow: now, timeZone: amsterdam), "In service since yesterday 23:40")
        // A whole day of history: no start time.
        let day = [GatewayRadioBucket(at: "2033-05-17T03:35:00Z", low: 3, high: 3, rat: "lte", noService: false)] + weak
        XCTAssertEqual(StatusRules.stripSummary(day, serverNow: now, timeZone: amsterdam), "In service the whole time")
        let dayWithGap = [GatewayRadioBucket(at: "2033-05-17T03:35:00Z", low: 0, high: 3, rat: "lte", noService: true)] + weak
        XCTAssertEqual(StatusRules.stripSummary(dayWithGap, serverNow: now, timeZone: amsterdam), "No service for 5 minutes")
        XCTAssertTrue(StatusRules.stripSummary([], serverNow: now, timeZone: amsterdam).hasPrefix("No history yet"))
    }

    func testPixelServerAndPhones() throws {
        let good = try fixture("status_response.json")
        let out = try fixture("status_response_no_service.json")
        let bare = try fixture("status_response_no_gateway.json")
        XCTAssertEqual(StatusRules.connection(good.gateway, serverNow: now, timeZone: amsterdam), .init("Connection", "Online", .good))
        var offline = good.gateway
        offline.online = false
        XCTAssertEqual(StatusRules.connection(offline, serverNow: now.addingTimeInterval(600), timeZone: amsterdam),
                       .init("Connection", "Offline · last seen 05:33 · 10 min ago", .bad))
        XCTAssertEqual(StatusRules.battery(good.gateway.battery), .init("Battery", "78 % · Charging · Good · 312 cycles · Limited to 80%", .good))
        // An older Gateway reports none of it; a Pixel that can't limit its charge, or a
        // battery that isn't well, needs a look; values a newer Gateway adds are left out.
        XCTAssertEqual(StatusRules.battery(GatewayBattery(percent: 78, charge: "charging", deciC: 304)), .init("Battery", "78 % · Charging", .good))
        XCTAssertEqual(
            StatusRules.battery(GatewayBattery(percent: 80, charge: "paused", deciC: 300, health: "good", cycles: 1, care: "unavailable")),
            .init("Battery", "80 % · Plugged in, not charging · Good · 1 cycle · Can't limit charging", .warn)
        )
        XCTAssertEqual(
            StatusRules.battery(GatewayBattery(percent: 100, charge: "full", deciC: 300, health: "overheat", care: "off")),
            .init("Battery", "100 % · Full · Overheating · Charges to 100%", .warn)
        )
        XCTAssertEqual(
            StatusRules.battery(GatewayBattery(percent: 100, charge: "full", deciC: 300, health: "swollen", care: "sideways")),
            .init("Battery", "100 % · Full", .good)
        )
        var unwell = good.gateway
        unwell.battery?.care = "unavailable"
        unwell.battery?.careLimitPercent = nil
        XCTAssertEqual(StatusRules.pixelTone(unwell), .warn)
        // One rule in both apps: bad health or care unavailable; care off or on is fine.
        XCTAssertTrue(StatusRules.batteryNeedsLook(GatewayBattery(percent: 80, charge: "full", deciC: 300, health: "good", care: "unavailable")))
        XCTAssertTrue(StatusRules.batteryNeedsLook(GatewayBattery(percent: 80, charge: "full", deciC: 300, health: "cold", care: "on")))
        XCTAssertFalse(StatusRules.batteryNeedsLook(GatewayBattery(percent: 80, charge: "full", deciC: 300, health: "good", care: "off")))
        XCTAssertFalse(StatusRules.batteryNeedsLook(GatewayBattery(percent: 80, charge: "full", deciC: 300, health: "unknown")))
        XCTAssertEqual(StatusRules.temperature(good.gateway.battery), .init("Temperature", "30.4 °C", .good))
        XCTAssertEqual(StatusRules.temperature(GatewayBattery(percent: 50, charge: "full", deciC: -5)).value, "\u{2212}0.5 °C")
        XCTAssertEqual(StatusRules.pixelTone(good.gateway), .good)
        XCTAssertEqual(StatusRules.pixelTone(out.gateway), .warn)
        XCTAssertEqual(StatusRules.pixelTone(offline), .bad)
        XCTAssertEqual(StatusRules.pixelTone(bare.gateway), .bad)
        XCTAssertEqual(StatusRules.mobile(bare.gateway), .init("Mobile line", "No Gateway paired", .bad))
        XCTAssertEqual(StatusRules.connection(bare.gateway, serverNow: now, timeZone: amsterdam), .init("Connection", "No Gateway paired", .bad))

        XCTAssertEqual(StatusRules.line(good.line), .init("Calls", "Through the Pixel · registered", .good))
        // Calls go only through the Pixel, even with no Gateway paired; an older server's
        // "fritzbox" is a route this app doesn't know.
        XCTAssertEqual(bare.line.routeValue, .gateway)
        XCTAssertEqual(StatusRules.line(bare.line), .init("Calls", "Through the Pixel · not checked"))
        XCTAssertEqual(LineRoute.allCases, [.gateway, .unknown])
        var older = bare.line
        older.route = "fritzbox"
        XCTAssertEqual(older.routeValue, .unknown)
        XCTAssertEqual(StatusRules.line(older), .init("Calls", "Route not known · not checked"))
        XCTAssertEqual(StatusRules.serverTone(good.server, good.line), .good)
        XCTAssertEqual(StatusRules.serverTone(out.server, out.line), .bad)
        XCTAssertEqual(StatusRules.issues(out.line), ["The Pixel has no mobile signal. Calls to your number go to voicemail."])
        XCTAssertEqual(StatusRules.upSince(good.server, serverNow: now, timeZone: amsterdam), "since yesterday 21:00")
        XCTAssertEqual(StatusRules.phone(good.phones[0]), .init("Pixel 9 (this phone)", "Android · 0.13.0 (13) · Can ring", .good))
        XCTAssertEqual(StatusRules.phonesTone(out.phones), .warn)
    }

    func testReadsEvery5sOnTheScreenAnd30sForTheBars() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.status
        func answer() { r.transport.answer("GET /v1/status", fixture: "status_response.json", headers: ["Date": "Wed, 18 May 2033 03:33:20 GMT"]) }
        func reads() -> Int { r.transport.requests.filter { $0.url.path == "/v1/status" }.count }
        func advance(_ seconds: TimeInterval) async {
            let end = r.clock.now.addingTimeInterval(seconds)
            while r.clock.fireNext(until: end) { await r.settle() }
            r.clock.now = end
            await r.settle()
        }
        XCTAssertNil(s.interval)
        answer()
        s.setBarsVisible(true)
        await advance(0)
        XCTAssertEqual(reads(), 1)
        XCTAssertEqual(s.status?.line.route, "gateway")
        XCTAssertEqual(s.bars(at: r.clock.now), .init(bars: 3, label: "4G", noService: false, dim: false))
        XCTAssertEqual(s.offset, date("2033-05-18T03:33:20Z").timeIntervalSince(r.clock.now), accuracy: 1)
        answer()
        await advance(30)
        XCTAssertEqual(reads(), 2)

        // Status opens from the bars: the read that just ended counts, then every 5 s.
        s.setScreenVisible(true)
        await advance(1)
        XCTAssertEqual(reads(), 2)
        answer()
        await advance(4)
        XCTAssertEqual(reads(), 3)
        answer()
        await advance(5)
        XCTAssertEqual(reads(), 4)

        // Away from the lists and Status: no reads.
        s.setScreenVisible(false)
        s.setBarsVisible(false)
        await advance(600)
        XCTAssertEqual(reads(), 4)
        XCTAssertTrue(s.stale(at: r.clock.now))
        XCTAssertEqual(s.bars(at: r.clock.now)?.dim, true)
    }

    func testOlderLinkUnreachableAndSignOut() async throws {
        let r = ModelRig(enrolled: true)
        let s = r.model.status
        r.transport.answer("GET /v1/status", fixture: "status_response.json")
        await s.read()
        XCTAssertTrue(s.available)
        // No answer: the last one stays, dimmed.
        await s.read()
        XCTAssertTrue(s.unreachable)
        XCTAssertNotNil(s.status)
        XCTAssertEqual(s.bars(at: r.clock.now)?.dim, true)
        // An older Link: no bars, no Settings row.
        r.transport.answer("GET /v1/status", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await s.read()
        XCTAssertTrue(s.notFound)
        XCTAssertFalse(s.available)
        XCTAssertNil(s.bars(at: r.clock.now))
        // Paused, then signed out here: everything goes.
        r.transport.answer("GET /v1/status", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        await s.read()
        XCTAssertTrue(s.paused)
        r.model.signOutHere()
        XCTAssertNil(s.status)
        XCTAssertFalse(s.paused)
        XCTAssertFalse(s.notFound)
    }

    func testHTTPDate() {
        XCTAssertEqual(HTTPDate.parse("Wed, 18 May 2033 03:33:20 GMT"), date("2033-05-18T03:33:20Z"))
        XCTAssertNil(HTTPDate.parse("soon"))
    }
}
