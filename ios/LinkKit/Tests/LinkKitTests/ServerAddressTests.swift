import Foundation
import XCTest
@testable import LinkKit

/// Switching an enrolled phone between the same server's home network and Tailscale
/// addresses (Settings › Server address). Made-up addresses only.
@MainActor
final class ServerAddressRulesTests: XCTestCase {
    func testKind() {
        XCTAssertEqual(ServerAddress.kind(ofHost: "10.42.0.66"), .home)
        XCTAssertEqual(ServerAddress.kind(ofHost: "192.168.178.20"), .home)
        XCTAssertEqual(ServerAddress.kind(ofHost: "172.16.0.5"), .home)
        XCTAssertEqual(ServerAddress.kind(ofHost: "100.101.102.103"), .tailscale)
        XCTAssertEqual(ServerAddress.kind(ofHost: "100.64.0.1"), .tailscale)
        XCTAssertEqual(ServerAddress.kind(ofHost: "100.127.255.254"), .tailscale)
        XCTAssertEqual(ServerAddress.kind(ofHost: "100.63.255.255"), .home, "below 100.64.0.0/10")
        XCTAssertEqual(ServerAddress.kind(ofHost: "100.128.0.1"), .home, "above 100.64.0.0/10")
        XCTAssertEqual(ServerAddress.kind(ofHost: "link.tail1234.ts.net"), .tailscale)
        XCTAssertEqual(ServerAddress.kind(ofHost: "Link.Tail1234.TS.NET"), .tailscale)
        XCTAssertEqual(ServerAddress.kind(of: "https://100.101.102.103:8443/"), .tailscale)
        XCTAssertEqual(ServerAddress.kind(of: "https://10.42.0.66:8443/"), .home)
        XCTAssertEqual(ServerAddress.Kind.home.label, "Home network")
        XCTAssertEqual(ServerAddress.Kind.tailscale.label, "Tailscale")
    }

    func testDisplayShowsThePortOnlyWhenItIsntTheDefault() {
        XCTAssertEqual(ServerAddress.display("https://10.42.0.66:8443/"), "10.42.0.66")
        XCTAssertEqual(ServerAddress.display("https://10.42.0.66:9443/"), "10.42.0.66:9443")
        XCTAssertEqual(ServerAddress.display("https://link.tail1234.ts.net:8443/"), "link.tail1234.ts.net")
    }

    func testNormalizeKeepsTheCurrentPort() {
        let home = "https://10.42.0.66:8443/"
        let other = "https://10.42.0.66:9443/"
        XCTAssertEqual(ServerAddress.normalize("100.101.102.103", current: home), "https://100.101.102.103:8443/")
        XCTAssertEqual(ServerAddress.normalize("100.101.102.103", current: other), "https://100.101.102.103:9443/")
        XCTAssertEqual(ServerAddress.normalize("100.101.102.103:7443", current: other), "https://100.101.102.103:7443/", "a typed port wins")
        XCTAssertEqual(ServerAddress.normalize(" https://Link.Tail1234.ts.net ", current: other), "https://link.tail1234.ts.net:9443/")
        XCTAssertNil(ServerAddress.normalize("8.8.8.8", current: home), "never a public address")
        XCTAssertNil(ServerAddress.normalize("example.com", current: home))
        XCTAssertNil(ServerAddress.normalize("100.128.0.1", current: home))
        XCTAssertNil(ServerAddress.normalize("http://10.42.0.67", current: home))
        XCTAssertNil(ServerAddress.normalize("10.42.0.67/admin", current: home))
        XCTAssertNil(ServerAddress.normalize("", current: home))
    }

    /// Enrollment's rule is unchanged; the default port is only a parameter now.
    func testNormalizeApiTakesADefaultPort() {
        XCTAssertEqual(EnrollLink.normalizeApi("10.42.0.40"), "https://10.42.0.40:8443/")
        XCTAssertEqual(EnrollLink.normalizeApi("10.42.0.40", defaultPort: 9443), "https://10.42.0.40:9443/")
        XCTAssertEqual(EnrollLink.normalizeApi("10.42.0.40:8443", defaultPort: 9443), "https://10.42.0.40:8443/")
        XCTAssertNil(EnrollLink.normalizeApi("8.8.8.8", defaultPort: 9443))
    }

    /// "Use … again" fills in text that checks the previous address exactly, also when the two
    /// addresses' ports differ.
    func testInputForThePreviousAddress() {
        XCTAssertEqual(ServerAddress.input(for: "https://10.42.0.66:8443/", current: "https://100.101.102.103:8443/"), "10.42.0.66")
        XCTAssertEqual(ServerAddress.input(for: "https://10.42.0.66:8443/", current: "https://100.101.102.103:9443/"), "10.42.0.66:8443")
        XCTAssertEqual(ServerAddress.input(for: "https://10.42.0.66:9443/", current: "https://100.101.102.103:8443/"), "10.42.0.66:9443")
    }

    func testTexts() {
        XCTAssertEqual(AddressText.notPrivate, "Use the Link server's home network or Tailscale address.")
        XCTAssertEqual(AddressText.refused("forbidden"), "The Link server at that address refused the request (forbidden). Nothing was changed.")
        XCTAssertEqual(
            AddressText.confirm(pinPrefix: "q3Vx Tz8L Ka2M", display: "100.101.102.103", kindLabel: "Tailscale"),
            "It's your Link server: its key matches (q3Vx Tz8L Ka2M). Switch to 100.101.102.103 (Tailscale)? Calls, texts and updates then use this address."
        )
    }

    // MARK: Credentials as saved

    /// What the current app saves in the Keychain (JSONEncoder, no `previousApiBase`).
    static let savedBefore = #"""
    {"apiBase":"https:\/\/10.42.0.40:8443\/","pin":"\#(CertificateSamples.all[0].pin)","deviceId":"9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d","deviceName":"iPhone","enrolledAt":"2026-12-10T20:15:00Z","apiToken":"lnkd_test_token","sipUsername":"dev-9b1e","sipPassword":"pw-test","sipRealm":"link","sipPort":5060,"sipTransports":["tcp","udp"],"pushKey":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"}
    """#

    func testCredentialsSavedBeforeStillDecodeWithTheSameAddress() throws {
        let c = try JSONDecoder().decode(Credentials.self, from: Data(Self.savedBefore.utf8))
        XCTAssertEqual(c.apiBase, "https://10.42.0.40:8443/")
        XCTAssertNil(c.previousApiBase)
        XCTAssertEqual(c, ModelRig.credentials)
        // Without a push key too (enrolled before push keys).
        let older = Self.savedBefore.replacingOccurrences(of: #","pushKey":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8""#, with: "")
        let o = try JSONDecoder().decode(Credentials.self, from: Data(older.utf8))
        XCTAssertEqual(o.apiBase, "https://10.42.0.40:8443/")
        XCTAssertNil(o.pushKey)
        XCTAssertNil(o.previousApiBase)
    }

    func testCredentialsRoundTripWithAndWithoutThePreviousAddress() throws {
        let plain = try JSONEncoder().encode(ModelRig.credentials)
        XCTAssertFalse(String(decoding: plain, as: UTF8.self).contains("previousApiBase"), "nothing new is written until a switch")
        XCTAssertEqual(try JSONDecoder().decode(Credentials.self, from: plain), ModelRig.credentials)

        var moved = ModelRig.credentials
        moved.apiBase = "https://100.101.102.103:8443/"
        moved.previousApiBase = "https://10.42.0.40:8443/"
        let data = try JSONEncoder().encode(moved)
        XCTAssertEqual(try JSONDecoder().decode(Credentials.self, from: data), moved)
        XCTAssertEqual(moved.description, "Credentials(device \(moved.deviceId) at 100.101.102.103)", "still no secrets")
        XCTAssertEqual(moved.sipConfig.host, "100.101.102.103", "SIP follows the address")
    }
}

@MainActor
final class ServerAddressModelTests: XCTestCase {
    static let home = "https://10.42.0.40:8443/"
    static let tailscale = "https://100.101.102.103:8443/"

    // MARK: Upgrade

    /// An install updated to this version keeps the address it has: nothing switches on its own.
    func testAnUpgradeKeepsTheStoredAddress() async throws {
        let stored = try JSONDecoder().decode(Credentials.self, from: Data(ServerAddressRulesTests.savedBefore.utf8))
        let r = ModelRig(enrolled: true)
        XCTAssertEqual(stored, try r.store.load())
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        r.emptyHistory()
        r.model.foreground(true)
        await r.settle()
        XCTAssertEqual(r.model.credentials, stored)
        XCTAssertEqual(try r.store.load(), stored)
        XCTAssertNil(r.model.addressChange)
        XCTAssertEqual(Set(r.transport.requests.compactMap(\.url.host)), ["10.42.0.40"])
    }

    // MARK: Switching

    func testSwitchToTailscaleChecksTheKeyThenMovesEverything() async throws {
        let r = ModelRig(enrolled: true)
        r.model.openAddressChange()
        XCTAssertEqual(r.model.addressChange, AddressChangeState(), "empty, nothing to switch back to yet")
        r.model.setAddressInput("100.101.102.103")
        r.transport.answer("GET /v1/health", fixture: "health.json")
        r.model.checkAddress()
        XCTAssertEqual(r.model.addressChange?.step, .checking)
        await r.settle()

        let a = try XCTUnwrap(r.model.addressChange)
        XCTAssertEqual(a.step, .confirm)
        XCTAssertEqual(a.candidate, Self.tailscale)
        XCTAssertEqual(a.display, "100.101.102.103")
        XCTAssertEqual(a.kind, .tailscale)
        XCTAssertEqual(a.pinPrefix, Pins.displayPrefix(ModelRig.credentials.pin))
        let health = try XCTUnwrap(r.transport.requests.last)
        XCTAssertEqual(health.url.absoluteString, "https://100.101.102.103:8443/v1/health")
        XCTAssertNil(health.headers["Authorization"], "no token before the key matched")
        XCTAssertEqual(r.connector.apis.last?.base.absoluteString, Self.tailscale)
        XCTAssertEqual(r.connector.apis.last?.pin, ModelRig.credentials.pin, "pinned to the enrolled key")
        XCTAssertEqual(try r.store.load(), ModelRig.credentials, "nothing saved before the person confirms")
        XCTAssertEqual(r.model.credentials, ModelRig.credentials)

        let before = r.transport.requests.count
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.emptyHistory()
        r.model.confirmAddress()
        XCTAssertEqual(r.model.addressChange?.step, .saving)
        await r.settle()
        XCTAssertNil(r.model.addressChange, "closed")

        let after = Array(r.transport.requests[before...])
        let deviceSelf = try XCTUnwrap(after.first)
        XCTAssertEqual(deviceSelf.url.absoluteString, "https://100.101.102.103:8443/v1/devices/self", "the token goes to the checked server first")
        XCTAssertEqual(deviceSelf.headers["Authorization"], "Bearer lnkd_test_token")
        XCTAssertEqual(r.sip.checked.map(\.host), ["100.101.102.103"], "the SIP account checked at the new address before saving")
        XCTAssertEqual(r.sip.checked.first?.port, 5060)

        var expected = ModelRig.credentials
        expected.apiBase = Self.tailscale
        expected.previousApiBase = Self.home
        XCTAssertEqual(try r.store.load(), expected, "only the address changed: token, pin, SIP account and push key are kept")
        XCTAssertEqual(r.model.credentials, expected)
        XCTAssertTrue(r.model.enrolled)
        XCTAssertEqual(r.model.line.reachable, true)
        XCTAssertEqual(r.model.line.device?.deviceId, ModelRig.credentials.deviceId)
        XCTAssertFalse(r.model.line.disabled)
        XCTAssertFalse(r.model.line.pinMismatch)
        XCTAssertEqual(r.model.line.sipOk, true)
        XCTAssertEqual(r.model.line.sipCheckedAt, r.clock.now)
        XCTAssertEqual(r.local.lastSipCheckAt, r.clock.now)

        // Recents, the inbox and the favourites load again, from the new address.
        XCTAssertEqual(
            Set(after.map { "\($0.method) \($0.url.path)" }),
            ["GET /v1/devices/self", "GET /v1/history", "GET /v1/sms/messages", "GET /v1/favourites"]
        )
        XCTAssertEqual(Set(after.compactMap(\.url.host)), ["100.101.102.103"])
        XCTAssertTrue(after.allSatisfy { $0.headers["Authorization"] == "Bearer lnkd_test_token" })

        // Everything after it uses the new address: the API, calls (API and SIP host),
        // messages, favourites and deletes.
        XCTAssertEqual(r.model.api()?.baseURL.absoluteString, Self.tailscale)
        XCTAssertEqual(r.model.backend()?.sip.host, "100.101.102.103")
        XCTAssertEqual((r.model.backend() as? APICallBackend)?.api.baseURL.absoluteString, Self.tailscale)
        let later = r.transport.requests.count
        r.transport.answer("GET /v1/history", fixture: "history_response.json")
        r.emptyHistory()
        await r.model.refreshRecents()
        let call = try XCTUnwrap(r.model.recents.entries.first?.callId)
        r.model.deleteCalls([call])
        await r.model.sms.reload()
        await r.model.favourites.reload()
        await r.settle()
        let paths = Set(r.transport.requests[later...].map { "\($0.method) \($0.url.path)" })
        XCTAssertEqual(paths, ["GET /v1/history", "POST /v1/history/delete", "GET /v1/sms/messages", "GET /v1/favourites"])
        XCTAssertEqual(Set(r.transport.requests[later...].compactMap(\.url.host)), ["100.101.102.103"])

        XCTAssertTrue(r.logs.all.contains("server address changed (tailscale)"))
        XCTAssertFalse(r.logs.all.contains { $0.contains("lnkd_") || $0.contains("pw-test") }, "never a token or password in the log")

        // After a restart the new address is still used.
        let again = LinkModel(
            store: r.store, local: r.local, cache: r.cache, tokens: r.tokens, connector: r.connector, sip: r.sip, system: r.system,
            notices: FakeNotices(), clock: r.clock, appVersion: "0.1.0 (2)", deviceName: { "iPhone" }
        )
        XCTAssertEqual(again.credentials, expected)
        XCTAssertEqual(again.api()?.baseURL.absoluteString, Self.tailscale)
        XCTAssertEqual(again.backend()?.sip.host, "100.101.102.103")
    }

    /// A server that says it is degraded answered with the enrolled key all the same: the check passes.
    func testADegradedServerPassesTheCheck() async throws {
        let r = ModelRig(enrolled: true)
        r.model.openAddressChange()
        r.model.setAddressInput("100.101.102.103")
        r.transport.answer("GET /v1/health", body: #"{"status":"degraded","api_version":"v1"}"#)
        r.model.checkAddress()
        await r.settle()
        XCTAssertEqual(r.model.addressChange?.step, .confirm)
        XCTAssertNil(r.model.addressChange?.error)
        XCTAssertEqual(r.model.addressChange?.candidate, Self.tailscale)
    }

    func testSwitchBackWithUseAgain() async throws {
        let r = ModelRig(enrolled: true)
        await switchTo(r, "100.101.102.103")
        XCTAssertEqual(r.model.credentials?.apiBase, Self.tailscale)

        r.model.openAddressChange()
        XCTAssertEqual(r.model.addressChange?.previous, "10.42.0.40", "the address before is offered")
        r.transport.answer("GET /v1/health", fixture: "health.json")
        r.model.useAddressAgain()
        XCTAssertEqual(r.model.addressChange?.input, "10.42.0.40")
        XCTAssertEqual(r.model.addressChange?.step, .checking)
        await r.settle()
        XCTAssertEqual(r.model.addressChange?.step, .confirm)
        XCTAssertEqual(r.model.addressChange?.kind, .home)
        XCTAssertEqual(r.model.addressChange?.candidate, Self.home)
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.model.confirmAddress()
        await r.settle()

        XCTAssertNil(r.model.addressChange)
        let saved = try XCTUnwrap(try r.store.load())
        XCTAssertEqual(saved.apiBase, Self.home)
        XCTAssertEqual(saved.previousApiBase, Self.tailscale, "and Tailscale is offered next time")
        XCTAssertEqual(r.model.backend()?.sip.host, "10.42.0.40")
        XCTAssertEqual(r.sip.checked.map(\.host), ["100.101.102.103", "10.42.0.40"])
        XCTAssertTrue(r.logs.all.contains("server address changed (home network)"))
    }

    /// A phone paused on the server has no SIP account there: it switches without the check
    /// (which would fail), and the Calling row keeps what it said.
    func testAPausedPhoneSwitchesWithoutASipCheck() async throws {
        let r = ModelRig(enrolled: true)
        await checked(r)
        let paused = String(decoding: try Repo.fixture("device_view.json"), as: UTF8.self)
            .replacingOccurrences(of: #""enabled": true"#, with: #""enabled": false"#)
        XCTAssertTrue(paused.contains(#""enabled": false"#))
        r.transport.answer("GET /v1/devices/self", body: paused)
        r.model.confirmAddress()
        await r.settle()
        XCTAssertNil(r.model.addressChange)
        XCTAssertEqual(r.sip.checks, 0)
        XCTAssertEqual(try r.store.load()?.apiBase, Self.tailscale)
        XCTAssertTrue(r.model.line.disabled)
        XCTAssertNil(r.model.line.sipOk)
        XCTAssertNil(r.model.line.sipCheckedAt)
        XCTAssertNil(r.local.lastSipCheckAt)
    }

    /// What the server answers a paused phone: it matched the token and refuses the request
    /// with device_disabled. It knows this phone, so the switch goes ahead without SIP.
    func testAPausedPhoneRefusedWithDeviceDisabledSwitchesToo() async throws {
        let r = ModelRig(enrolled: true)
        await checked(r)
        r.transport.answer("GET /v1/devices/self", status: 403, body: #"{"error":{"code":"device_disabled","message":"this device is disabled"}}"#)
        r.model.confirmAddress()
        await r.settle()
        XCTAssertNil(r.model.addressChange)
        XCTAssertEqual(r.sip.checks, 0)
        XCTAssertEqual(try r.store.load()?.apiBase, Self.tailscale)
        XCTAssertTrue(r.model.enrolled)
        XCTAssertTrue(r.model.line.disabled)
        XCTAssertNil(r.model.line.sipOk)
        XCTAssertNil(r.local.lastSipCheckAt)
    }

    /// The event stream (which keeps the backend it opened with) closes at the old address
    /// and opens at the new one.
    func testTheEventStreamMovesToTheNewAddress() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.stream(lines: [], open: true)
        r.model.engine.setForeground(true)
        await r.settle()
        XCTAssertEqual(eventHosts(r), ["10.42.0.40"])
        r.transport.stream(lines: [], open: true)
        await switchTo(r, "100.101.102.103")
        XCTAssertEqual(eventHosts(r), ["10.42.0.40", "100.101.102.103"])
        let stream = try XCTUnwrap(r.transport.requests.last { $0.url.path == "/v1/events" })
        XCTAssertEqual(stream.headers["Authorization"], "Bearer lnkd_test_token")
    }

    // MARK: Refused: nothing changes

    func testTheWrongKeyNeverGetsTheToken() async throws {
        let r = ModelRig(enrolled: true)
        open(r, "100.101.102.103")
        r.transport.fail("GET /v1/health", TransportError.pinMismatch)
        r.model.checkAddress()
        await r.settle()
        assertUnchanged(r, AddressText.pinMismatch)
        XCTAssertEqual(r.paths(), ["GET /v1/health"])
        XCTAssertTrue(r.transport.requests.allSatisfy { $0.headers["Authorization"] == nil }, "no token sent")
        r.model.confirmAddress()
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/health"], "can't be confirmed afterwards")
    }

    func testCheckFailures() async throws {
        let cases: [(String, (FakeTransport) -> Void)] = [
            (AddressText.unreachable, { $0.fail("GET /v1/health", TransportError.unreachable("down")) }),
            (AddressText.refused("forbidden"), { $0.answer("GET /v1/health", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#) }),
            (AddressText.refused("unauthorized"), { $0.answer("GET /v1/health", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#) }),
        ]
        for (text, script) in cases {
            let r = ModelRig(enrolled: true)
            open(r, "100.101.102.103")
            script(r.transport)
            r.model.checkAddress()
            await r.settle()
            assertUnchanged(r, text)
            XCTAssertTrue(r.model.enrolled)
            XCTAssertFalse(r.paths().contains("GET /v1/devices/self"))
        }
    }

    func testConfirmFailures() async throws {
        let otherDevice = String(decoding: try Repo.fixture("device_view.json"), as: UTF8.self)
            .replacingOccurrences(of: ModelRig.credentials.deviceId, with: "0b6c3f8e-1111-4222-8333-444455556666")
        let cases: [(String, (FakeTransport) -> Void)] = [
            (AddressText.pinMismatch, { $0.fail("GET /v1/devices/self", TransportError.pinMismatch) }),
            (AddressText.unreachable, { $0.fail("GET /v1/devices/self", TransportError.unreachable("down")) }),
            (AddressText.unknownDevice, { $0.answer("GET /v1/devices/self", body: otherDevice) }),
            (AddressText.refused("forbidden"), { $0.answer("GET /v1/devices/self", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#) }),
            (AddressText.refused("internal"), { $0.answer("GET /v1/devices/self", status: 500, body: #"{"error":{"code":"internal","message":"x"}}"#) }),
        ]
        for (text, script) in cases {
            let r = ModelRig(enrolled: true)
            await checked(r)
            script(r.transport)
            r.model.confirmAddress()
            await r.settle()
            assertUnchanged(r, text)
            XCTAssertEqual(r.sip.checks, 0, "no SIP check for a server that didn't vouch for this phone")
        }
    }

    /// A 401 at the new address means that server doesn't know this phone: the switch is
    /// refused, and this phone stays signed in (the server it uses never said otherwise).
    func testA401AtTheNewAddressNeverSignsOut() async throws {
        let r = ModelRig(enrolled: true)
        r.local.onboarded = true
        await checked(r)
        r.transport.answer("GET /v1/devices/self", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        r.model.confirmAddress()
        await r.settle()
        assertUnchanged(r, AddressText.unknownDevice)
        XCTAssertTrue(r.model.enrolled)
        XCTAssertFalse(r.model.signedOutByServer)
        XCTAssertFalse(r.local.signedOutByServer)
        XCTAssertTrue(r.local.onboarded)
        XCTAssertEqual(r.tokens.unregistered, 0)
    }

    func testASipCheckThatFailsChangesNothing() async throws {
        let r = ModelRig(enrolled: true)
        await checked(r)
        r.sip.accountOk = false
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.model.confirmAddress()
        await r.settle()
        assertUnchanged(r, AddressText.sipFailed)
        XCTAssertEqual(r.sip.checked.map(\.host), ["100.101.102.103"])
        XCTAssertNil(r.model.line.sipOk, "the line's own SIP state is left alone")
    }

    func testAKeychainThatWontSaveChangesNothing() async throws {
        let r = ModelRig(enrolled: true)
        await checked(r)
        r.store.saveFails = true
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.model.confirmAddress()
        await r.settle()
        assertUnchanged(r, AddressText.saveFailed)
        XCTAssertNil(r.model.line.device, "the line isn't touched either")
        XCTAssertFalse(r.logs.all.contains { $0.hasPrefix("server address changed") })
    }

    /// Never during a call: not when checking, not when confirming, not when a call starts
    /// while the switch is on its way.
    func testRefusedWhileACallIsLive() async throws {
        let ringing = ModelRig(enrolled: true)
        ring(ringing)
        open(ringing, "100.101.102.103")
        ringing.model.checkAddress()
        await ringing.settle()
        assertUnchanged(ringing, AddressText.callLive)
        XCTAssertFalse(ringing.paths().contains("GET /v1/health"))

        let confirming = ModelRig(enrolled: true)
        await checked(confirming)
        ring(confirming)
        confirming.model.confirmAddress()
        await confirming.settle()
        assertUnchanged(confirming, AddressText.callLive)
        XCTAssertFalse(confirming.paths().contains("GET /v1/devices/self"))

        let meanwhile = ModelRig(enrolled: true)
        await checked(meanwhile)
        let gate = Gate()
        meanwhile.transport.hold("GET /v1/devices/self", until: gate)
        meanwhile.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        meanwhile.model.confirmAddress()
        for _ in 0..<50 { await Task.yield() }
        ring(meanwhile)
        gate.release()
        await meanwhile.settle()
        assertUnchanged(meanwhile, AddressText.callLive)
        XCTAssertEqual(meanwhile.model.engine.call?.phase, .ringing, "the call goes on")
    }

    func testTheSameOrAPublicAddressIsRefusedAtOnce() async throws {
        let cases: [(String, String)] = [
            ("10.42.0.40", AddressText.same),
            ("https://10.42.0.40:8443", AddressText.same),
            ("8.8.8.8", AddressText.notPrivate),
            ("link.example.com", AddressText.notPrivate),
            ("", AddressText.notPrivate),
        ]
        for (input, text) in cases {
            let r = ModelRig(enrolled: true)
            open(r, input)
            r.model.checkAddress()
            XCTAssertEqual(r.model.addressChange?.step, .edit)
            XCTAssertEqual(r.model.addressChange?.error, text, input)
            XCTAssertEqual(r.model.addressChange?.input, input)
            await r.settle()
            XCTAssertTrue(r.transport.requests.isEmpty, "nothing sent for \(input)")
            XCTAssertEqual(try r.store.load(), ModelRig.credentials)
        }
    }

    func testCancelLeavesEverythingAsItWas() async throws {
        // While typing.
        let typing = ModelRig(enrolled: true)
        open(typing, "100.101.102.103")
        typing.model.cancelAddressChange()
        XCTAssertNil(typing.model.addressChange)
        await typing.settle()
        XCTAssertTrue(typing.transport.requests.isEmpty)

        // While checking: the late answer is ignored.
        let checking = ModelRig(enrolled: true)
        open(checking, "100.101.102.103")
        let gate = Gate()
        checking.transport.hold("GET /v1/health", until: gate)
        checking.transport.answer("GET /v1/health", fixture: "health.json")
        checking.model.checkAddress()
        for _ in 0..<50 { await Task.yield() }
        checking.model.cancelAddressChange()
        XCTAssertNil(checking.model.addressChange)
        gate.release()
        await checking.settle()
        XCTAssertNil(checking.model.addressChange, "the late answer doesn't open it again")
        XCTAssertEqual(try checking.store.load(), ModelRig.credentials)

        // At the confirmation.
        let confirming = ModelRig(enrolled: true)
        await checked(confirming)
        confirming.model.cancelAddressChange()
        XCTAssertNil(confirming.model.addressChange)
        await confirming.settle()
        XCTAssertFalse(confirming.paths().contains("GET /v1/devices/self"))
        XCTAssertEqual(try confirming.store.load(), ModelRig.credentials)
        XCTAssertEqual(confirming.model.credentials, ModelRig.credentials)
        XCTAssertEqual(confirming.sip.checks, 0)
    }

    /// Typing again while a check is on its way forgets that check.
    func testTypingDuringACheckForgetsIt() async throws {
        let r = ModelRig(enrolled: true)
        open(r, "100.101.102.103")
        let gate = Gate()
        r.transport.hold("GET /v1/health", until: gate)
        r.transport.answer("GET /v1/health", fixture: "health.json")
        r.model.checkAddress()
        for _ in 0..<50 { await Task.yield() }
        r.model.setAddressInput("100.101.102.104")
        gate.release()
        await r.settle()
        XCTAssertEqual(r.model.addressChange, AddressChangeState(input: "100.101.102.104"))
    }

    /// Once the switch is being saved it can't be cancelled halfway.
    func testCancelWhileSavingIsIgnored() async throws {
        let r = ModelRig(enrolled: true)
        await checked(r)
        let gate = Gate()
        r.transport.hold("GET /v1/devices/self", until: gate)
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.model.confirmAddress()
        for _ in 0..<50 { await Task.yield() }
        r.model.cancelAddressChange()
        r.model.setAddressInput("10.42.0.41")
        XCTAssertEqual(r.model.addressChange?.step, .saving)
        gate.release()
        await r.settle()
        XCTAssertNil(r.model.addressChange)
        XCTAssertEqual(try r.store.load()?.apiBase, Self.tailscale)
    }

    /// Signed out while the switch was on its way: it isn't saved afterwards.
    func testASignOutDuringTheSwitchStaysASignOut() async throws {
        let r = ModelRig(enrolled: true)
        await checked(r)
        let gate = Gate()
        r.transport.hold("GET /v1/devices/self", until: gate)
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.model.confirmAddress()
        for _ in 0..<50 { await Task.yield() }
        r.model.signOutHere()
        XCTAssertNil(r.model.addressChange)
        gate.release()
        await r.settle()
        XCTAssertFalse(r.model.enrolled)
        XCTAssertNil(try r.store.load())
        XCTAssertNil(r.model.addressChange)
        XCTAssertEqual(r.sip.checks, 0)
    }

    func testOnlyAnEnrolledPhoneOpensIt() {
        let r = ModelRig()
        r.model.openAddressChange()
        XCTAssertNil(r.model.addressChange)
    }

    // MARK: Helpers

    private func open(_ r: ModelRig, _ input: String) {
        r.model.openAddressChange()
        r.model.setAddressInput(input)
    }

    /// The sheet open at the confirmation for `address`: its server has the enrolled key.
    private func checked(_ r: ModelRig, _ address: String = "100.101.102.103", file: StaticString = #filePath, line: UInt = #line) async {
        open(r, address)
        r.transport.answer("GET /v1/health", fixture: "health.json")
        r.model.checkAddress()
        await r.settle()
        XCTAssertEqual(r.model.addressChange?.step, .confirm, file: file, line: line)
    }

    private func switchTo(_ r: ModelRig, _ address: String, file: StaticString = #filePath, line: UInt = #line) async {
        await checked(r, address, file: file, line: line)
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.model.confirmAddress()
        await r.settle()
        XCTAssertNil(r.model.addressChange, file: file, line: line)
    }

    /// A call ringing for a VoIP push: live until it is answered or ends.
    private func ring(_ r: ModelRig, file: StaticString = #filePath, line: UInt = #line) {
        r.model.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: nil))) {}
        XCTAssertEqual(r.model.engine.call?.isLive, true, file: file, line: line)
    }

    private func eventHosts(_ r: ModelRig) -> [String] {
        r.transport.requests.filter { $0.url.path == "/v1/events" }.compactMap(\.url.host)
    }

    /// The stored and the model's credentials are as enrolled, and the sheet is back at typing
    /// with `error`, its input kept.
    private func assertUnchanged(_ r: ModelRig, _ error: String, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(try? r.store.load(), ModelRig.credentials, "the Keychain item is untouched", file: file, line: line)
        XCTAssertEqual(r.model.credentials, ModelRig.credentials, file: file, line: line)
        XCTAssertEqual(r.model.api()?.baseURL.absoluteString, Self.home, file: file, line: line)
        let a = r.model.addressChange
        XCTAssertEqual(a?.step, .edit, file: file, line: line)
        XCTAssertEqual(a?.error, error, file: file, line: line)
        XCTAssertEqual(a?.input, "100.101.102.103", "the input stays", file: file, line: line)
        XCTAssertNil(a?.candidate, file: file, line: line)
        XCTAssertFalse(r.logs.all.contains { $0.hasPrefix("server address changed") }, file: file, line: line)
    }
}
