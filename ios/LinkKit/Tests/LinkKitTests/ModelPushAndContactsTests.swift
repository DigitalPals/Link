import Foundation
import XCTest
@testable import LinkKit

/// The push key, the push registration with the alert token and the app's version, alert
/// pushes, and names from the phone's contacts.
@MainActor
final class ModelPushAndContactsTests: XCTestCase {
    static let alertToken = "0a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f9"

    /// device_view.json with this phone's version and environment, so it needs no new registration.
    func device(alert: Bool, version: String = "0.1.0 (2)", environment: String = "sandbox", pushKeySet: Bool = true, enabled: Bool = true) -> String {
        """
        {"device_id":"9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d","name":"iPhone Duo","platform":"ios","enabled":\(enabled),
         "app_version":"\(version)","created_at":"2026-12-10T20:15:00Z",
         "push":{"registered":true,"alert_registered":\(alert),"provider":"apns_voip","environment":"\(environment)"},
         "push_key_set":\(pushKeySet),"sip_username":"dev-9b1e4c2a5d3f4a6b8c7d1e2f3a4b5c6d"}
        """
    }

    func view(_ json: String) -> DeviceView { try! LinkJSON.decode(DeviceView.self, from: Data(json.utf8)) }

    func error(_ code: String) -> String { #"{"error":{"code":"\#(code)","message":"x"}}"# }

    // MARK: Push key

    func testAPhoneWithAPushKeyDoesntAskForOne() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self"])
    }

    func testAPhoneEnrolledBeforePushKeysAsksOnce() async throws {
        let r = ModelRig(enrolled: true, pushKey: false)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "POST /v1/devices/self/rotate"])
        guard r.transport.requests.count == 2 else { return }
        try assertSameJSON(try XCTUnwrap(r.transport.requests[1].body), try Repo.fixture("rotate_push_key_request.json"))
        let key = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
        XCTAssertEqual(try r.store.load()?.pushKey, key, "stored before it is used")
        XCTAssertEqual(r.model.credentials?.pushKey, key)
        XCTAssertEqual(r.model.credentials?.apiToken, ModelRig.credentials.apiToken, "nothing else rotated")

        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths().filter { $0.hasSuffix("/rotate") }.count, 1, "once")

        // Sign-out forgets it with the rest of the credentials.
        r.model.signOutHere()
        XCTAssertNil(try r.store.load())
        XCTAssertNil(r.model.credentials?.pushKey)
    }

    func testAskingForThePushKeyAgainOnlyAfterANetworkFailure() async {
        let r = ModelRig(enrolled: true, pushKey: false)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        r.transport.fail("POST /v1/devices/self/rotate", TransportError.unreachable("down"))
        await r.model.refreshDevice()
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        r.transport.answer("POST /v1/devices/self/rotate", status: 400, body: #"{"error":{"code":"invalid_request","message":"x"}}"#)
        await r.model.refreshDevice()
        XCTAssertNil(r.model.credentials?.pushKey)
        // A refusal isn't asked again until the next launch.
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths().filter { $0.hasSuffix("/rotate") }.count, 2)
        XCTAssertTrue(r.model.enrolled)

        // A malformed key is never stored.
        let bad = ModelRig(enrolled: true, pushKey: false)
        bad.transport.answer("GET /v1/devices/self", body: device(alert: false))
        bad.transport.answer("POST /v1/devices/self/rotate", body: #"{"credentials":{"push_key":"short"}}"#)
        await bad.model.refreshDevice()
        XCTAssertNil(try bad.store.load()?.pushKey)
    }

    /// The server lost the phone's push key (`push_key_set` false: its state was restored
    /// from before the key): the phone asks for a new one, keeping the old until it has it.
    func testAPushKeyTheServerLostIsReplaced() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false, pushKeySet: false))
        r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "POST /v1/devices/self/rotate"])
        guard r.transport.requests.count == 2 else { return }
        try assertSameJSON(try XCTUnwrap(r.transport.requests[1].body), try Repo.fixture("rotate_push_key_request.json"))
        let key = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
        XCTAssertNotEqual(key, ModelRig.pushKey)
        XCTAssertEqual(try r.store.load()?.pushKey, key)
        XCTAssertEqual(r.model.credentials?.pushKey, key)

        // Once per launch, whatever the server says next.
        r.transport.answer("GET /v1/devices/self", body: device(alert: false, pushKeySet: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths().filter { $0.hasSuffix("/rotate") }.count, 1)

        // A refusal keeps the old key and isn't asked again until the next launch.
        let refused = ModelRig(enrolled: true)
        refused.transport.answer("GET /v1/devices/self", body: device(alert: false, pushKeySet: false))
        refused.transport.answer("POST /v1/devices/self/rotate", status: 400, body: #"{"error":{"code":"invalid_request","message":"x"}}"#)
        await refused.model.refreshDevice()
        refused.transport.answer("GET /v1/devices/self", body: device(alert: false, pushKeySet: false))
        await refused.model.refreshDevice()
        XCTAssertEqual(refused.paths().filter { $0.hasSuffix("/rotate") }.count, 1)
        XCTAssertEqual(refused.model.credentials?.pushKey, ModelRig.pushKey)
    }

    /// A call's caller didn't open with the phone's key: the engine only marks it (no request
    /// in the PushKit path); the next refresh asks for a new key.
    func testACallerThatDidntOpenBringsANewPushKey() async {
        let r = ModelRig(enrolled: true)
        r.model.engine.callerUnopened = true
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "POST /v1/devices/self/rotate"])
        XCTAssertEqual(r.model.credentials?.pushKey, "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8")
        XCTAssertFalse(r.model.engine.callerUnopened, "cleared once the new key is kept")

        // Out of reach: asked again at the next refresh.
        let offline = ModelRig(enrolled: true)
        offline.model.engine.callerUnopened = true
        offline.transport.answer("GET /v1/devices/self", body: device(alert: false))
        offline.transport.fail("POST /v1/devices/self/rotate", TransportError.unreachable("down"))
        await offline.model.refreshDevice()
        XCTAssertTrue(offline.model.engine.callerUnopened)
        offline.transport.answer("GET /v1/devices/self", body: device(alert: false))
        offline.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await offline.model.refreshDevice()
        XCTAssertEqual(offline.paths().filter { $0.hasSuffix("/rotate") }.count, 2)
        XCTAssertFalse(offline.model.engine.callerUnopened)
    }

    /// The mark is kept at once (the push may have launched Link in the background, which
    /// iOS ends before any refresh), so the next launch asks for the new key.
    func testACallerThatDidntOpenIsKeptForTheNextLaunch() async {
        let r = ModelRig(enrolled: true)
        r.model.engine.callerCipher = CallerSealTests.FakeCipher(nil)
        r.model.engine.receivePush(.ok(VoIPPush(
            callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: r.clock.now, caller: CallerInPushTests.sealed
        ))) {}
        XCTAssertTrue(r.local.pushKeyStale, "kept in the PushKit path")

        let next = ModelRig(enrolled: true)
        next.local.pushKeyStale = true
        next.transport.answer("GET /v1/devices/self", body: device(alert: false))
        next.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await next.model.refreshDevice()
        XCTAssertEqual(next.paths(), ["GET /v1/devices/self", "POST /v1/devices/self/rotate"])
        XCTAssertFalse(next.local.pushKeyStale, "cleared once the new key is kept")

        // Before the first unlock the mark can't be written: it is once the local state is
        // read again.
        let locked = ModelRig(enrolled: true)
        locked.model.engine.callerUnopened = true
        locked.model.reloadLocalState()
        XCTAssertTrue(locked.local.pushKeyStale)

        // Sign-out forgets it.
        r.model.signOutHere()
        XCTAssertFalse(r.local.pushKeyStale)
        XCTAssertFalse(r.model.engine.callerUnopened)
    }

    /// Once a refresh finds the key working (the server has it, no caller failed since), a
    /// later loss is replaced without a restart; a server that keeps refusing is still
    /// asked once per launch (`testAPushKeyTheServerLostIsReplaced`).
    func testAPushKeyLostAgainLaterIsReplacedAgain() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false, pushKeySet: false))
        r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await r.model.refreshDevice()
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        r.transport.answer("GET /v1/devices/self", body: device(alert: false, pushKeySet: false))
        r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths().filter { $0.hasSuffix("/rotate") }.count, 2)

        // Working again, then a caller that doesn't open.
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        r.local.pushKeyStale = true
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths().filter { $0.hasSuffix("/rotate") }.count, 3)
        XCTAssertFalse(r.local.pushKeyStale)
    }

    /// A server error, too many requests or a paused phone isn't a refusal: asked again at
    /// the next refresh, as when the server is out of reach. A refusal of the request itself
    /// waits for the next launch.
    func testAPushKeyIsAskedForAgainAfterAServerError() async {
        let cases: [(status: Int, code: String, asks: Int)] = [
            (500, "internal", 2), (503, "unavailable", 2), (429, "rate_limited", 2), (403, "device_disabled", 2),
            (400, "invalid_request", 1), (422, "invalid_request", 1),
        ]
        for c in cases {
            let r = ModelRig(enrolled: true, pushKey: false)
            r.transport.answer("GET /v1/devices/self", body: device(alert: false))
            r.transport.answer("POST /v1/devices/self/rotate", status: c.status, body: error(c.code))
            await r.model.refreshDevice()
            r.transport.answer("GET /v1/devices/self", body: device(alert: false))
            r.transport.answer("POST /v1/devices/self/rotate", fixture: "rotate_push_key_response.json")
            await r.model.refreshDevice()
            XCTAssertEqual(r.paths().filter { $0.hasSuffix("/rotate") }.count, c.asks, "\(c.status) \(c.code)")
            XCTAssertEqual(r.model.credentials?.pushKey != nil, c.asks == 2, "\(c.status) \(c.code)")
            XCTAssertTrue(r.model.enrolled)
        }
    }

    // MARK: Push registration

    func testEveryRegistrationCarriesBothTokensAndTheVersion() async throws {
        let r = ModelRig(enrolled: true)
        r.tokens.alert = .token(Self.alertToken)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false, version: "0.1.0 (1)"))
        r.transport.answer("PUT /v1/devices/self/push", body: device(alert: true))
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "PUT /v1/devices/self/push"])
        guard r.transport.requests.count == 2 else { return }
        let sent = try r.body(1)
        XCTAssertEqual(sent["provider"] as? String, "apns_voip")
        XCTAssertEqual(sent["token"] as? String, "7c1d2e3f")
        XCTAssertEqual(sent["environment"] as? String, "sandbox")
        XCTAssertEqual(sent["alert_token"] as? String, Self.alertToken)
        XCTAssertEqual(sent["app_version"] as? String, "0.1.0 (2)")
        XCTAssertEqual(r.model.line.device?.push.alertRegistered, true)

        // Notifications turned off: the next registration leaves the alert token out, which
        // unregisters it on the server.
        r.tokens.alert = .off
        r.transport.answer("PUT /v1/devices/self/push", body: device(alert: false))
        r.tokens.onChange?("7c1d2e3f")
        await r.settle()
        guard r.transport.requests.count == 3 else { return XCTFail("no registration after the alert token went") }
        let again = try r.body(2)
        XCTAssertNil(again["alert_token"])
        XCTAssertEqual(again["token"] as? String, "7c1d2e3f")
        XCTAssertEqual(again["app_version"] as? String, "0.1.0 (2)")
    }

    func testRegistersAgainOnlyWhenSomethingDiffers() async {
        // Same version, environment and alert token: nothing to send.
        let same: [(AlertTokenState, String)] = [
            (.token(Self.alertToken), device(alert: true)),
            (.off, device(alert: false)),
            // A fresh token is on its way: it registers when it comes; nothing is unregistered.
            (.pending(last: nil), device(alert: true)),
            (.pending(last: Self.alertToken), device(alert: false)),
        ]
        for (alert, view) in same {
            let r = ModelRig(enrolled: true)
            r.tokens.alert = alert
            r.transport.answer("GET /v1/devices/self", body: view)
            await r.model.refreshDevice()
            XCTAssertEqual(r.paths(), ["GET /v1/devices/self"], "\(alert)")
        }

        let differing: [(alert: AlertTokenState, view: String)] = [
            (.off, device(alert: true)), // the server still has one this phone dropped
            (.token(Self.alertToken), device(alert: true, version: "0.1.0 (1)")), // an update
            (.token(Self.alertToken), device(alert: true, environment: "production")),
        ]
        for (alert, view) in differing {
            let r = ModelRig(enrolled: true)
            r.tokens.alert = alert
            r.transport.answer("GET /v1/devices/self", body: view)
            r.transport.answer("PUT /v1/devices/self/push", body: view)
            await r.model.refreshDevice()
            XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "PUT /v1/devices/self/push"], view)
        }
    }

    /// PushKit's VoIP token usually comes before iOS answers with the alert token, and a
    /// registration replaces the previous one: until the fresh token comes, the last one is
    /// sent, so the server keeps sending texts and line alerts (also after a background
    /// launch for a call).
    func testWhileTheAlertTokenIsOnItsWayTheLastOneIsSent() async throws {
        let r = ModelRig(enrolled: true)
        r.tokens.alert = .pending(last: Self.alertToken)
        r.transport.answer("PUT /v1/devices/self/push", body: device(alert: true))
        r.tokens.onChange?("7c1d2e3f")
        await r.settle()
        XCTAssertEqual(r.paths(), ["PUT /v1/devices/self/push"])
        guard r.transport.requests.count == 1 else { return }
        XCTAssertEqual(try r.body(0)["alert_token"] as? String, Self.alertToken)

        // A first launch with nothing kept: nothing to send yet, and nothing unregistered.
        let first = ModelRig(enrolled: true)
        first.tokens.alert = .pending(last: nil)
        first.transport.answer("PUT /v1/devices/self/push", body: device(alert: false))
        first.tokens.onChange?("7c1d2e3f")
        await first.settle()
        XCTAssertNil(try first.body(0)["alert_token"])
        XCTAssertEqual(first.tokens.renewals, 0)
    }

    /// APNs refused the alert token, so the server dropped it (`alert_registered` false while
    /// notifications are allowed): iOS is asked for it again instead of the same token being
    /// sent again, once per launch.
    func testAnAlertTokenTheServerDroppedIsAskedForAgain() async {
        let r = ModelRig(enrolled: true)
        r.tokens.alert = .token(Self.alertToken)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self"], "the same token isn't sent again")
        XCTAssertEqual(r.tokens.renewals, 1)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.tokens.renewals, 1, "once per launch")
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "GET /v1/devices/self"])

        // The event stream says so too (the server publishes the device when it drops it).
        let streamed = ModelRig(enrolled: true)
        streamed.tokens.alert = .token(Self.alertToken)
        streamed.model.deviceChanged(view(device(alert: false)))
        XCTAssertEqual(streamed.tokens.renewals, 1)
        XCTAssertTrue(streamed.transport.requests.isEmpty)

        // Notifications off, or the token still on its way: nothing to ask.
        for alert: AlertTokenState in [.off, .pending(last: Self.alertToken)] {
            let other = ModelRig(enrolled: true)
            other.tokens.alert = alert
            other.model.deviceChanged(view(device(alert: false)))
            XCTAssertEqual(other.tokens.renewals, 0, "\(alert)")
        }
    }

    /// Asked again once the server had a token in between, or when iOS's answer couldn't be
    /// registered (out of reach).
    func testAnAlertTokenDroppedAgainIsAskedForAgain() async {
        let r = ModelRig(enrolled: true)
        r.tokens.alert = .token(Self.alertToken)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.tokens.renewals, 1)
        r.transport.answer("GET /v1/devices/self", body: device(alert: true))
        await r.model.refreshDevice()
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.tokens.renewals, 2, "dropped again after the server had it")

        r.transport.fail("PUT /v1/devices/self/push", TransportError.unreachable("down"))
        r.tokens.onChange?("7c1d2e3f") // iOS's answer
        await r.settle()
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.refreshDevice()
        XCTAssertEqual(r.tokens.renewals, 3)
    }

    /// iOS's answer met a server error, too many requests or a paused phone: it didn't
    /// reach the server, so the token is asked for again. A refusal of the request itself
    /// isn't asked again.
    func testAnAlertTokenIsAskedForAgainAfterAServerError() async {
        let cases: [(status: Int, code: String, renewals: Int)] = [
            (500, "internal", 2), (503, "unavailable", 2), (429, "rate_limited", 2), (403, "device_disabled", 2),
            (400, "invalid_request", 1),
        ]
        for c in cases {
            let r = ModelRig(enrolled: true)
            r.tokens.alert = .token(Self.alertToken)
            r.transport.answer("GET /v1/devices/self", body: device(alert: false))
            await r.model.refreshDevice()
            XCTAssertEqual(r.tokens.renewals, 1)
            r.transport.answer("PUT /v1/devices/self/push", status: c.status, body: error(c.code))
            r.tokens.onChange?("7c1d2e3f") // iOS's answer
            await r.settle()
            XCTAssertEqual(r.paths().last, "PUT /v1/devices/self/push")
            r.transport.answer("GET /v1/devices/self", body: device(alert: false))
            await r.model.refreshDevice()
            XCTAssertEqual(r.tokens.renewals, c.renewals, "\(c.status) \(c.code)")
            XCTAssertTrue(r.model.enrolled)
        }
    }

    /// A paused phone isn't asked for its alert token (its answer couldn't be registered),
    /// so pausing and enabling it again doesn't spend the one renewal.
    func testAPausedPhoneDoesntAskForTheAlertToken() {
        let r = ModelRig(enrolled: true)
        r.tokens.alert = .token(Self.alertToken)
        r.model.deviceChanged(view(device(alert: false, enabled: false)))
        XCTAssertTrue(r.model.line.disabled)
        XCTAssertEqual(r.tokens.renewals, 0)
        r.model.deviceChanged(view(device(alert: false)))
        XCTAssertEqual(r.tokens.renewals, 1, "asked once enabled again")
    }

    /// The VoIP token and the alert token each start a registration, and two in flight
    /// could arrive the other way round: one at a time, and the changes meanwhile send one
    /// more after it, with the latest tokens.
    func testRegistrationsGoOneAtATimeWithTheLatestTokens() async throws {
        let r = ModelRig(enrolled: true)
        r.tokens.alert = .pending(last: nil)
        let gate = Gate()
        r.transport.hold("PUT /v1/devices/self/push", until: gate)
        r.transport.answer("PUT /v1/devices/self/push", body: device(alert: false))
        r.transport.answer("PUT /v1/devices/self/push", body: device(alert: true))
        r.tokens.onChange?("7c1d2e3f")
        for _ in 0..<100 { await Task.yield() }
        XCTAssertEqual(r.transport.requests.count, 1)
        r.tokens.alert = .token(Self.alertToken)
        r.tokens.onChange?("7c1d2e3f")
        r.tokens.onChange?("7c1d2e3f")
        for _ in 0..<100 { await Task.yield() }
        XCTAssertEqual(r.transport.requests.count, 1, "one registration at a time")
        gate.release()
        await r.settle()
        XCTAssertEqual(r.paths(), ["PUT /v1/devices/self/push", "PUT /v1/devices/self/push"], "the changes meanwhile send one more")
        guard r.transport.requests.count == 2 else { return }
        XCTAssertNil(try r.body(0)["alert_token"])
        XCTAssertEqual(try r.body(1)["alert_token"] as? String, Self.alertToken)
        XCTAssertEqual(r.model.line.device?.push.alertRegistered, true, "the last answer")
    }

    /// A registration still on its way when the phone signs out belongs to the device that
    /// sent it: its answer (or its failure) doesn't write the line state back.
    func testARegistrationAnsweredAfterSignOutIsIgnored() async {
        for fails in [false, true] {
            let r = ModelRig(enrolled: true)
            let gate = Gate()
            r.transport.hold("PUT /v1/devices/self/push", until: gate)
            if fails {
                r.transport.fail("PUT /v1/devices/self/push", TransportError.unreachable("down"))
            } else {
                r.transport.answer("PUT /v1/devices/self/push", body: device(alert: true))
            }
            r.tokens.onChange?("7c1d2e3f")
            r.tokens.onChange?("7c1d2e3f") // a change meanwhile: would send once more
            for _ in 0..<100 { await Task.yield() }
            r.model.signOutHere()
            gate.release()
            await r.settle()
            XCTAssertEqual(r.model.line, LineState(), "fails: \(fails)")
            XCTAssertEqual(r.paths(), ["PUT /v1/devices/self/push"], "fails: \(fails)")
        }
    }

    /// A late 401 for the signed-out device doesn't sign out the phone enrolled since, and
    /// the registration that was to follow isn't sent for the new device.
    func testALate401DoesntSignOutTheNextEnrollment() async throws {
        let r = ModelRig(enrolled: true)
        let gate = Gate()
        r.transport.hold("PUT /v1/devices/self/push", until: gate)
        r.transport.answer("PUT /v1/devices/self/push", status: 401, body: error("unauthorized"))
        r.tokens.onChange?("7c1d2e3f")
        r.tokens.onChange?("7c1d2e3f")
        for _ in 0..<100 { await Task.yield() }
        r.model.signOutHere()

        let newId = "4d5e6f70-8192-4a3b-8c4d-5e6f708192a3"
        let enrolled = String(decoding: try Repo.fixture("enroll_response.json"), as: UTF8.self)
            .replacingOccurrences(of: ModelRig.credentials.deviceId, with: newId)
        r.transport.answer("POST /v1/enroll", status: 201, body: enrolled)
        r.emptyHistory()
        let failed = await r.model.enroll(EnrollTarget(apiBase: ModelRig.credentials.apiBase, code: "7KQ4MZ2X9TPH", pin: ModelRig.credentials.pin))
        XCTAssertNil(failed)
        gate.release()
        await r.settle()
        XCTAssertTrue(r.model.enrolled)
        XCTAssertFalse(r.model.signedOutByServer)
        XCTAssertEqual(r.model.credentials?.deviceId, newId)
        XCTAssertEqual(try r.store.load()?.deviceId, newId)
        XCTAssertEqual(r.paths().filter { $0 == "PUT /v1/devices/self/push" }.count, 1)
    }

    /// The same for the push-key request and the device read of a refresh: their late 401
    /// belongs to the signed-out device, not to the phone enrolled since.
    func testALate401ForThePushKeyDoesntSignOutTheNextEnrollment() async throws {
        for held in ["POST /v1/devices/self/rotate", "GET /v1/devices/self"] {
            let r = ModelRig(enrolled: true, pushKey: false)
            let gate = Gate()
            if held.hasSuffix("/rotate") {
                r.transport.answer("GET /v1/devices/self", body: device(alert: false))
            }
            r.transport.hold(held, until: gate)
            r.transport.answer(held, status: 401, body: error("unauthorized"))
            let refresh = Task { await r.model.refreshDevice() }
            for _ in 0..<100 { await Task.yield() }
            XCTAssertEqual(r.paths().last, held)
            r.model.signOutHere()

            let newId = "4d5e6f70-8192-4a3b-8c4d-5e6f708192a3"
            let enrolled = String(decoding: try Repo.fixture("enroll_response.json"), as: UTF8.self)
                .replacingOccurrences(of: ModelRig.credentials.deviceId, with: newId)
            r.transport.answer("POST /v1/enroll", status: 201, body: enrolled)
            r.emptyHistory()
            let failed = await r.model.enroll(EnrollTarget(apiBase: ModelRig.credentials.apiBase, code: "7KQ4MZ2X9TPH", pin: ModelRig.credentials.pin))
            XCTAssertNil(failed, held)
            gate.release()
            await refresh.value
            await r.settle()
            XCTAssertTrue(r.model.enrolled, held)
            XCTAssertFalse(r.model.signedOutByServer, held)
            XCTAssertEqual(r.model.credentials?.deviceId, newId, held)
            XCTAssertEqual(try r.store.load()?.deviceId, newId, held)
        }
    }

    // MARK: Alert pushes

    /// Messages with one text from +31612345678 (message 1).
    func loadMessages(_ r: ModelRig) async {
        r.transport.answer("GET /v1/sms/messages", body: Self.messages)
        await r.model.sms.reload()
    }

    static let messageId = "00000000-0000-4000-8000-000000000001"
    static let text = SMSMessage(
        messageId: messageId, direction: "inbound", status: "received", peer: "+31612345678", body: "Hi", sentBy: nil,
        createdAt: "2026-12-10T20:00:00Z", updatedAt: "2026-12-10T20:00:00Z"
    )
    static var messages: String {
        let page = SMSMessagesResponse(status: "ready", limits: SMSLimits(maxChars: 70), messages: [text], nextBefore: nil)
        return String(decoding: try! LinkJSON.encode(page), as: UTF8.self)
    }
    /// `GET /v1/sms/messages/{id}` for message 1.
    static var message: String { String(decoding: try! LinkJSON.encode(SMSMessageResponse(message: text)), as: UTF8.self) }

    func testATextForTheOpenConversationShowsNoBanner() async {
        let r = ModelRig(enrolled: true)
        await loadMessages(r)
        r.model.sms.openPeer = "+31612345678"
        let shown = await r.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(shown, .hide)
        r.model.sms.openPeer = "+31201234567"
        let other = await r.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(other, .show)
    }

    func testATextLoadsMessagesAndShowsItsBanner() async {
        let r = ModelRig(enrolled: true)
        // Nothing open: shown at once; Messages loads the new text meanwhile.
        r.transport.answer("GET /v1/sms/messages", body: Self.messages)
        let shown = await r.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.model.sms.peer(ofMessage: Self.messageId), "+31612345678")

        // A conversation open, the text not loaded yet: that message is fetched to see
        // whose it is; Messages loads in the background.
        let open = ModelRig(enrolled: true)
        open.model.sms.openPeer = "+31612345678"
        open.transport.answer("GET /v1/sms/messages/\(Self.messageId)", body: Self.message)
        open.transport.answer("GET /v1/sms/messages", body: Self.messages)
        let hidden = await open.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(hidden, .hide)
        XCTAssertEqual(open.model.sms.peer(ofMessage: Self.messageId), "+31612345678", "kept")
        await open.settle()
        XCTAssertEqual(Set(open.paths()), ["GET /v1/sms/messages/\(Self.messageId)", "GET /v1/sms/messages"])
    }

    /// iOS waits for the answer before it shows anything: a slow server gets about 2 s, then
    /// the banner shows (a page of the list can take 15 s).
    func testTheBannerDoesntWaitForASlowServer() async {
        let r = ModelRig(enrolled: true)
        r.model.bannerWait = 0.2
        r.model.sms.openPeer = "+31612345678"
        let gate = Gate()
        r.transport.hold("GET /v1/sms/messages/\(Self.messageId)", until: gate)
        r.transport.answer("GET /v1/sms/messages/\(Self.messageId)", body: Self.message)
        let started = Date()
        let shown = await r.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(shown, .show)
        XCTAssertLessThan(Date().timeIntervalSince(started), 5)
        // The message still arrives and is kept.
        gate.release()
        await r.settle()
        XCTAssertEqual(r.model.sms.peer(ofMessage: Self.messageId), "+31612345678")

        // Not found, or out of reach: the banner, at once.
        let gone = ModelRig(enrolled: true)
        gone.model.sms.openPeer = "+31612345678"
        gone.transport.answer("GET /v1/sms/messages/\(Self.messageId)", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        let goneShown = await gone.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(goneShown, .show)
    }

    /// The conversation open when the message's answer comes decides, not the one open when
    /// the push arrived.
    func testTheBannerFollowsTheConversationOpenAfterTheWait() async {
        let r = ModelRig(enrolled: true)
        r.model.sms.openPeer = "+31612345678"
        let gate = Gate()
        r.transport.hold("GET /v1/sms/messages/\(Self.messageId)", until: gate)
        r.transport.answer("GET /v1/sms/messages/\(Self.messageId)", body: Self.message)
        r.transport.answer("GET /v1/sms/messages", body: Self.messages)
        let arrived = Task { await r.model.alertArrived(.sms(messageId: Self.messageId)) }
        for _ in 0..<100 { await Task.yield() }
        r.model.sms.openPeer = nil // back to the list meanwhile
        gate.release()
        let shown = await arrived.value
        XCTAssertEqual(shown, .show)
        await r.settle()
    }

    func testALineAlertThatWentAwayIsQuiet() {
        XCTAssertTrue(AlertPush.line(issue: "trunk_unregistered", status: "restored").quiet)
        XCTAssertFalse(AlertPush.line(issue: "trunk_unregistered", status: "down").quiet)
        XCTAssertFalse(AlertPush.sms(messageId: Self.messageId).quiet)
    }

    func testTappingATextOpensItsConversation() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: Self.messages)
        await r.model.alertOpened(.sms(messageId: Self.messageId))
        XCTAssertEqual(r.model.route, .messages(peer: "+31612345678"))
        r.model.routeHandled()
        XCTAssertNil(r.model.route)

        // Known already: straight to the conversation.
        r.transport.answer("GET /v1/sms/messages", body: Self.messages)
        await r.model.alertOpened(.sms(messageId: Self.messageId))
        XCTAssertEqual(r.model.route, .messages(peer: "+31612345678"))

        // A message the server no longer has: Messages.
        let gone = ModelRig(enrolled: true)
        gone.transport.answer("GET /v1/sms/messages", body: Self.messages)
        await gone.model.alertOpened(.sms(messageId: "00000000-0000-4000-8000-000000000009"))
        XCTAssertEqual(gone.model.route, .messages(peer: nil))
    }

    /// A text already loaded routes once: after the reload the person may have left its
    /// conversation, and isn't sent back.
    func testATappedKnownTextRoutesOnce() async {
        let r = ModelRig(enrolled: true)
        await loadMessages(r)
        let gate = Gate()
        r.transport.hold("GET /v1/sms/messages", until: gate)
        r.transport.answer("GET /v1/sms/messages", body: Self.messages)
        let opened = Task { await r.model.alertOpened(.sms(messageId: Self.messageId)) }
        for _ in 0..<100 { await Task.yield() }
        XCTAssertEqual(r.model.route, .messages(peer: "+31612345678"))
        r.model.routeHandled()
        gate.release()
        await opened.value
        XCTAssertNil(r.model.route)
    }

    func testALineAlertOpensSettingsAndChecksTheLine() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        await r.model.alertOpened(.line(issue: "trunk_unregistered", status: "down"))
        XCTAssertEqual(r.model.route, .settings)
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self"])

        r.transport.answer("GET /v1/devices/self", body: device(alert: false))
        let shown = await r.model.alertArrived(.line(issue: "trunk_unregistered", status: "restored"))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/devices/self", "GET /v1/devices/self"])
    }

    func testAGatewayNoticeShowsAndJustOpensLink() async {
        let r = ModelRig(enrolled: true)
        await r.model.alertOpened(.gateway(change: .paired))
        XCTAssertNil(r.model.route)
        let shown = await r.model.alertArrived(.gateway(change: .callsOn))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertTrue(r.transport.requests.isEmpty)
    }

    func testAlertsForASignedOutPhoneGoNowhere() async {
        let r = ModelRig()
        await r.model.alertOpened(.sms(messageId: Self.messageId))
        XCTAssertNil(r.model.route)
        let shown = await r.model.alertArrived(.sms(messageId: Self.messageId))
        XCTAssertEqual(shown, .show)
        XCTAssertTrue(r.transport.requests.isEmpty)
    }

    // MARK: Contacts

    func testNamesComeFromTheIndexOnceBuilt() async {
        let r = ModelRig(enrolled: true)
        r.contacts.book = [ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("06 12345678", label: "Mobile")])]
        // Before the index exists (a push that launched Link): nothing at once, then one
        // lookup off the main thread.
        XCTAssertNil(r.model.contact(for: "+31612345678"))
        let looked = await r.model.lookUpContact("+31612345678")
        XCTAssertEqual(looked?.name, "Sanne Visser")
        XCTAssertEqual(r.contacts.lookups, ["+31612345678"])
        r.contacts.build()
        XCTAssertEqual(r.model.contactNames.match("0612345678")?.name, "Sanne Visser")
        XCTAssertEqual(r.model.contact(for: "+31612345678")?.label, "Mobile")
        XCTAssertNil(r.model.contact(for: "+31201234567"))
        let again = await r.model.lookUpContact("+31201234567")
        XCTAssertNil(again)
        XCTAssertEqual(r.contacts.lookups.count, 1, "the index answers once it is built")
    }

    /// A cold VoIP push: the call is reported with the number before the address book is
    /// asked; the name follows as an update.
    func testAColdPushReportsTheNumberFirstThenTheName() async {
        let r = ModelRig(enrolled: true)
        r.contacts.book = [ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("06 12345678", label: "Mobile")])]
        r.model.engine.callerCipher = CallerSealTests.FakeCipher(CallerSealTests.padded("+31612345678"))
        r.model.engine.receivePush(.ok(VoIPPush(
            callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: r.clock.now, caller: CallerInPushTests.sealed
        ))) {}
        XCTAssertEqual(r.system.reported.first?.caller, "06 1234 5678")
        XCTAssertEqual(r.system.reported.first?.handle, "+31612345678")
        XCTAssertTrue(r.contacts.lookups.isEmpty, "no address book before the report")
        await r.settle()
        XCTAssertEqual(r.contacts.lookups, ["+31612345678"])
        XCTAssertEqual(r.system.updates.last?.caller, "Sanne Visser")
        XCTAssertEqual(r.system.updates.last?.handle, "+31612345678")
        XCTAssertEqual(r.model.engine.call?.callerTitle, "Sanne Visser")
        XCTAssertEqual(r.system.unreportedUpdates, 0)
    }

    func testTheIndexIsBuiltOnForegroundAndDroppedAtSignOut() {
        let r = ModelRig(enrolled: true)
        r.model.foreground(true)
        XCTAssertEqual(r.contacts.refreshes, 1)
        r.model.foreground(false)
        XCTAssertEqual(r.contacts.refreshes, 1, "never built in the background")
        r.model.contactsChanged()
        XCTAssertEqual(r.contacts.refreshes, 2)
        r.contacts.book = [ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("0612345678")])]
        r.contacts.build()
        XCTAssertFalse(r.model.contactNames.isEmpty)
        r.model.signOutHere()
        XCTAssertEqual(r.contacts.clears, 1)
        XCTAssertTrue(r.model.contactNames.isEmpty)

        // Not enrolled: no index, even if the address book reports one.
        let out = ModelRig()
        out.model.foreground(true)
        out.model.contactsChanged()
        XCTAssertEqual(out.contacts.refreshes, 0)
        out.contacts.book = r.contacts.book
        out.contacts.build()
        XCTAssertTrue(out.model.contactNames.isEmpty)
    }

    func testAContactCallsWithItsName() async {
        let r = ModelRig(enrolled: true)
        r.contacts.book = [ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("020 123 4567", label: "Work")])]
        r.contacts.build()
        r.model.call("020 123 4567")
        XCTAssertEqual(r.model.engine.call?.callerTitle, "Sanne Visser")
        XCTAssertEqual(r.model.engine.call?.numberLine, "020 123 4567 · Work")
    }

    /// Avatars get a contact's photo through the model: only for a contact in the index,
    /// only while enrolled.
    func testContactPhotosComeFromTheAddressBook() async {
        let r = ModelRig(enrolled: true)
        r.contacts.book = [ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("0612345678")])]
        r.contacts.photos = ["1": Data([0xFF, 0xD8]), "2": Data([0x89])]
        var photo = await r.model.contactPhoto("1")
        XCTAssertNil(photo, "not in the index yet")
        r.contacts.build()
        photo = await r.model.contactPhoto("1")
        XCTAssertEqual(photo, Data([0xFF, 0xD8]))
        photo = await r.model.contactPhoto("2")
        XCTAssertNil(photo, "not a contact Link lists")
        r.model.signOutHere()
        photo = await r.model.contactPhoto("1")
        XCTAssertNil(photo)
    }

    /// A contact the address book has no photo for isn't asked for one.
    func testContactWithoutAPhotoIsNotAskedFor() async {
        let r = ModelRig(enrolled: true)
        r.contacts.book = [
            ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("0612345678")], hasPhoto: false),
            ContactCard(id: "2", name: "Jan Bakker", phones: [ContactPhone("0687654321")]),
        ]
        r.contacts.photos = ["1": Data([0xFF, 0xD8]), "2": Data([0x89])]
        r.contacts.build()
        var photo = await r.model.contactPhoto("1")
        XCTAssertNil(photo)
        photo = await r.model.contactPhoto("2")
        XCTAssertEqual(photo, Data([0x89]))
        XCTAssertEqual(r.contacts.thumbnails, ["2"])
    }
}
