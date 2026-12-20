import Foundation
import XCTest
@testable import LinkKit

/// The server's addresses (contract 3.1): its home network and Tailscale addresses, which the
/// phone learns from the server and picks from by itself. Made-up addresses only.
private enum A {
    /// The address ModelRig enrolled with.
    static let enrolled = "https://10.42.0.40:8443/"
    static let home = "https://10.42.0.66:8443/"
    static let tsIP = "https://100.101.102.103:8443/"
    static let tsName = "https://demo-pbx.tail1234.ts.net:8443/"
    /// What device_self_response.json and enroll_response.json list, as the app keeps it.
    static let fixtureList = [home, tsIP, tsName]
}

/// server/callsvc/contract/testdata/server_addresses.json: the same rule as Go's
/// `contract.NormalizeServerAddress` and Android's.
final class ServerAddressVectorTests: XCTestCase {
    private struct File: Decodable {
        struct Case: Decodable {
            var input: String
            var address: String?
            var kind: String?
        }
        var cases: [Case]
    }

    func testTheSharedVectors() throws {
        let file = try JSONDecoder().decode(File.self, from: try Repo.data("server/callsvc/contract/testdata/server_addresses.json"))
        XCTAssertGreaterThanOrEqual(file.cases.count, 20)
        for c in file.cases {
            let app = EnrollLink.normalizeApi(c.input)
            // The app writes the canonical form with a trailing slash.
            XCTAssertEqual(app.map { $0.hasSuffix("/") ? String($0.dropLast()) : "no slash: \($0)" }, c.address, c.input)
            XCTAssertEqual(app.map { ServerAddress.kind(of: $0).wire }, c.kind, c.input)
        }
    }
}

@MainActor
final class ServerAddressListRulesTests: XCTestCase {
    func testTheServersListAsKept() {
        XCTAssertEqual(
            ServerAddress.learned(["https://10.42.0.66:8443", "https://100.101.102.103:8443", "https://demo-pbx.tail1234.ts.net:8443"]),
            A.fixtureList
        )
        // Entries that aren't a home network or Tailscale address are ignored, each address once.
        XCTAssertEqual(
            ServerAddress.learned(["https://8.8.8.8:8443", "https://10.42.0.66:8443", "http://10.42.0.67:8443", "https://10.42.0.66:8443/", "https://link.example.com:8443"]),
            [A.home]
        )
        // Nothing usable: nil, so the list kept before stays.
        XCTAssertNil(ServerAddress.learned([]))
        XCTAssertNil(ServerAddress.learned(["https://8.8.8.8:8443", "https://10.42.0.66:8443/v1"]))
        // At most 8.
        let ten = (1...10).map { "https://10.42.0.\($0):8443" }
        XCTAssertEqual(ServerAddress.learned(ten), ten.prefix(8).map { $0 + "/" })
    }

    func testKnownAddresses() {
        XCTAssertEqual(ServerAddress.known(inUse: A.enrolled, server: [A.home, A.enrolled, A.tsIP], previous: A.tsName), [A.enrolled, A.home, A.tsIP, A.tsName])
        XCTAssertEqual(ServerAddress.known(inUse: A.enrolled, server: [], previous: nil), [A.enrolled])
        XCTAssertEqual(ServerAddress.known(inUse: A.enrolled, server: [A.enrolled], previous: A.enrolled), [A.enrolled])

        var c = ModelRig.credentials
        XCTAssertEqual(c.knownApiBases, [A.enrolled])
        c.serverAddresses = [A.home, A.tsIP]
        c.previousApiBase = A.tsName
        XCTAssertEqual(c.knownApiBases, [A.enrolled, A.home, A.tsIP, A.tsName])
    }

    func testOrderOnTheHomeNetworkAndAway() {
        // In use: the Tailscale name; the server lists home, Tailscale IP, Tailscale name.
        let known = ServerAddress.known(inUse: A.tsName, server: A.fixtureList, previous: A.enrolled)
        XCTAssertEqual(ServerAddress.order(known, onHomeNetwork: true), [A.home, A.enrolled, A.tsName, A.tsIP])
        XCTAssertEqual(ServerAddress.order(known, onHomeNetwork: false), [A.tsName, A.tsIP, A.home, A.enrolled])
    }

    func testWithinAKindTheAddressInUseFirstThenTheServersOrderThenTheRest() {
        let known = ServerAddress.known(inUse: A.home, server: [A.enrolled, A.tsIP, A.home], previous: "https://10.42.0.41:8443/")
        XCTAssertEqual(ServerAddress.order(known, onHomeNetwork: true), [A.home, A.enrolled, "https://10.42.0.41:8443/", A.tsIP])
        XCTAssertEqual(ServerAddress.order(known, onHomeNetwork: false), [A.tsIP, A.home, A.enrolled, "https://10.42.0.41:8443/"])
    }

    func testTheHomeNetwork() {
        let local = LocalAddress(ip: "10.42.1.4", prefix: 23)
        let other = LocalAddress(ip: "192.168.1.20", prefix: 24)
        XCTAssertTrue(ServerAddress.onHomeNetwork([LocalInterface(kind: .wifi, ipv4: [local])], known: [A.tsName, A.home]))
        XCTAssertTrue(ServerAddress.onHomeNetwork([LocalInterface(kind: .wired, ipv4: [other])], known: ["https://192.168.1.4:8443/"]))
        XCTAssertFalse(ServerAddress.onHomeNetwork([LocalInterface(kind: .other, ipv4: [local])], known: [A.home]))
        XCTAssertFalse(ServerAddress.onHomeNetwork([LocalInterface(kind: .cellular, ipv4: [local])], known: [A.home]))
        XCTAssertFalse(ServerAddress.onHomeNetwork([LocalInterface(kind: .wifi, ipv4: [other])], known: [A.home]))
        XCTAssertFalse(ServerAddress.onHomeNetwork([], known: [A.home]))
    }

    func testTheAutomaticLine() {
        XCTAssertEqual(AddressText.automatic, "Link picks the home network or Tailscale address by itself.")
    }
}

/// Checking the addresses in order with `GET /v1/health`, trusting only the enrolled pin.
@MainActor
final class ServerChooserTests: XCTestCase {
    let transport = FakeTransport()
    lazy var connector = FakeConnector(transport)
    let pin = ModelRig.credentials.pin

    func testTheFirstThatAnswersWins() async {
        transport.fail("GET /v1/health", TransportError.unreachable("timed out"), host: "100.101.102.103")
        transport.answer("GET /v1/health", fixture: "health.json", host: "demo-pbx.tail1234.ts.net")
        transport.answer("GET /v1/health", fixture: "health.json", host: "10.42.0.66")
        let choice = await ServerChooser.choose([A.tsIP, A.tsName, A.home], pin: pin, connector: connector)
        XCTAssertEqual(choice, .answered(A.tsName))
        XCTAssertEqual(transport.requests.map(\.url.absoluteString), [A.tsIP + "v1/health", A.tsName + "v1/health"], "the home address isn't tried")
        XCTAssertTrue(transport.requests.allSatisfy { $0.timeout == ServerChooser.timeout && $0.headers["Authorization"] == nil }, "short, without the token")
        XCTAssertEqual(ServerChooser.timeout, 2)
        XCTAssertEqual(connector.apis.map(\.pin), [pin, pin], "pinned to the enrolled key at every address")
    }

    /// Any answer through the pinned connection is the server, also one that says it's unwell.
    func testAnAnswerWithAnErrorStillCounts() async {
        transport.answer("GET /v1/health", status: 503, body: #"{"error":{"code":"unavailable","message":"x"}}"#, host: "100.101.102.103")
        let choice = await ServerChooser.choose([A.tsIP, A.home], pin: pin, connector: connector)
        XCTAssertEqual(choice, .answered(A.tsIP))
    }

    func testAPinMismatchStopsTheSearch() async {
        transport.fail("GET /v1/health", TransportError.pinMismatch, host: "100.101.102.103")
        transport.answer("GET /v1/health", fixture: "health.json", host: "demo-pbx.tail1234.ts.net")
        let choice = await ServerChooser.choose([A.tsIP, A.tsName], pin: pin, connector: connector)
        XCTAssertEqual(choice, .pinMismatch(A.tsIP))
        XCTAssertEqual(transport.requests.count, 1, "never another address after another key")
    }

    func testNoneAnswers() async {
        let choice = await ServerChooser.choose([A.tsIP, A.tsName, A.home], pin: pin, connector: connector)
        XCTAssertEqual(choice, .noneAnswered)
        XCTAssertEqual(transport.requests.count, 3)
    }
}

/// The stored account keeps the server's list (contract 3.1, "The app rule").
@MainActor
final class ServerAddressListModelTests: XCTestCase {
    func testOldStoredDataLoadsUnchangedAndNothingNewIsWrittenWithoutAList() throws {
        let c = try JSONDecoder().decode(Credentials.self, from: Data(ServerAddressRulesTests.savedBefore.utf8))
        XCTAssertNil(c.serverAddresses)
        XCTAssertEqual(c, ModelRig.credentials)
        XCTAssertFalse(String(decoding: try JSONEncoder().encode(ModelRig.credentials), as: UTF8.self).contains("serverAddresses"))
        var listed = ModelRig.credentials
        listed.serverAddresses = A.fixtureList
        XCTAssertEqual(try JSONDecoder().decode(Credentials.self, from: try JSONEncoder().encode(listed)), listed)
    }

    func testEnrollmentKeepsTheServersAddresses() async throws {
        let r = ModelRig()
        r.transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        r.emptyHistory()
        r.model.enrollFromLink("link://enroll?v=1&api=https%3A%2F%2F10.42.0.40%3A8443&code=7KQ4-MZ2X-9TPH&pin=\(ModelRig.credentials.pin)")
        await r.settle()
        let saved = try XCTUnwrap(try r.store.load())
        XCTAssertEqual(saved.apiBase, A.enrolled)
        XCTAssertEqual(saved.serverAddresses, A.fixtureList)
        XCTAssertEqual(saved.knownApiBases, [A.enrolled] + A.fixtureList)
    }

    func testEveryDeviceReadReplacesTheList() async throws {
        let r = ModelRig(enrolled: true)
        var before = ModelRig.credentials
        before.serverAddresses = ["https://10.42.0.99:8443/"]
        try r.store.save(before)
        r.model.loadCredentials()

        // The whole list replaces the one before.
        r.transport.answer("GET /v1/devices/self", fixture: "device_self_response.json")
        await r.model.refreshDevice()
        XCTAssertEqual(try r.store.load()?.serverAddresses, A.fixtureList)
        XCTAssertEqual(r.model.credentials?.serverAddresses, A.fixtureList)

        // Missing (an older server) or empty: the list stays.
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        await r.model.refreshDevice()
        XCTAssertEqual(try r.store.load()?.serverAddresses, A.fixtureList)
        r.transport.answer("GET /v1/devices/self", body: try device(["server_addresses": []]))
        await r.model.refreshDevice()
        XCTAssertEqual(try r.store.load()?.serverAddresses, A.fixtureList)
        // Only unusable entries: the list stays; some: they're ignored.
        r.transport.answer("GET /v1/devices/self", body: try device(["server_addresses": ["https://8.8.8.8:8443"]]))
        await r.model.refreshDevice()
        XCTAssertEqual(try r.store.load()?.serverAddresses, A.fixtureList)
        r.transport.answer("GET /v1/devices/self", body: try device(["server_addresses": ["https://8.8.8.8:8443", "https://100.101.102.103:8443"]]))
        await r.model.refreshDevice()
        XCTAssertEqual(try r.store.load()?.serverAddresses, [A.tsIP])
        XCTAssertEqual(r.model.credentials?.apiBase, A.enrolled, "learning a list never switches by itself")
        XCTAssertEqual(r.model.credentials?.pin, ModelRig.credentials.pin)
    }

    /// The address checked and chosen in Settings › Server address is known, and the server's
    /// list read there is kept.
    func testTheManualSwitchCountsAsKnown() async throws {
        let r = ModelRig(enrolled: true)
        r.model.openAddressChange()
        r.model.setAddressInput("100.101.102.104")
        r.transport.answer("GET /v1/health", fixture: "health.json")
        r.model.checkAddress()
        await r.settle()
        r.transport.answer("GET /v1/devices/self", fixture: "device_self_response.json")
        r.model.confirmAddress()
        await r.settle()
        let saved = try XCTUnwrap(try r.store.load())
        XCTAssertEqual(saved.apiBase, "https://100.101.102.104:8443/")
        XCTAssertEqual(saved.serverAddresses, A.fixtureList)
        XCTAssertEqual(saved.knownApiBases, ["https://100.101.102.104:8443/"] + A.fixtureList + [A.enrolled])
    }

    private func device(_ change: [String: Any]) throws -> String {
        var json = try XCTUnwrap(try JSONSerialization.jsonObject(with: try Repo.fixture("device_view.json")) as? [String: Any])
        for (k, v) in change { json[k] = v }
        return String(decoding: try JSONSerialization.data(withJSONObject: json), as: UTF8.self)
    }
}

/// Link picks the address by itself: when, which, and never during a call.
@MainActor
final class ServerAddressAutoTests: XCTestCase {
    /// Enrolled at 10.42.0.40 (in use), the server lists it, its Tailscale address and name.
    private func rig(inUse: String = A.enrolled, previous: String? = nil, home: Bool = false) throws -> ModelRig {
        let r = ModelRig(enrolled: true)
        var c = ModelRig.credentials
        c.apiBase = inUse
        c.previousApiBase = previous
        c.serverAddresses = [A.enrolled, A.tsIP, A.tsName]
        try r.store.save(c)
        r.model.loadCredentials()
        r.model.onHomeNetwork = { _ in home }
        return r
    }

    private func healthHosts(_ r: ModelRig) -> [String] {
        r.transport.requests.filter { $0.url.path == "/v1/health" }.compactMap(\.url.host)
    }

    private func advance(_ r: ModelRig, _ seconds: TimeInterval) async {
        let end = r.clock.now.addingTimeInterval(seconds)
        while r.clock.fireNext(until: end) { await r.settle() }
        r.clock.now = max(r.clock.now, end)
        await r.settle()
    }

    // MARK: Which

    func testAwayFromHomeTheTailscaleAddressIsChosenAtForeground() async throws {
        let r = try rig()
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        r.model.foreground(true)
        await r.settle()
        XCTAssertEqual(healthHosts(r), ["100.101.102.103"], "Tailscale first away from home")
        let saved = try XCTUnwrap(try r.store.load())
        XCTAssertEqual(saved.apiBase, A.tsIP)
        XCTAssertEqual(saved.previousApiBase, A.enrolled)
        XCTAssertEqual(saved.serverAddresses, [A.enrolled, A.tsIP, A.tsName], "the list is kept")
        XCTAssertEqual(saved.pin, ModelRig.credentials.pin)
        XCTAssertEqual(r.model.credentials, saved)
        XCTAssertEqual(r.model.backend()?.sip.host, "100.101.102.103", "calls follow the address")
        // The refresh after it goes to the chosen address.
        let device = try XCTUnwrap(r.transport.requests.first { $0.url.path == "/v1/devices/self" })
        XCTAssertEqual(device.url.host, "100.101.102.103")
        XCTAssertTrue(r.logs.all.contains("server address chosen (tailscale)"))
        XCTAssertFalse(r.logs.all.contains { $0.contains("100.101") || $0.contains("lnkd_") }, "no address or token in the log")
    }

    func testAtHomeTheHomeAddressIsChosen() async throws {
        let r = try rig(inUse: A.tsIP, home: true)
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "10.42.0.40")
        r.model.foreground(true)
        await r.settle()
        XCTAssertEqual(healthHosts(r), ["10.42.0.40"])
        XCTAssertEqual(try r.store.load()?.apiBase, A.enrolled)
        XCTAssertEqual(try r.store.load()?.previousApiBase, A.tsIP)
        XCTAssertTrue(r.logs.all.contains("server address chosen (home network)"))
    }

    func testTheAddressInUseAnsweringKeepsIt() async throws {
        let r = try rig(home: true)
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "10.42.0.40")
        let stored = try r.store.load()
        r.model.foreground(true)
        await r.settle()
        XCTAssertEqual(healthHosts(r), ["10.42.0.40"])
        XCTAssertEqual(try r.store.load(), stored, "nothing saved")
    }

    func testAPinMismatchStopsTheSearchAndIsReported() async throws {
        let r = try rig()
        let stored = try r.store.load()
        r.transport.fail("GET /v1/health", TransportError.pinMismatch, host: "100.101.102.103")
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "demo-pbx.tail1234.ts.net")
        let changed = await r.model.chooseServer(.foreground)
        XCTAssertFalse(changed)
        XCTAssertEqual(healthHosts(r), ["100.101.102.103"], "never another address after another key")
        XCTAssertEqual(try r.store.load(), stored)
        // As any other key: "This isn't your Link server."
        XCTAssertTrue(r.model.line.pinMismatch)
        XCTAssertEqual(r.model.line.reachable, false)
        XCTAssertTrue(r.logs.all.contains("server address: another key at the tailscale address; kept"))
    }

    func testWhenNoneAnswersTheAddressStays() async throws {
        let r = try rig()
        let stored = try r.store.load()
        r.model.foreground(true)
        await r.settle()
        XCTAssertEqual(Set(healthHosts(r)), ["100.101.102.103", "demo-pbx.tail1234.ts.net", "10.42.0.40"])
        XCTAssertEqual(try r.store.load(), stored)
        XCTAssertEqual(r.model.credentials?.apiBase, A.enrolled)
        XCTAssertFalse(r.model.line.pinMismatch)
    }

    /// One known address (an older server, never switched): nothing to choose, nothing sent.
    func testOneKnownAddressSendsNoCheck() async {
        let r = ModelRig(enrolled: true)
        r.model.foreground(true)
        r.model.networkChanged()
        await advance(r, 2)
        XCTAssertTrue(healthHosts(r).isEmpty)
    }

    // MARK: When

    /// Network changes are taken together (about a second) and check once.
    func testNetworkChangesAreDebounced() async throws {
        let r = try rig()
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        r.model.networkChanged()
        await advance(r, 0.5)
        r.model.networkChanged()
        await advance(r, 0.5)
        r.model.networkChanged()
        XCTAssertTrue(healthHosts(r).isEmpty, "not before the network settles")
        await advance(r, 1.5)
        XCTAssertEqual(healthHosts(r), ["100.101.102.103"])
        XCTAssertEqual(try r.store.load()?.apiBase, A.tsIP)
    }

    /// Triggers while a choice is on its way wait for it: one round of checks.
    func testConcurrentTriggersCoalesce() async throws {
        let r = try rig()
        let gate = Gate()
        r.transport.hold("GET /v1/health", until: gate)
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        async let a = r.model.chooseServer(.foreground)
        async let b = r.model.chooseServer(.unreachable)
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        let (x, y) = await (a, b)
        XCTAssertTrue(x)
        XCTAssertTrue(y)
        await r.settle()
        XCTAssertEqual(healthHosts(r), ["100.101.102.103"])
    }

    /// The address in use can't be reached: Link chooses again.
    func testARequestThatCantReachTheAddressChoosesAgain() async throws {
        let r = try rig()
        r.transport.fail("GET /v1/devices/self", TransportError.unreachable("down"), host: "10.42.0.40")
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        r.transport.answer("GET /v1/devices/self", fixture: "device_self_response.json", host: "100.101.102.103")
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json", host: "100.101.102.103")
        await r.model.refreshDevice()
        await r.settle()
        XCTAssertEqual(try r.store.load()?.apiBase, A.tsIP)
        XCTAssertEqual(r.model.line.reachable, true, "read again at the new address")
        XCTAssertEqual(try r.store.load()?.serverAddresses, A.fixtureList, "and its list learned there")
    }

    func testTheEventStreamFailingChoosesAgainAndMoves() async throws {
        let r = try rig()
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        r.transport.failStream(TransportError.unreachable("down"))
        r.transport.stream(lines: [], open: true)
        r.model.engine.setForeground(true)
        await r.settle()
        XCTAssertEqual(try r.store.load()?.apiBase, A.tsIP)
        let streams = r.transport.requests.filter { $0.url.path == "/v1/events" }.compactMap(\.url.host)
        XCTAssertEqual(streams, ["10.42.0.40", "100.101.102.103"])
    }

    /// Failures in a row don't check again and again: once in a while.
    func testFailuresDontCheckOverAndOver() async throws {
        let r = try rig()
        await r.model.chooseServer(.unreachable)
        let first = healthHosts(r).count
        XCTAssertEqual(first, 3)
        await r.model.chooseServer(.unreachable)
        XCTAssertEqual(healthHosts(r).count, first, "not again so soon")
        r.clock.now = r.clock.now.addingTimeInterval(LinkModel.unreachableRecheck + 1)
        await r.model.chooseServer(.unreachable)
        XCTAssertEqual(healthHosts(r).count, 2 * first)
    }

    // MARK: Calls

    /// Not during a call: Link chooses again when it ends.
    func testNoSwitchDuringALiveCallThenChoosesWhenItEnds() async throws {
        let r = try rig()
        let push = VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: nil)
        r.model.engine.receivePush(.ok(push)) {}
        r.transport.answer("POST /v1/calls/\(Views.id)/answer", body: String(decoding: try LinkJSON.encode(Views.answer()), as: UTF8.self))
        let answered = await r.model.engine.performAnswer(push.uuid)
        XCTAssertTrue(answered)
        XCTAssertEqual(r.model.engine.call?.phase, .answering)
        XCTAssertFalse(r.model.engine.serverMayMove, "the join leg is on its way to the address in use")
        await r.settle()
        // The ring's stream couldn't reach the server: that was checked while it rang.
        let checkedWhileRinging = healthHosts(r).count

        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        r.model.networkChanged()
        await advance(r, 1.5)
        await r.model.chooseServer(.unreachable)
        await r.model.chooseServer(.foreground)
        XCTAssertEqual(healthHosts(r).count, checkedWhileRinging, "nothing checked during the call")
        XCTAssertEqual(try r.store.load()?.apiBase, A.enrolled)

        r.model.engine.performEnd(push.uuid)
        await advance(r, CallEngine.hangupGuard + CallEngine.endShown + 1)
        XCTAssertNil(r.model.engine.call)
        XCTAssertEqual(Array(healthHosts(r).dropFirst(checkedWhileRinging)), ["100.101.102.103"], "chosen once the call ended")
        XCTAssertEqual(try r.store.load()?.apiBase, A.tsIP)
    }

    /// A VoIP push rang the phone away from home while Link still used the home address: the
    /// answer can't reach it, Link chooses the Tailscale address and answers there once more.
    /// The join goes to the same host.
    func testAnAnswerThatCantReachTheServerIsTriedOnceAtTheNewAddress() async throws {
        let r = try rig()
        let push = VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: nil)
        r.model.engine.receivePush(.ok(push)) {}
        XCTAssertEqual(r.model.engine.call?.phase, .ringing)
        r.transport.fail("POST /v1/calls/\(Views.id)/answer", TransportError.unreachable("down"), host: "10.42.0.40")
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        r.transport.answer("POST /v1/calls/\(Views.id)/answer", body: String(decoding: try LinkJSON.encode(Views.answer()), as: UTF8.self), host: "100.101.102.103")
        let answered = await r.model.engine.performAnswer(push.uuid)
        XCTAssertTrue(answered)
        let answers = r.transport.requests.filter { $0.url.path.hasSuffix("/answer") }.compactMap(\.url.host)
        XCTAssertEqual(answers, ["10.42.0.40", "100.101.102.103"], "once more, at the new address")
        XCTAssertEqual(r.sip.joins.last?.config.host, "100.101.102.103")
        XCTAssertEqual(try r.store.load()?.apiBase, A.tsIP)
    }

    /// Nothing else answers: the answer gives up as before, after its two tries.
    func testAnAnswerWithNoOtherAddressGivesUpAsBefore() async throws {
        let r = try rig()
        let push = VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: nil)
        r.model.engine.receivePush(.ok(push)) {}
        r.transport.fail("POST /v1/calls/\(Views.id)/answer", TransportError.unreachable("down"))
        r.transport.fail("POST /v1/calls/\(Views.id)/answer", TransportError.unreachable("down"))
        let answered = await r.model.engine.performAnswer(push.uuid)
        XCTAssertFalse(answered)
        XCTAssertEqual(r.transport.requests.filter { $0.url.path.hasSuffix("/answer") }.compactMap(\.url.host), ["10.42.0.40", "10.42.0.40"])
        XCTAssertEqual(r.model.engine.call?.end?.title, "Couldn't answer")
        XCTAssertEqual(try r.store.load()?.apiBase, A.enrolled)
    }

    func testSignedOutWhileChoosingSavesNothing() async throws {
        let r = try rig()
        let gate = Gate()
        r.transport.hold("GET /v1/health", until: gate)
        r.transport.answer("GET /v1/health", fixture: "health.json", host: "100.101.102.103")
        let choosing = Task { await r.model.chooseServer(.foreground) }
        for _ in 0..<50 { await Task.yield() }
        r.model.signOutHere()
        gate.release()
        let changed = await choosing.value
        XCTAssertFalse(changed)
        XCTAssertNil(try r.store.load())
    }
}
