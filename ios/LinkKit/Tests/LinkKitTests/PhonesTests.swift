import Foundation
import XCTest
@testable import LinkKit

/// Settings › Phones (contract 4.13): the fixtures, the words, and the model behind the check.
final class PhonesRulesTests: XCTestCase {
    func testTheFixtures() throws {
        let list = try LinkJSON.decode(DevicesResponse.self, from: try Repo.fixture("devices_response.json"))
        XCTAssertEqual(list.devices.map(\.name), ["iPhone Duo", "Galaxy Z Fold8", "Old Pixel"])
        XCTAssertEqual(list.devices.filter(\.thisDevice).map(\.deviceId), ["3f6c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f"])
        let old = list.devices[2]
        XCTAssertFalse(old.enabled)
        XCTAssertFalse(old.pushReady)
        XCTAssertNil(old.lastSeenAt)
        XCTAssertEqual(old.createdAt, "2027-02-01T12:00:00Z")
        let updated = try LinkJSON.decode(PhoneView.self, from: try Repo.fixture("device_update_response.json"))
        XCTAssertEqual(updated.deviceId, old.deviceId)
        XCTAssertEqual(updated.lastSeenAt, "2033-05-17T08:12:44Z")

        let code = try LinkJSON.decode(EnrollmentCodeResponse.self, from: try Repo.fixture("enrollment_code_response.json"))
        XCTAssertEqual(code.code, "H3RW-8KXQ-PM4T")
        XCTAssertEqual(code.expiresAt, "2033-05-18T03:43:16Z")
        // The QR the new phone scans is the link its own scanner reads.
        guard case .ok(let target) = EnrollLink.parse(code.enrollUri) else { return XCTFail("the code's link doesn't parse") }
        XCTAssertEqual(target.code, "H3RW8KXQPM4T")
        XCTAssertEqual(PhonesRules.server(code.enrollUri), "10.42.0.66")
        XCTAssertNil(PhonesRules.server("https://example.com"))

        let selfError = APIError.from(status: 409, headers: [:], body: try Repo.fixture("error_device_self.json"))
        XCTAssertEqual(PhonesRules.message(selfError), PhonesRules.thisPhone)
        let home = APIError.from(status: 403, headers: [:], body: try Repo.fixture("error_home_lan_only.json"))
        XCTAssertEqual(PhonesRules.message(home), "Only on home Wi-Fi, without Tailscale. Turn Tailscale off, then try again.")
    }

    func testTheRefusalsInWords() {
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 409, code: "device_limit_reached")), PhonesRules.tooMany)
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 404, code: "not_found")), PhonesRules.gone)
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 403, code: "device_disabled")), PhonesRules.paused)
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 422, code: "invalid_field", field: "name")), PhonesRules.badName)
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 422, code: "invalid_field", field: "enabled")), PhonesRules.changeRefused)
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 9)), "Too many changes in a short time. Try again in 9 s.")
        XCTAssertEqual(PhonesRules.message(APIError(httpStatus: 500, code: "internal")), PhonesRules.serverProblem)
        // Past 5 codes an hour Link asks for a wait of up to an hour: said in minutes, about codes.
        let codes = APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 3300)
        XCTAssertEqual(PhonesRules.codeMessage(codes), "You've made 5 codes this hour. Try again in 55 minutes.")
        XCTAssertEqual(PhonesRules.codeMessage(APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 3301)), "You've made 5 codes this hour. Try again in 56 minutes.")
        XCTAssertEqual(PhonesRules.codeMessage(APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 60)), "You've made 5 codes this hour. Try again in 1 minute.")
        XCTAssertEqual(PhonesRules.codeMessage(APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 9)), "Too many changes in a short time. Try again in 9 s.")
        XCTAssertEqual(PhonesRules.codeMessage(APIError(httpStatus: 403, code: "home_lan_only")), PhonesRules.homeOnly)
        XCTAssertEqual(PhonesRules.message(codes), "Too many changes. Try again in 55 minutes.")
        XCTAssertEqual(PhonesRules.message(OwnerCheck.noScreenLock), "Set a screen lock to manage phones")
        XCTAssertEqual(PhonesRules.message(OwnerCheck.failed), PhonesRules.checkFailed)
        XCTAssertNil(PhonesRules.message(OwnerCheck.cancelled))
        XCTAssertNil(PhonesRules.message(OwnerCheck.passed))
    }

    /// 1 to 64 characters without control characters, trimmed (contract `validText`).
    func testNames() {
        XCTAssertEqual(PhonesRules.name("  Work iPhone "), "Work iPhone")
        XCTAssertEqual(PhonesRules.name(String(repeating: "é", count: 64))?.count, 64)
        XCTAssertNil(PhonesRules.name(String(repeating: "a", count: 65)))
        XCTAssertNil(PhonesRules.name("   "))
        XCTAssertNil(PhonesRules.name("Work\u{7}Phone"))
        XCTAssertNil(PhonesRules.name("Work\nPhone"))
    }

    func testRowWords() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "Europe/Amsterdam"))
        let now = date("2033-05-18T03:33:20Z")
        let list = try LinkJSON.decode(DevicesResponse.self, from: try Repo.fixture("devices_response.json")).devices
        XCTAssertEqual(PhonesRules.line(list[0], now: now, timeZone: zone), "iPhone · 0.1.0 (1) · Seen 04:58")
        XCTAssertEqual(PhonesRules.line(list[1], now: now, timeZone: zone), "Android · 0.13.0 (13) · This phone")
        XCTAssertEqual(PhonesRules.line(list[2], now: now, timeZone: zone), "Android · 0.9.0 (9) · Disabled")
        XCTAssertEqual(PhonesRules.lastSeen("2033-05-18T03:33:00Z", now: now, timeZone: zone), "Seen just now")
        XCTAssertEqual(PhonesRules.lastSeen("2033-05-17T08:12:44Z", now: now, timeZone: zone), "Seen yesterday 10:12")
        XCTAssertEqual(PhonesRules.lastSeen("2033-05-01T08:12:44Z", now: now, timeZone: zone), "Seen 1 May")
        XCTAssertEqual(PhonesRules.lastSeen("2032-05-01T08:12:44Z", now: now, timeZone: zone), "Seen 1 May 2032")
        XCTAssertEqual(PhonesRules.lastSeen(nil, now: now, timeZone: zone), "Not seen yet")
        // The code counts down on this phone's clock, then says it has run out.
        let expires = date("2033-05-18T03:43:16Z")
        XCTAssertEqual(PhonesRules.expiry(expires, now: expires.addingTimeInterval(-600), timeZone: zone), "Works once, until 05:43 · 10 min left")
        XCTAssertEqual(PhonesRules.expiry(expires, now: expires.addingTimeInterval(-60), timeZone: zone), "Works once, until 05:43 · 1 min left")
        XCTAssertEqual(PhonesRules.expiry(expires, now: expires.addingTimeInterval(-59), timeZone: zone), "Works once, until 05:43 · less than a minute left")
        XCTAssertEqual(PhonesRules.expiry(expires, now: expires.addingTimeInterval(-0.4), timeZone: zone), "Works once, until 05:43 · less than a minute left", "live until the last moment")
        XCTAssertEqual(PhonesRules.expiry(expires, now: expires, timeZone: zone), "This code has run out")
        XCTAssertEqual(PhonesRules.expiry(expires, now: expires.addingTimeInterval(5), timeZone: zone), PhonesRules.codeRanOut)
        // Link's clock 2 minutes ahead of this phone's: the code runs out 10 minutes after the answer here.
        let answered = date("2033-05-18T03:31:16Z")
        XCTAssertEqual(PhonesRules.codeExpiresAt("2033-05-18T03:43:16Z", answeredAt: answered, serverDate: date("2033-05-18T03:33:16Z")), date("2033-05-18T03:41:16Z"))
        XCTAssertEqual(PhonesRules.codeExpiresAt("2033-05-18T03:43:16Z", answeredAt: answered, serverDate: nil), expires)
        XCTAssertEqual(PhonesRules.codeExpiresAt("not a time", answeredAt: answered, serverDate: nil), date("2033-05-18T03:41:16Z"))
    }
}

@MainActor
final class PhonesModelTests: XCTestCase {
    private static let other = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
    private static let me = "3f6c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f"
    private static let old = "c4d5e6f7-0a1b-4c2d-8e3f-405162738495"

    /// A rig whose check answers `check`, opened (the check passed, the fixture's list read).
    private func opened(_ check: OwnerCheck = .passed) async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.model.phones.ownerCheck = { _ in check }
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        await r.model.phones.unlock()
        return r
    }

    private func phone(_ r: ModelRig, _ id: String) -> PhoneView? { r.model.phones.phones?.first { $0.deviceId == id } }

    private func sent(_ r: ModelRig, _ i: Int) -> String {
        String(decoding: r.transport.requests[i].body ?? Data(), as: UTF8.self)
    }

    func testShutUntilTheCheckPasses() async {
        let r = ModelRig(enrolled: true)
        // Not set by the app: fails closed.
        await r.model.phones.unlock()
        XCTAssertFalse(r.model.phones.unlocked)
        XCTAssertEqual(r.model.phones.lockMessage, "Set a screen lock to manage phones")
        XCTAssertNil(r.model.phones.phones)
        XCTAssertEqual(r.paths(), [], "nothing read before the check")

        var reasons: [String] = []
        r.model.phones.ownerCheck = { reasons.append($0); return .cancelled }
        await r.model.phones.unlock()
        XCTAssertFalse(r.model.phones.unlocked)
        XCTAssertNil(r.model.phones.lockMessage, "a cancel says nothing")
        XCTAssertEqual(reasons, [PhonesRules.checkReason])

        r.model.phones.ownerCheck = { _ in .failed }
        await r.model.phones.unlock()
        XCTAssertEqual(r.model.phones.lockMessage, PhonesRules.checkFailed)
        XCTAssertEqual(r.paths(), [])

        r.model.phones.ownerCheck = { _ in .passed }
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        await r.model.phones.unlock()
        XCTAssertTrue(r.model.phones.unlocked)
        XCTAssertNil(r.model.phones.lockMessage)
        XCTAssertEqual(r.model.phones.phones?.count, 3)
        XCTAssertEqual(r.paths(), ["GET /v1/devices", "GET /v1/pairing"])
    }

    /// The background ends access: the list and the code go, and the check comes again. A check
    /// that passes after the app went away doesn't open Phones.
    func testTheBackgroundEndsAccess() async {
        let r = await opened()
        r.transport.answer("POST /v1/enrollment-codes", status: 201, fixture: "enrollment_code_response.json")
        r.model.phones.makeCode(name: "Work iPhone")
        await r.settle()
        XCTAssertNotNil(r.model.phones.code)
        r.model.foreground(false)
        XCTAssertFalse(r.model.phones.unlocked)
        XCTAssertNil(r.model.phones.phones)
        XCTAssertNil(r.model.phones.code, "the code is forgotten")
        XCTAssertTrue(r.logs.all.contains("enrollment code made"))
        XCTAssertFalse(r.logs.all.joined().contains("H3RW"), "never the code in the log")

        let gate = Gate()
        r.model.phones.ownerCheck = { _ in await gate.wait(); return .passed }
        let check = Task { await r.model.phones.unlock() }
        for _ in 0..<50 { await Task.yield() }
        XCTAssertTrue(r.model.phones.checking)
        r.model.phones.lock()
        gate.release()
        await check.value
        XCTAssertFalse(r.model.phones.unlocked, "passed too late")
        XCTAssertFalse(r.model.phones.checking)
    }

    func testRenameDisableEnable() async throws {
        let r = await opened()
        let gate = Gate()
        r.transport.hold("PATCH /v1/devices", until: gate)
        var disabled = try XCTUnwrap(phone(r, Self.other))
        disabled.enabled = false
        disabled.pushReady = false
        r.transport.answer("PATCH /v1/devices/\(Self.other)", body: String(decoding: try LinkJSON.encode(disabled), as: UTF8.self))
        XCTAssertNil(r.model.phones.setEnabled(Self.other, false))
        XCTAssertEqual(r.model.phones.busy, Self.other)
        XCTAssertNil(r.model.phones.rename(Self.old, to: "x"), "one change at a time")
        gate.release()
        await r.settle()
        XCTAssertNil(r.model.phones.busy)
        XCTAssertEqual(r.paths(), ["GET /v1/devices", "GET /v1/pairing", "PATCH /v1/devices/\(Self.other)"])
        XCTAssertEqual(sent(r, 2), #"{"enabled":false}"#)
        XCTAssertEqual(phone(r, Self.other)?.enabled, false)

        r.transport.answer("PATCH /v1/devices/\(Self.old)", fixture: "device_update_response.json")
        XCTAssertNil(r.model.phones.rename(Self.old, to: "  Kitchen Pixel "))
        await r.settle()
        XCTAssertEqual(sent(r, 3), #"{"name":"Kitchen Pixel"}"#)
        XCTAssertEqual(phone(r, Self.old), try LinkJSON.decode(PhoneView.self, from: try Repo.fixture("device_update_response.json")), "Link's answer")

        // Unchanged, or a name Link would refuse: nothing sent.
        XCTAssertNil(r.model.phones.setEnabled(Self.old, false))
        XCTAssertNil(r.model.phones.rename(Self.old, to: "Old Pixel"))
        XCTAssertEqual(r.model.phones.rename(Self.old, to: " "), PhonesRules.badName)
        XCTAssertEqual(r.model.phones.error, PhonesRules.badName)
        await r.settle()
        XCTAssertEqual(r.paths().count, 4)
        XCTAssertTrue(r.logs.all.contains("phone changed (rename) device=\(Self.old)"))
        XCTAssertFalse(r.logs.all.joined().contains("Kitchen"), "never a name in the log")
    }

    /// The phone asking can't be disabled or removed here; renaming it is fine.
    func testNotThisPhone() async throws {
        let r = await opened()
        XCTAssertEqual(r.model.phones.setEnabled(Self.me, false), PhonesRules.thisPhone)
        XCTAssertEqual(r.model.phones.remove(Self.me), PhonesRules.thisPhone)
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/devices", "GET /v1/pairing"])
        // Link says the same (this phone's list was out of date).
        r.transport.answer("POST /v1/devices/\(Self.other)/revoke", status: 409, fixture: "error_device_self.json")
        r.model.phones.remove(Self.other)
        await r.settle()
        XCTAssertEqual(r.model.phones.error, PhonesRules.thisPhone)
        XCTAssertNotNil(phone(r, Self.other), "still listed")
        XCTAssertTrue(r.logs.all.contains("phone change refused (remove) status=409 code=device_self"))
    }

    func testRemove() async {
        let r = await opened()
        r.transport.answer("POST /v1/devices/\(Self.old)/revoke", status: 204)
        r.model.phones.remove(Self.old)
        await r.settle()
        XCTAssertNil(phone(r, Self.old))
        XCTAssertEqual(r.model.phones.phones?.count, 2)
        XCTAssertNil(r.model.phones.error)
        XCTAssertEqual(r.paths(), ["GET /v1/devices", "GET /v1/pairing", "POST /v1/devices/\(Self.old)/revoke"])

        // Gone already (another phone removed it): said, and the list read again.
        r.transport.answer("POST /v1/devices/\(Self.other)/revoke", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        r.transport.answer("GET /v1/devices", body: #"{"devices":[]}"#)
        r.model.phones.remove(Self.other)
        await r.settle()
        XCTAssertEqual(r.model.phones.error, PhonesRules.gone)
        XCTAssertEqual(r.model.phones.phones, [])
    }

    /// A read on its way when a change lands may carry the list from before it: its answer is
    /// dropped and the list read again after it, so a removed phone doesn't come back. A read
    /// asked for while one is on its way waits for it, so answers can't land out of order.
    func testAChangeDuringAReadReadsAgainAfterIt() async throws {
        let r = await opened()
        let gate = Gate()
        r.transport.hold("GET /v1/devices", until: gate)
        // A notice starts a read; Link's answer is on its way with the list as it was.
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        r.model.phones.changed()
        for _ in 0..<50 { await Task.yield() }
        XCTAssertTrue(r.model.phones.loading)
        r.transport.answer("POST /v1/devices/\(Self.old)/revoke", status: 204)
        r.model.phones.remove(Self.old)
        for _ in 0..<50 { await Task.yield() }
        XCTAssertNil(r.model.phones.busy)
        XCTAssertNil(phone(r, Self.old))
        let after = try XCTUnwrap(r.model.phones.phones)
        r.transport.answer("GET /v1/devices", body: String(decoding: try LinkJSON.encode(DevicesResponse(devices: after)), as: UTF8.self))
        // The old answer lands after the change: dropped, and the list read again.
        gate.release()
        await r.settle()
        XCTAssertNil(phone(r, Self.old), "a removed phone doesn't come back")
        XCTAssertEqual(r.model.phones.phones?.count, 2)
        XCTAssertFalse(r.model.phones.loading)
        XCTAssertEqual(r.paths(), ["GET /v1/devices", "GET /v1/pairing", "GET /v1/devices", "POST /v1/devices/\(Self.old)/revoke", "GET /v1/devices", "GET /v1/pairing"])

        // Two notices close together: the second read waits for the first, then reads once more.
        let second = Gate()
        r.transport.hold("GET /v1/devices", until: second)
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        r.model.phones.changed()
        for _ in 0..<50 { await Task.yield() }
        r.transport.answer("GET /v1/devices", body: String(decoding: try LinkJSON.encode(DevicesResponse(devices: after)), as: UTF8.self))
        r.model.phones.changed()
        r.model.phones.changed()
        for _ in 0..<50 { await Task.yield() }
        XCTAssertEqual(r.paths().count, 7, "one read at a time")
        second.release()
        await r.settle()
        XCTAssertEqual(r.paths().count, 9, "then one more list and PIN status")
        XCTAssertEqual(r.model.phones.phones?.count, 2, "the newest answer stays")
        XCTAssertNil(r.model.phones.loadError)
    }

    /// The code: made with a name, shown until closed; away from home Link refuses it.
    func testMakingACode() async throws {
        let r = await opened()
        XCTAssertEqual(r.model.phones.makeCode(name: ""), PhonesRules.badName)
        r.transport.answer("POST /v1/enrollment-codes", status: 403, fixture: "error_home_lan_only.json")
        r.model.phones.makeCode(name: "Work iPhone")
        XCTAssertTrue(r.model.phones.makingCode)
        await r.settle()
        XCTAssertFalse(r.model.phones.makingCode)
        XCTAssertEqual(r.model.phones.codeError, PhonesRules.homeOnly)
        XCTAssertNil(r.model.phones.code)

        // Link's clock is the fixture's 03:33:16; this phone's is the rig's: the code runs out 10 minutes after it.
        r.transport.answer(
            "POST /v1/enrollment-codes", status: 201, fixture: "enrollment_code_response.json", headers: ["Date": "Wed, 18 May 2033 03:33:16 GMT"]
        )
        r.model.phones.makeCode(name: "Work iPhone")
        await r.settle()
        XCTAssertNil(r.model.phones.codeError)
        XCTAssertEqual(r.model.phones.code?.code, "H3RW-8KXQ-PM4T")
        XCTAssertEqual(r.model.phones.codeExpiresAt, r.clock.now.addingTimeInterval(600))
        let sent = try XCTUnwrap(r.transport.requests.last?.body)
        try assertSameJSON(sent, try Repo.fixture("enrollment_code_request.json"), "the contract's request")
        r.model.phones.closeCode()
        XCTAssertNil(r.model.phones.code)
        XCTAssertNil(r.model.phones.codeExpiresAt)

        r.transport.answer("POST /v1/enrollment-codes", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        r.model.phones.makeCode(name: "Work iPhone")
        await r.settle()
        XCTAssertEqual(r.model.phones.codeError, PhonesRules.newer)

        // A sixth code in an hour: Link says how long to wait.
        r.transport.answer(
            "POST /v1/enrollment-codes", status: 429,
            body: #"{"error":{"code":"rate_limited","message":"x","retry_after_s":3300}}"#, headers: ["Retry-After": "3300"]
        )
        r.model.phones.makeCode(name: "Work iPhone")
        await r.settle()
        XCTAssertEqual(r.model.phones.codeError, "You've made 5 codes this hour. Try again in 55 minutes.")
    }

    func testReadFailuresAndAnOlderLink() async {
        let r = ModelRig(enrolled: true)
        r.model.phones.ownerCheck = { _ in .passed }
        await r.model.phones.unlock()
        XCTAssertEqual(r.model.phones.loadError, PhonesRules.unreachable)
        r.transport.answer("GET /v1/devices", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await r.model.phones.reload()
        XCTAssertTrue(r.model.phones.notFound)
        XCTAssertNil(r.model.phones.loadError)
        r.transport.answer("GET /v1/devices", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        await r.model.phones.reload()
        XCTAssertEqual(r.model.phones.loadError, PhonesRules.paused)
        r.transport.answer("GET /v1/devices", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        await r.model.phones.reload()
        XCTAssertFalse(r.model.enrolled, "a 401 signs out")
        XCTAssertFalse(r.model.phones.unlocked)
        XCTAssertFalse(r.model.phones.notFound, "forgotten with the account")
    }

    /// A phones notice reads this phone's own state again (it may be the one disabled or
    /// removed) and the list while it's open; a tap opens Settings.
    func testPhoneNotices() async throws {
        let r = await opened()
        r.transport.answer("GET /v1/devices/self", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        let shown = await r.model.alertArrived(.server(change: .phoneDisabled))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.paths().sorted(), ["GET /v1/devices", "GET /v1/devices", "GET /v1/devices/self", "GET /v1/pairing", "GET /v1/pairing"])
        XCTAssertTrue(r.model.line.disabled, "this phone was the one disabled: paused")

        // Removed on another phone: the read of this phone signs it out.
        r.transport.answer("GET /v1/devices/self", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        await r.model.alertOpened(.server(change: .phoneRemoved))
        await r.settle()
        XCTAssertFalse(r.model.enrolled)
        XCTAssertTrue(r.model.signedOutByServer)

        // On another phone, a tap opens Settings; Phones is shut, so its list isn't read.
        let s = ModelRig(enrolled: true)
        s.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        await s.model.alertOpened(.server(change: .phoneAdded))
        await s.settle()
        XCTAssertEqual(s.model.route, .settings)
        XCTAssertFalse(s.paths().contains("GET /v1/devices"))
        XCTAssertFalse(s.paths().contains("GET /v1/settings"), "not a settings change")
    }
}
