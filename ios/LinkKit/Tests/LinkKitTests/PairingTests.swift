import Foundation
import XCTest
@testable import LinkKit

/// Joining with a PIN on the home Wi-Fi (contract 3.2): the fixtures, the PIN, which Bonjour
/// answers are tried, and the words.
final class PairingRulesTests: XCTestCase {
    func testTheFixtures() throws {
        XCTAssertEqual(try LinkJSON.decode(PairingStatus.self, from: try Repo.fixture("pairing_status.json")).modeValue, .join)
        XCTAssertNil(PairingStatus(mode: "later").modeValue, "a mode this build doesn't know")

        let join = PairingRequest(mode: .join, pin: "012345", platform: "android", deviceName: "Galaxy Z Fold8", appVersion: "0.1.0 (1)", push: nil)
        try assertSameJSON(try LinkJSON.encode(join), try Repo.fixture("pairing_request.json"), "join, without push")
        XCTAssertEqual(try LinkJSON.decode(PairingRequest.self, from: try Repo.fixture("pairing_request.json")), join)

        let change = PairingPinRequest(pin: "012345", currentPin: "654321")
        try assertSameJSON(try LinkJSON.encode(change), try Repo.fixture("pairing_pin_request.json"), "change the PIN")
        XCTAssertEqual(try LinkJSON.decode(PairingPinRequest.self, from: try Repo.fixture("pairing_pin_request.json")), change)
        XCTAssertEqual(String(decoding: try LinkJSON.encode(PairingPinRequest(pin: "012345")), as: UTF8.self), #"{"pin":"012345"}"#, "setting one sends no current_pin")

        // An iPhone's setup carries its push registration, as an enrollment does.
        let setup = PairingRequest(
            mode: .setup, pin: "000000", deviceName: "iPhone", appVersion: "1.5.0 (1500)", push: .voip(token: "7c1d", environment: .production)
        )
        let body = try XCTUnwrap(try JSONSerialization.jsonObject(with: try LinkJSON.encode(setup)) as? [String: Any])
        XCTAssertEqual(body["mode"] as? String, "setup")
        XCTAssertEqual(body["platform"] as? String, "ios")
        XCTAssertEqual((body["push"] as? [String: Any])?["provider"] as? String, "apns_voip")
        XCTAssertNil(body["code"])
    }

    /// The PIN never shows in a description, a debugger's view or a dump.
    func testThePinNeverPrints() {
        let request = PairingRequest(mode: .join, pin: "482913", deviceName: "iPhone", appVersion: "1", push: nil)
        let change = PairingPinRequest(pin: "482913", currentPin: "105726")
        var entry = PinEntry()
        for c in "482913" { entry.type(c) }
        for text in [
            "\(request)", String(reflecting: request), "\(change)", String(reflecting: change), "\(entry)", String(reflecting: entry),
        ] {
            XCTAssertFalse(text.contains("482913"), text)
            XCTAssertFalse(text.contains("105726"), text)
        }
        var dumped = ""
        dump(request, to: &dumped)
        dump(change, to: &dumped)
        dump(entry, to: &dumped)
        XCTAssertFalse(dumped.contains("482913") || dumped.contains("105726"), dumped)
        XCTAssertEqual("\(entry)", "PinEntry(6 of 6)")
    }

    func testPinEntry() {
        var e = PinEntry()
        // Only the ASCII digits: not letters, not other scripts' digits, not full-width ones.
        for c in ["a", " ", "٣", "３", "+", "-"] as [Character] { XCTAssertFalse(e.type(c), "\(c)") }
        XCTAssertEqual(e.count, 0)
        for c in "0123456789" { e.type(c) }
        XCTAssertEqual(e.count, 6, "no seventh digit")
        XCTAssertTrue(e.isComplete)
        XCTAssertEqual(e.value, "012345", "leading zeroes stay")
        e.delete()
        XCTAssertEqual(e.count, 5)
        XCTAssertFalse(e.isComplete)
        e.clear()
        XCTAssertEqual(e.count, 0)
        e.delete()
        XCTAssertEqual(e.count, 0)

        XCTAssertTrue(PinEntry.isValid("012345"))
        for bad in ["01234", "0123456", "01234a", "٠١٢٣٤٥", "      "] { XCTAssertFalse(PinEntry.isValid(bad), bad) }
    }

    func testWhichAnswersAreTried() throws {
        for host in ["10.42.2.1", "10.11.0.66", "192.168.1.20", "172.20.3.8"] {
            XCTAssertEqual(HomeServer.candidate(host: host, port: 8443), "https://\(host):8443/")
        }
        for (host, port) in [
            ("127.0.0.1", 8443), ("8.8.8.8", 8443), ("172.32.0.1", 8443), ("100.88.44.22", 8443), ("demo-pbx.local", 8443),
            ("link.example.ts.net", 8443), ("fe80::1", 8443), ("10.42.0.66", 443), ("10.42.0.66", 9443), ("010.42.0.66", 8443),
        ] {
            XCTAssertNil(HomeServer.candidate(host: host, port: port), "\(host):\(port)")
        }
        let found = [
            DiscoveredService(host: "demo-pbx.local", port: 8443), DiscoveredService(host: "10.42.0.70", port: 8443),
            DiscoveredService(host: "10.42.0.70", port: 8443), DiscoveredService(host: "192.168.0.2", port: 8443),
        ]
        XCTAssertEqual(HomeServer.candidates(found), ["https://10.42.0.70:8443/", "https://192.168.0.2:8443/"])
        XCTAssertTrue(HomeServer.candidates([]).isEmpty)
        let pin = "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8"
        XCTAssertEqual(HomeServer.fingerprint(pin), "q3Vx Tz8L Ka2M")
        XCTAssertEqual(PairingText.spokenKey(pin), "Server key q 3 V x, T z 8 L, K a 2 M")

        struct Announcement: Decodable {
            let local: String
            let prefix: Int
            let host: String
            let port: Int
            let accepted: Bool
        }
        let vectors = try JSONDecoder().decode([Announcement].self, from: try Repo.data("server/callsvc/contract/testdata/lan_discovery.json"))
        XCTAssertFalse(vectors.isEmpty)
        for v in vectors {
            let link = LocalAddress(ip: v.local, prefix: v.prefix)
            XCTAssertEqual(link.contains(v.host) && HomeServer.candidate(host: v.host, port: v.port) != nil, v.accepted, v.host)
        }
    }

    func testTheWords() {
        XCTAssertEqual(PairingText.tooMany(1), "Link is busy. Try again in a second.")
        XCTAssertEqual(PairingText.tooMany(30), "Too many tries. Try again in 30 seconds.")
        XCTAssertEqual(PairingText.tooMany(600), "Too many tries. Try again in 10 minutes.")
        XCTAssertEqual(PairingText.tooMany(nil), "Too many tries. Try again in 60 seconds.")
        XCTAssertEqual(PairingText.spokenCount(3), "3 of 6 digits entered")
        XCTAssertEqual(PairingText.problem(APIError(httpStatus: 403, code: "home_lan_only")), PairingText.homeOnly)
        XCTAssertEqual(PairingText.problem(APIError(httpStatus: 409, code: "device_limit_reached")), PairingText.deviceLimit)
        XCTAssertEqual(PairingText.problem(APIError(httpStatus: 422, code: "invalid_field", field: "pin")), PairingText.badPin)
        XCTAssertEqual(PairingText.problem(APIError(httpStatus: 403, code: "forbidden")), PairingText.wrongPin)
        XCTAssertEqual(PairingText.problem(APIError(httpStatus: 500, code: "internal")), "The Link server refused this phone (internal).")
        XCTAssertTrue(PairingText.isBusy(APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 1)))
        XCTAssertFalse(PairingText.isBusy(APIError(httpStatus: 429, code: "rate_limited", retryAfterS: 900)))
        XCTAssertFalse(PairingText.isBusy(APIError(httpStatus: 429, code: "rate_limited")))
        XCTAssertEqual(PairingText.pinSubtitle(.set), "Set · new phones enter it on home Wi-Fi")
        XCTAssertEqual(PairingText.pinSubtitle(.notSet), "Not set · new phones need a code")
        XCTAssertEqual(PairingText.pinSubtitle(.homeOnly), "Shows on home Wi-Fi")
    }
}

/// A connector whose probes answer per host (nil: no answer there).
final class HostsConnector: Connector, @unchecked Sendable {
    let transport: FakeTransport
    let pins: [String: String]
    private let lock = NSLock()
    private var _probes: [String] = []
    private var _apis: [(base: URL, pin: String)] = []

    init(_ transport: FakeTransport, pins: [String: String]) {
        self.transport = transport
        self.pins = pins
    }

    var probes: [String] { lock.withLock { _probes } }
    var apis: [(base: URL, pin: String)] { lock.withLock { _apis } }

    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI {
        lock.withLock { _apis.append((base, pin)) }
        return LinkAPI(baseURL: base, transport: transport, token: token)
    }

    func probePin(base: URL) async throws -> String {
        let host = base.host ?? ""
        lock.withLock { _probes.append(host) }
        guard let pin = pins[host] else { throw TransportError.unreachable("no answer") }
        return pin
    }
}

struct FakeDiscovery: ServerDiscovery {
    var found: [DiscoveredService]
    func browse(seconds: TimeInterval) async -> [DiscoveredService] { found }
}

@MainActor
final class PairingModelTests: XCTestCase {
    private let unknownPin = CertificateSamples.all[0].pin

    private func searched(_ found: [DiscoveredService], pins: [String: String], answers: (FakeTransport) -> Void) async -> (PairingModel, HostsConnector, FakeTransport) {
        let transport = FakeTransport()
        answers(transport)
        let connector = HostsConnector(transport, pins: pins)
        let model = PairingModel(connector: connector, discovery: FakeDiscovery(found: found))
        model.start()
        XCTAssertEqual(model.phase, .searching)
        XCTAssertTrue(model.onPairPage)
        await model.settle()
        return (model, connector, transport)
    }

    func testManualAddressOnlyProbesThatServerAndNeedsKeyConfirmation() async throws {
        let host = "192.168.30.5"
        let (model, connector, transport) = await searched([], pins: [host: unknownPin]) {
            $0.answer("GET /v1/pairing", fixture: "pairing_status.json", host: host)
        }
        XCTAssertEqual(model.phase, .notFound)
        model.manual("100.64.1.4")
        await model.settle()
        XCTAssertTrue(connector.probes.isEmpty)
        XCTAssertEqual(model.error, PairingText.invalidAddress)
        model.manual(host)
        await model.settle()
        XCTAssertEqual(connector.probes, [host])
        XCTAssertEqual(model.phase, .found)
        let server = try XCTUnwrap(model.server)
        XCTAssertEqual(server, FoundServer(apiBase: "https://192.168.30.5:8443/", pin: unknownPin, mode: .join))
        XCTAssertEqual(server.display, host)
        for c in "123456" { model.type(c) }
        XCTAssertEqual(transport.requests.map { "\($0.method) \($0.url.absoluteString)" }, ["GET https://192.168.30.5:8443/v1/pairing"])
        XCTAssertNil(transport.requests.first?.headers["Authorization"])
        XCTAssertEqual(connector.apis.map(\.pin), [unknownPin])
        model.connect()
        XCTAssertEqual(model.phase, .enter)
    }

    func testLockedManualAddressCanBeCheckedWithBonjourBlocked() async {
        let host = "192.168.30.5"
        let (model, connector, transport) = await searched([], pins: [host: unknownPin]) {
            $0.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#, host: host)
            $0.answer("GET /v1/pairing", fixture: "pairing_status.json", host: host)
        }
        model.manual("  \(host) ")
        await model.settle()
        XCTAssertEqual(model.server?.mode, .locked)
        model.checkAgain()
        XCTAssertEqual(model.phase, .searching)
        await model.settle()

        XCTAssertEqual(connector.probes, [host], "the second request uses the key already shown")
        XCTAssertEqual(connector.apis.map(\.pin), [unknownPin, unknownPin])
        XCTAssertEqual(model.server, FoundServer(apiBase: "https://192.168.30.5:8443/", pin: unknownPin, mode: .join))
        model.checkAgain() // A stale tap cannot restart a check from the comparison page.
        for c in "123456" { model.type(c) }
        XCTAssertEqual(model.phase, .found)
        XCTAssertEqual(model.digits, 0)
        XCTAssertEqual(transport.requests.map(\.method), ["GET", "GET"])
        XCTAssertTrue(transport.requests.allSatisfy { $0.url.host == host && $0.headers["Authorization"] == nil })
        model.connect()
        XCTAssertEqual(model.phase, .enter)
    }

    func testCheckAgainRejectsAChangedKeyWithoutLookingForAnotherServer() async {
        let host = "172.20.5.7"
        let (model, connector, transport) = await searched([DiscoveredService(host: host, port: 8443)], pins: [host: unknownPin]) {
            $0.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#)
            $0.fail("GET /v1/pairing", TransportError.pinMismatch)
        }
        model.checkAgain()
        await model.settle()
        XCTAssertEqual(connector.probes, [host])
        XCTAssertEqual(connector.apis.map(\.pin), [unknownPin, unknownPin])
        XCTAssertEqual(model.error, PairingText.pinMismatch)
        XCTAssertNil(model.server)
        model.connect()
        XCTAssertEqual(model.phase, .notFound)
        XCTAssertEqual(transport.requests.map(\.method), ["GET", "GET"])
    }

    func testLateCheckAfterBackCannotReplaceANewManualServer() async {
        let old = "192.168.30.5", new = "192.168.30.6"
        let otherKey = String(repeating: "A", count: 43)
        let (model, _, transport) = await searched([], pins: [old: unknownPin, new: otherKey]) {
            $0.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#, host: old)
            $0.answer("GET /v1/pairing", status: 403, fixture: "error_home_lan_only.json", host: old)
            $0.answer("GET /v1/pairing", fixture: "pairing_status.json", host: new)
        }
        model.manual(old)
        await model.settle()
        let gate = Gate()
        transport.hold("GET /v1/pairing", until: gate)
        model.checkAgain()
        for _ in 0..<5_000 {
            if transport.requests.count == 2 { break }
            await Task.yield()
        }
        guard transport.requests.count == 2 else {
            gate.release()
            return XCTFail("the check never reached the selected server")
        }
        model.back()
        model.start()
        await model.settle()
        model.manual(new)
        await model.settle()
        gate.release()
        await model.settle()
        XCTAssertEqual(model.phase, .found)
        XCTAssertEqual(model.server?.pin, otherKey)
        XCTAssertNil(model.error)
    }

    func testBonjourOnlyProbesValidAnswers() async {
        let found = [DiscoveredService(host: "link.local", port: 8443), DiscoveredService(host: "172.20.5.7", port: 8443)]
        let (model, connector, _) = await searched(found, pins: ["172.20.5.7": unknownPin]) {
            $0.answer("GET /v1/pairing", fixture: "pairing_status.json", host: "172.20.5.7")
        }
        XCTAssertEqual(connector.probes, ["172.20.5.7"])
        XCTAssertEqual(model.server?.apiBase, "https://172.20.5.7:8443/")
        XCTAssertEqual(model.phase, .found)
    }

    func testEveryServerNeedsKeyConfirmation() async {
        let found = [DiscoveredService(host: "10.42.0.66", port: 8443), DiscoveredService(host: "10.42.0.70", port: 8443)]
        let next = String(repeating: "A", count: 43)
        let (model, _, transport) = await searched(found, pins: ["10.42.0.66": unknownPin, "10.42.0.70": next]) {
            $0.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#, host: "10.42.0.66")
            $0.answer("GET /v1/pairing", fixture: "pairing_status.json", host: "10.42.0.70")
        }
        XCTAssertEqual(model.server?.pin, unknownPin)
        transport.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#, host: found[0].host)
        model.checkAgain()
        await model.settle()
        XCTAssertEqual(model.server?.mode, .locked)
        XCTAssertEqual(transport.requests.map { $0.url.host }, [found[0].host, found[1].host, found[0].host])
        model.keyDiffers()
        XCTAssertEqual(model.server?.apiBase, "https://10.42.0.70:8443/")
        XCTAssertEqual(model.server?.pin, next)
        XCTAssertTrue(transport.requests.allSatisfy { $0.method == "GET" && $0.headers["Authorization"] == nil })
    }

    /// Another key: the person compares it before entering any PIN.
    func testAnotherKeyIsComparedFirst() async throws {
        let (model, _, transport) = await searched([DiscoveredService(host: "10.42.0.66", port: 8443)], pins: ["10.42.0.66": unknownPin]) {
            $0.answer("GET /v1/pairing", body: #"{"mode":"setup"}"#)
        }
        let server = try XCTUnwrap(model.server)
        XCTAssertEqual(server.fingerprint, Pins.displayPrefix(unknownPin))
        model.keyDiffers()
        XCTAssertEqual(model.phase, .notFound)
        XCTAssertNil(model.server)
        XCTAssertEqual(model.error, PairingText.notYours)
        XCTAssertEqual(transport.requests.count, 1, "only the mode was asked")
        // Coming back in front doesn't search over that message.
        model.foregrounded()
        XCTAssertEqual(model.phase, .notFound)
    }

    func testNothingFoundAndAnOlderServer() async {
        let (none, _, _) = await searched([], pins: [:]) { _ in }
        XCTAssertEqual(none.phase, .notFound)
        XCTAssertNil(none.error)

        let (older, _, _) = await searched([DiscoveredService(host: "10.42.0.66", port: 8443)], pins: ["10.42.0.66": unknownPin]) {
            $0.answer("GET /v1/pairing", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        }
        XCTAssertEqual(older.phase, .older)

        // Away from home Link says so; nothing to join.
        let (away, _, _) = await searched([DiscoveredService(host: "10.42.0.66", port: 8443)], pins: ["10.42.0.66": unknownPin]) {
            $0.answer("GET /v1/pairing", status: 403, fixture: "error_home_lan_only.json")
        }
        XCTAssertEqual(away.phase, .notFound)
        XCTAssertEqual(away.error, PairingText.homeOnly)
        XCTAssertNil(away.server)
    }

    func testManualHomeAccessDenialDoesNotOfferPINOrRestartDiscovery() async {
        let host = "192.168.30.5"
        let (model, connector, transport) = await searched([], pins: [host: unknownPin]) {
            $0.answer("GET /v1/pairing", status: 403, fixture: "error_home_lan_only.json")
            $0.answer("GET /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        }
        model.manual(host)
        await model.settle()
        model.foregrounded()
        model.connect()
        XCTAssertEqual(model.phase, .notFound)
        XCTAssertEqual(model.error, PairingText.homeOnly)
        XCTAssertNil(model.server)
        XCTAssertEqual(connector.probes, [host])
        XCTAssertEqual(transport.requests.map(\.method), ["GET"])

        model.manual(host)
        await model.settle()
        XCTAssertEqual(model.error, PairingText.unreachable, "a different 403 says nothing about home Wi-Fi")
    }

    func testDiscoveryContinuesPastHomeAccessDenial() async {
        let found = ["192.168.30.5", "192.168.30.6"].map { DiscoveredService(host: $0, port: 8443) }
        let (model, _, _) = await searched(found, pins: [found[0].host: unknownPin, found[1].host: unknownPin]) {
            $0.answer("GET /v1/pairing", status: 403, fixture: "error_home_lan_only.json", host: found[0].host)
            $0.answer("GET /v1/pairing", fixture: "pairing_status.json", host: found[1].host)
        }
        XCTAssertEqual(model.server?.display, found[1].host)
        XCTAssertNil(model.error)
    }

    /// No PIN and Link has phones: Connect does nothing; Back returns to Welcome.
    func testLockedCantBeJoined() async {
        let (model, _, _) = await searched([DiscoveredService(host: "10.42.0.66", port: 8443)], pins: ["10.42.0.66": unknownPin]) {
            $0.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#)
        }
        XCTAssertEqual(model.server?.mode, .locked)
        model.connect()
        XCTAssertEqual(model.phase, .found)
        model.back()
        XCTAssertEqual(model.phase, .idle)
        XCTAssertFalse(model.onPairPage)
    }

    // MARK: Through the app's model

    private func found(_ mode: String, rig r: ModelRig = ModelRig()) async -> ModelRig {
        r.model.pairing.wait = { _ in }
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"\#(mode)"}"#)
        r.model.connectAtHome()
        await r.model.pairing.settle()
        return r
    }

    private func type(_ r: ModelRig, _ pin: String) {
        for c in pin { r.model.pairing.type(c) }
    }

    func testFreshLaunchDiscoversWithoutSendingPIN() async {
        let r = ModelRig()
        r.transport.answer("GET /v1/pairing", fixture: "pairing_status.json")
        r.model.discoverIfNew()
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.phase, .found)
        XCTAssertEqual(r.transport.requests.map(\.method), ["GET"])
        r.model.useCodeInstead()
        r.model.openEnterCode()
        r.model.discoverIfNew()
        XCTAssertEqual(r.model.enrollPath, [.enterCode])
        XCTAssertEqual(r.model.pairing.phase, .idle)
    }

    /// The first phone: Connect, create the PIN, enter it again (a mismatch starts over), then
    /// Link enrolls it as a code would, trusting the key that was compared.
    func testTheFirstPhoneSetsUpAPin() async throws {
        let r = await found("setup")
        XCTAssertEqual(r.model.enrollPath, [.pair])
        XCTAssertEqual(r.model.pairing.server?.pin, CertificateSamples.all[0].pin)
        r.model.pairing.connect()
        XCTAssertEqual(r.model.pairing.phase, .create)
        type(r, "136")
        XCTAssertEqual(r.model.pairing.digits, 3)
        r.model.pairing.deleteDigit()
        XCTAssertEqual(r.model.pairing.digits, 2)
        type(r, "5790")
        XCTAssertEqual(r.model.pairing.phase, .confirm)
        XCTAssertEqual(r.model.pairing.digits, 0)
        type(r, "135791")
        XCTAssertEqual(r.model.pairing.phase, .create)
        XCTAssertEqual(r.model.pairing.error, PairingText.noMatch)
        XCTAssertEqual(r.paths(), ["GET /v1/pairing"], "nothing sent for a mismatch")

        r.transport.answer("POST /v1/pairing", status: 201, fixture: "enroll_response.json")
        type(r, "024680")
        XCTAssertNil(r.model.pairing.error, "typing clears it")
        type(r, "024680")
        XCTAssertTrue(r.model.pairing.sending)
        await r.model.pairing.settle()
        await r.settle()

        XCTAssertTrue(r.model.enrolled)
        XCTAssertEqual(r.model.credentials?.pin, CertificateSamples.all[0].pin)
        XCTAssertEqual(r.model.credentials?.apiBase, "https://192.168.30.5:8443/")
        XCTAssertEqual(r.model.pairing.phase, .idle)
        XCTAssertEqual(r.model.enrollPath, [])
        let i = try XCTUnwrap(r.transport.requests.firstIndex { $0.method == "POST" && $0.url.path == "/v1/pairing" })
        let body = try r.body(i)
        XCTAssertEqual(body["mode"] as? String, "setup")
        XCTAssertEqual(body["pin"] as? String, "024680")
        XCTAssertEqual(body["platform"] as? String, "ios")
        XCTAssertEqual(body["device_name"] as? String, "iPhone")
        XCTAssertEqual(body["app_version"] as? String, "0.1.0 (2)")
        XCTAssertNotNil(body["push"])
        XCTAssertNil(r.transport.requests[i].headers["Authorization"])
        XCTAssertTrue(r.connector.apis.allSatisfy { $0.pin == CertificateSamples.all[0].pin }, "every request trusts the compared key")
        XCTAssertFalse(r.logs.all.joined(separator: "\n").contains("024680"), "never the PIN in the log")
        XCTAssertTrue(r.logs.all.contains { $0.hasPrefix("joined with a pin mode=setup") })
    }

    /// A wrong PIN is said and entered again; a PIN set meanwhile turns setup into join.
    func testWrongPinAndAModeThatChanged() async throws {
        let r = await found("join")
        r.model.pairing.connect()
        r.transport.answer("POST /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"join"}"#)
        type(r, "111111")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.phase, .enter)
        XCTAssertEqual(r.model.pairing.error, PairingText.wrongPin)
        XCTAssertEqual(r.model.pairing.digits, 0)
        XCTAssertFalse(r.model.enrolled)

        // Meanwhile the PIN was removed and Link is in setup again: create one.
        r.transport.answer("POST /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"setup"}"#)
        type(r, "222222")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.phase, .create)
        XCTAssertEqual(r.model.pairing.error, PairingText.noPinNow)
        XCTAssertEqual(r.model.pairing.server?.mode, .setup)

        // And the other way: set up from another phone while this one created a PIN.
        type(r, "333333")
        r.transport.answer("POST /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"join"}"#)
        type(r, "333333")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.phase, .enter)
        XCTAssertEqual(r.model.pairing.error, PairingText.setUpMeanwhile)
    }

    func testSetupRefusalWhenStatusCannotBeRead() async {
        let r = await found("setup")
        r.model.pairing.connect()
        r.transport.answer("POST /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        type(r, "428153428153")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.phase, .create)
        XCTAssertEqual(r.model.pairing.error, PairingText.refused("forbidden"))
    }

    func testRefusals() async throws {
        let r = await found("join")
        r.model.pairing.connect()
        // Busy with another PIN: tried once more after a second.
        r.transport.answer("POST /v1/pairing", status: 429, body: #"{"error":{"code":"rate_limited","message":"x","retry_after_s":1}}"#)
        r.transport.answer("POST /v1/pairing", status: 429, body: #"{"error":{"code":"rate_limited","message":"x","retry_after_s":600}}"#)
        type(r, "123456")
        await r.model.pairing.settle()
        XCTAssertEqual(r.paths().filter { $0 == "POST /v1/pairing" }.count, 2)
        XCTAssertEqual(r.model.pairing.error, "Too many tries. Try again in 10 minutes.")
        XCTAssertEqual(r.model.pairing.phase, .enter)

        r.transport.answer("POST /v1/pairing", status: 403, fixture: "error_home_lan_only.json")
        type(r, "123456")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.error, PairingText.homeOnly)
        XCTAssertEqual(r.model.pairing.phase, .found)

        r.model.pairing.connect()
        r.transport.answer("POST /v1/pairing", status: 409, body: #"{"error":{"code":"device_limit_reached","message":"x"}}"#)
        type(r, "123456")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.error, PairingText.deviceLimit)

        // Another key answers the PIN's request: nothing was sent, and it's said.
        r.model.pairing.connect()
        r.transport.fail("POST /v1/pairing", TransportError.pinMismatch)
        type(r, "123456")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.phase, .notFound)
        XCTAssertEqual(r.model.pairing.error, PairingText.pinMismatch)
        XCTAssertNil(r.model.pairing.server)
        XCTAssertFalse(r.model.enrolled)
    }

    /// In the background what was entered is forgotten, a first PIN too.
    func testTheBackgroundForgetsThePin() async {
        let r = await found("setup")
        r.model.pairing.connect()
        type(r, "123456")
        type(r, "12")
        XCTAssertEqual(r.model.pairing.phase, .confirm)
        r.model.foreground(false)
        XCTAssertEqual(r.model.pairing.phase, .create)
        XCTAssertEqual(r.model.pairing.digits, 0)
        // The old first PIN is gone: entering it as the confirmation doesn't match the new one.
        type(r, "654321")
        type(r, "123456")
        await r.model.pairing.settle()
        XCTAssertEqual(r.model.pairing.error, PairingText.noMatch)
        XCTAssertFalse(r.model.enrolled)
    }

    /// Enrolling with a code while a search is on its way ends the search; sign-out starts over.
    func testOtherWaysEndTheSearch() async {
        let r = await found("join")
        XCTAssertTrue(r.model.pairing.onPairPage)
        r.model.useCodeInstead()
        XCTAssertEqual(r.model.enrollPath, [])
        XCTAssertEqual(r.model.pairing.phase, .idle)

        _ = await found("join", rig: r)
        r.transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        _ = await r.model.enroll(EnrollTarget(apiBase: "https://10.42.0.66:8443/", code: "7KQ47MZ29TPH", pin: CertificateSamples.all[0].pin))
        XCTAssertTrue(r.model.enrolled)
        XCTAssertEqual(r.model.pairing.phase, .idle)
    }
}

/// Settings › Phones › PIN for new phones, behind Phones' own check.
@MainActor
final class PhonesPinTests: XCTestCase {
    private func opened(_ mode: String?) async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.model.phones.ownerCheck = { _ in .passed }
        r.model.phones.wait = { _ in }
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        if let mode { r.transport.answer("GET /v1/pairing", body: #"{"mode":"\#(mode)"}"#) }
        await r.model.phones.unlock()
        return r
    }

    private func type(_ r: ModelRig, _ pin: String) {
        for c in pin { r.model.phones.pinType(c) }
    }

    func testTheStatus() async {
        let set = await opened("join")
        XCTAssertEqual(set.model.phones.pin, .set)
        XCTAssertFalse(set.model.phones.codesOffered, "codes hidden once a PIN is set")
        XCTAssertNil(set.transport.requests.last?.headers["Authorization"], "the GET needs no token")
        XCTAssertEqual(set.connector.apis.last?.pin, ModelRig.credentials.pin, "over the enrolled key")

        let locked = await opened("locked")
        XCTAssertEqual(locked.model.phones.pin, .notSet)
        XCTAssertTrue(locked.model.phones.codesOffered)
        XCTAssertTrue(locked.model.phones.pinEditable)

        let older = ModelRig(enrolled: true)
        older.model.phones.ownerCheck = { _ in .passed }
        older.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        await older.model.phones.unlock()
        older.transport.answer("GET /v1/pairing", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await older.model.phones.readPin()
        XCTAssertEqual(older.model.phones.pin, .older)
        XCTAssertTrue(older.model.phones.codesOffered, "an older Link keeps its codes")
        XCTAssertFalse(older.model.phones.pinEditable)

        older.transport.answer("GET /v1/pairing", status: 403, fixture: "error_home_lan_only.json")
        await older.model.phones.readPin()
        XCTAssertEqual(older.model.phones.pin, .homeOnly)
        await older.model.phones.readPin()
        XCTAssertEqual(older.model.phones.pin, .unreachable)

        // Shut: nothing is read.
        older.model.phones.lock()
        let before = older.transport.requests.count
        await older.model.phones.readPin()
        XCTAssertEqual(older.transport.requests.count, before)
    }

    func testRetryAndPhoneNoticeRefreshPinWhileUnlocked() async {
        let r = await opened(nil)
        let phones = r.model.phones
        XCTAssertEqual(phones.pin, .unreachable)
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#)
        await phones.unlock()
        XCTAssertEqual(phones.pin, .notSet)
        XCTAssertTrue(phones.pinEditable)
        r.transport.answer("POST /v1/enrollment-codes", status: 201, fixture: "enrollment_code_response.json")
        phones.makeCode(name: "New phone")
        await phones.settle()
        XCTAssertNotNil(phones.code)
        r.transport.answer("GET /v1/devices", fixture: "devices_response.json")
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"join"}"#)
        phones.changed()
        await phones.settle()
        XCTAssertEqual(phones.pin, .set)
        XCTAssertFalse(phones.codesOffered)
        XCTAssertNil(phones.code)
        XCTAssertEqual(r.paths().filter { $0 == "GET /v1/pairing" }.count, 3)
    }

    func testDisabledDuringSetOrChangeClosesPinSheet() async {
        for mode in ["locked", "join"] {
            let r = await opened(mode)
            let phones = r.model.phones
            phones.startPinChange()
            if mode == "join" { type(r, "653921") }
            r.transport.answer("PUT /v1/pairing", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
            type(r, "131280131280")
            await phones.settle()
            XCTAssertNil(phones.pinChange)
            XCTAssertFalse(phones.pinEditable)
            XCTAssertEqual(phones.error, PhonesRules.paused)
            XCTAssertEqual(r.paths(), ["GET /v1/devices", "GET /v1/pairing", "PUT /v1/pairing"])
        }
    }

    /// Changing needs the current PIN, then the new one twice.
    func testChangingThePin() async throws {
        let r = await opened("join")
        r.model.phones.startPinChange()
        XCTAssertEqual(r.model.phones.pinChange, PinChangeState(step: .current, changing: true))
        type(r, "654321")
        XCTAssertEqual(r.model.phones.pinChange?.step, .new)
        type(r, "012345")
        XCTAssertEqual(r.model.phones.pinChange?.step, .again)
        type(r, "012344")
        XCTAssertEqual(r.model.phones.pinChange, PinChangeState(step: .new, changing: true, error: PairingText.noMatchNew))

        // A wrong current PIN: back to it, everything entered forgotten.
        r.transport.answer("PUT /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        type(r, "012345")
        type(r, "012345")
        XCTAssertEqual(r.model.phones.pinChange?.busy, true)
        await r.model.phones.settle()
        XCTAssertEqual(r.model.phones.pinChange, PinChangeState(step: .current, changing: true, error: PairingText.wrongCurrent))

        r.transport.answer("PUT /v1/pairing", status: 204)
        type(r, "65439")
        r.model.phones.pinDelete()
        XCTAssertEqual(r.model.phones.pinChange?.digits, 4)
        type(r, "21")
        type(r, "012345")
        type(r, "012345")
        await r.model.phones.settle()
        XCTAssertEqual(r.model.phones.pinChange, PinChangeState(step: .done, changing: true))
        let put = try XCTUnwrap(r.transport.requests.last)
        XCTAssertEqual(put.headers["Authorization"], "Bearer lnkd_test_token")
        try assertSameJSON(try XCTUnwrap(put.body), Data(#"{"pin":"012345","current_pin":"654321"}"#.utf8))
        XCTAssertEqual(r.model.phones.pin, .set)
        XCTAssertTrue(r.logs.all.contains("pairing pin changed"))
        XCTAssertFalse(r.logs.all.joined(separator: "\n").contains("012345") || r.logs.all.joined(separator: "\n").contains("654321"))
        r.model.phones.closePinChange()
        XCTAssertNil(r.model.phones.pinChange)
    }

    /// Setting the first PIN sends no current PIN; one set meanwhile on another phone is asked for.
    func testSettingThePin() async throws {
        let r = await opened("locked")
        r.model.phones.startPinChange()
        XCTAssertEqual(r.model.phones.pinChange, PinChangeState(step: .new, changing: false))
        r.transport.answer("PUT /v1/pairing", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"join"}"#)
        type(r, "246800")
        type(r, "246800")
        await r.model.phones.settle()
        XCTAssertEqual(r.model.phones.pinChange, PinChangeState(step: .current, changing: true, error: PairingText.setMeanwhile))
        XCTAssertEqual(r.model.phones.pin, .set)
        try assertSameJSON(try XCTUnwrap(r.transport.requests.first { $0.method == "PUT" }?.body), Data(#"{"pin":"246800"}"#.utf8))

        // Busy, then done: tried again once after a second.
        r.model.phones.closePinChange()
        r.transport.answer("GET /v1/pairing", body: #"{"mode":"locked"}"#)
        await r.model.phones.readPin()
        r.model.phones.startPinChange()
        r.transport.answer("PUT /v1/pairing", status: 429, body: #"{"error":{"code":"rate_limited","message":"x","retry_after_s":1}}"#)
        r.transport.answer("PUT /v1/pairing", status: 204)
        type(r, "135790")
        type(r, "135790")
        await r.model.phones.settle()
        XCTAssertEqual(r.model.phones.pinChange?.step, .done)
        XCTAssertEqual(r.model.phones.pinChange?.changing, false)
    }

    /// Phones locks (background, the phone locked): the sheet and its digits go.
    func testLockingForgetsTheSheet() async {
        let r = await opened("join")
        r.model.phones.startPinChange()
        type(r, "123")
        r.model.foreground(false)
        XCTAssertNil(r.model.phones.pinChange)
        XCTAssertEqual(r.model.phones.pin, .unknown)
        XCTAssertFalse(r.model.phones.unlocked)
        // Not offered while shut, nor for an older Link.
        r.model.phones.startPinChange()
        XCTAssertNil(r.model.phones.pinChange)
    }
}
