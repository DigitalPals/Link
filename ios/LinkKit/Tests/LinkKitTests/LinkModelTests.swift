import Foundation
import XCTest
@testable import LinkKit

final class FakeConnector: Connector, @unchecked Sendable {
    let transport: FakeTransport
    private let lock = NSLock()
    private var _apis: [(base: URL, pin: String)] = []
    private var _probes: [URL] = []
    var probeResult: Result<String, Error> = .success(CertificateSamples.all[0].pin)

    init(_ transport: FakeTransport) { self.transport = transport }

    var apis: [(base: URL, pin: String)] { lock.withLock { _apis } }
    var probes: [URL] { lock.withLock { _probes } }

    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI {
        lock.withLock { _apis.append((base, pin)) }
        return LinkAPI(baseURL: base, transport: transport, token: token)
    }

    func probePin(base: URL) async throws -> String {
        lock.withLock { _probes.append(base) }
        return try probeResult.get()
    }
}

@MainActor
final class FakeTokens: VoIPTokens {
    var token: String?
    var alert = AlertTokenState.off
    var environment: APNsEnvironment = .sandbox
    var onChange: (@MainActor (String?) -> Void)?
    var registered = 0
    var unregistered = 0
    var renewals = 0
    func unregister() { unregistered += 1 }
    func register() { registered += 1 }
    func renewAlertToken() { renewals += 1 }
}

/// An address book the test fills; the index is built when the test says so.
@MainActor
final class FakeContacts: ContactDirectory {
    var onChange: (@MainActor (ContactNames) -> Void)?
    var names = ContactNames.none
    var indexed = false
    var book: [ContactCard] = []
    var lookups: [String] = []
    var refreshes = 0
    var clears = 0
    /// Contact id → thumbnail data.
    var photos: [String: Data] = [:]

    func lookup(_ number: String) async -> ContactMatch? {
        lookups.append(number)
        return ContactNames(book).match(number)
    }
    /// The contacts a photo was asked for, in order.
    var thumbnails: [String] = []
    func thumbnail(contactId: String) async -> Data? {
        thumbnails.append(contactId)
        return photos[contactId]
    }
    /// The numbers a first name was asked for without the index.
    var givenNames: [String] = []
    func givenName(_ number: String) async -> String? {
        givenNames.append(number)
        return ContactNames(book).person(for: number)?.givenName
    }
    func refresh() { refreshes += 1 }
    func clear() {
        clears += 1
        names = .none
        indexed = false
        onChange?(.none)
    }

    /// The index was built from `book`.
    func build() {
        names = ContactNames(book)
        indexed = true
        onChange?(names)
    }
}

@MainActor
final class ModelRig {
    let transport = FakeTransport()
    let connector: FakeConnector
    let store: MemoryCredentialStore
    let local = MemoryLocalState()
    let cache = MemoryRecentsStore()
    let tokens = FakeTokens()
    let sip = FakeSip()
    let system = FakeSystem()
    let notices = FakeNotices()
    let clock = FakeClock()
    let contacts = FakeContacts()
    let favourites: MemoryFavouritesStore
    let deleted: MemoryDeletedStore
    let outbox: MemoryWhatsAppOutbox
    let logs = LogLines()
    let model: LinkModel

    /// The push key of enroll_response.json (and the first caller vector).
    static let pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    static let credentials = Credentials(
        apiBase: "https://10.42.0.40:8443/", pin: CertificateSamples.all[0].pin, deviceId: "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d",
        deviceName: "iPhone", enrolledAt: "2026-12-10T20:15:00Z", apiToken: "lnkd_test_token", sipUsername: "dev-9b1e",
        sipPassword: "pw-test", sipRealm: "link", sipPort: 5060, sipTransports: ["tcp", "udp"], pushKey: pushKey
    )

    /// - Parameter pushKey: false for a phone enrolled before push keys existed.
    init(
        enrolled: Bool = false, token: String? = "7c1d2e3f", locked: Bool = false, pushKey: Bool = true, favourites: FavouritesResponse? = nil,
        deleted: DeletedItems? = nil, history: HistoryResponse? = nil, outbox: [WhatsAppOutboxEntry] = []
    ) {
        connector = FakeConnector(transport)
        self.outbox = MemoryWhatsAppOutbox(outbox)
        self.favourites = MemoryFavouritesStore(favourites)
        self.deleted = MemoryDeletedStore(deleted)
        if let history { cache.save(history) }
        var stored = Self.credentials
        if !pushKey { stored.pushKey = nil }
        store = MemoryCredentialStore(enrolled ? stored : nil)
        store.locked = locked
        tokens.token = token
        model = LinkModel(
            store: store, local: local, cache: cache, tokens: tokens, connector: connector, sip: sip, system: system,
            notices: notices, clock: clock, contacts: contacts, favouritesStore: self.favourites, deletedStore: self.deleted,
            whatsappOutbox: self.outbox, discovery: FakeDiscovery(found: [DiscoveredService(host: "192.168.30.5", port: 8443)]),
            appVersion: "0.1.0 (2)",
            deviceName: { "iPhone" }, log: { [logs] in logs.add($0) }
        )
        system.engine = model.engine
    }

    func settle() async {
        for _ in 0..<3 {
            for _ in 0..<50 { await Task.yield() }
            await model.settle()
        }
    }

    func body(_ i: Int) throws -> [String: Any] {
        let r = transport.requests[i]
        return try XCTUnwrap(JSONSerialization.jsonObject(with: r.body ?? Data()) as? [String: Any])
    }

    func paths() -> [String] { transport.requests.map { "\($0.method) \($0.url.path)" } }

    func emptyHistory() { transport.answer("GET /v1/history", body: #"{"entries":[]}"#) }

    /// A refresh that registered push: the device, the recents, the inbox, the favourites and
    /// the settings each read once (at the same time, so in any order), and the registration sent once,
    /// after the device read that asked for it. Returns the registration's index.
    func assertRefreshRegistered(file: StaticString = #filePath, line: UInt = #line) throws -> Int {
        let paths = paths()
        XCTAssertEqual(
            paths.sorted(),
            [
                "GET /v1/devices/self", "GET /v1/favourites", "GET /v1/history", "GET /v1/settings", "GET /v1/sms/messages", "GET /v1/whatsapp/status",
                "PUT /v1/devices/self/push",
            ],
            file: file, line: line
        )
        let get = try XCTUnwrap(paths.firstIndex(of: "GET /v1/devices/self"), file: file, line: line)
        let put = try XCTUnwrap(paths.firstIndex(of: "PUT /v1/devices/self/push"), file: file, line: line)
        XCTAssertLessThan(get, put, "the registration follows the device it was read from", file: file, line: line)
        return put
    }
}

@MainActor
final class LinkModelTests: XCTestCase {
    let link = "link://enroll?v=1&api=https%3A%2F%2F10.42.0.40%3A8443&code=7KQ4-MZ2X-9TPH&pin=\(CertificateSamples.all[0].pin)"

    func testEnrollFromALink() async throws {
        let r = ModelRig()
        r.local.pushKeyStale = true // left from before (written before the sign-out could clear it)
        r.transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        r.emptyHistory()
        r.model.enrollFromLink(link)
        XCTAssertTrue(r.model.welcomeBusy)
        await r.settle()
        XCTAssertFalse(r.model.welcomeBusy)
        XCTAssertNil(r.model.welcomeError)
        XCTAssertTrue(r.model.enrolled)
        XCTAssertEqual(r.tokens.registered, 1)
        XCTAssertFalse(r.local.pushKeyStale, "a new push key")

        let sent = try r.body(0)
        XCTAssertEqual(sent["code"] as? String, "7KQ4MZ2X9TPH")
        XCTAssertEqual(sent["platform"] as? String, "ios")
        XCTAssertEqual(sent["device_name"] as? String, "iPhone")
        XCTAssertEqual(sent["app_version"] as? String, "0.1.0 (2)")
        XCTAssertEqual(sent["push"] as? [String: String], ["provider": "apns_voip", "token": "7c1d2e3f", "environment": "sandbox"])
        XCTAssertNil(r.transport.requests[0].headers["Authorization"])
        XCTAssertEqual(r.connector.apis.first?.pin, CertificateSamples.all[0].pin, "the link's pin is trusted from the first request")

        let saved = try XCTUnwrap(try r.store.load())
        XCTAssertEqual(saved.apiBase, "https://10.42.0.40:8443/")
        XCTAssertEqual(saved.pushKey, ModelRig.pushKey, "the push key is kept with the credentials")
        XCTAssertFalse(saved.description.contains(ModelRig.pushKey), "descriptions never show the push key")
        XCTAssertEqual(saved.deviceId, "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d")
        XCTAssertEqual(saved.apiToken, "lnkd_EXAMPLE_ONLY_not_a_real_device_api_token_00")
        XCTAssertEqual(saved.sipConfig.host, "10.42.0.40")
        XCTAssertEqual(saved.sipConfig.port, 5060)
        XCTAssertFalse(saved.description.contains("lnkd_"), "descriptions never show the token")
        XCTAssertFalse(saved.sipConfig.description.contains("EXAMPLE"), "or the SIP password")
        XCTAssertEqual(r.model.line.status, .ready)
        XCTAssertEqual(r.sip.checks, 1, "a SIP check right after enrolling")
        XCTAssertEqual(Array(r.paths().suffix(2)), ["GET /v1/history", "GET /v1/favourites"], "then the recents and the favourites")
        XCTAssertEqual(r.transport.requests.last?.headers["Authorization"], "Bearer lnkd_EXAMPLE_ONLY_not_a_real_device_api_token_00")
    }

    func testEnrollWithoutAPushTokenYetSendsItWhenItArrives() async throws {
        let r = ModelRig(token: nil)
        r.transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        r.emptyHistory()
        r.model.enrollFromLink(link)
        await r.settle()
        XCTAssertNil(try r.body(0)["push"] ?? nil)
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        r.tokens.token = "fresh"
        r.tokens.onChange?("fresh")
        await r.settle()
        let i = try XCTUnwrap(r.paths().firstIndex(of: "PUT /v1/devices/self/push"))
        XCTAssertEqual(try r.body(i)["token"] as? String, "fresh")
    }

    func testEnrollErrorsReadLikeTheDesign() async {
        let cases: [(String, (FakeTransport) -> Void)] = [
            ("That code didn't work. Codes work once and expire after 10 minutes. Make a new one on the server.",
             { $0.answer("POST /v1/enroll", status: 403, body: #"{"error":{"code":"enrollment_code_invalid","message":"x"}}"#) }),
            ("Too many tries. Try again in 2 minutes.",
             { $0.answer("POST /v1/enroll", status: 429, body: #"{"error":{"code":"rate_limited","message":"x","retry_after_s":120}}"#) }),
            ("The server already has 8 phones.",
             { $0.answer("POST /v1/enroll", status: 409, body: #"{"error":{"code":"device_limit_reached","message":"x"}}"#) }),
            (LinkModel.pinMismatch, { $0.fail("POST /v1/enroll", TransportError.pinMismatch) }),
            (LinkModel.unreachable, { $0.fail("POST /v1/enroll", TransportError.unreachable("down")) }),
        ]
        for (text, script) in cases {
            let r = ModelRig()
            script(r.transport)
            r.model.enrollFromLink(link)
            await r.settle()
            XCTAssertEqual(r.model.welcomeError, text)
            XCTAssertFalse(r.model.enrolled)
            XCTAssertNil(try? r.store.load())
        }
    }

    func testBadLinksAndEnrollingTwice() async {
        let r = ModelRig()
        r.model.enrollFromLink("https://example.com/enroll")
        XCTAssertEqual(r.model.welcomeError?.hasPrefix("This code can't be used:"), true)
        let e = ModelRig(enrolled: true)
        e.model.enrollFromLink(link)
        XCTAssertEqual(e.model.welcomeError, "This phone is already enrolled. Sign out first to enroll it again.")
        XCTAssertTrue(e.transport.requests.isEmpty)
    }

    func testManualEnrollmentShowsThePinBeforeSendingTheCode() async throws {
        let r = ModelRig()
        r.model.openEnterCode()
        XCTAssertEqual(r.model.page, .enterCode)

        r.model.setCode("short")
        r.model.connect()
        XCTAssertEqual(r.model.enterCode.error, LinkModel.badCode)
        r.model.setCode("7kq4-mz2x-9tph")
        r.model.setAddress("example.com")
        r.model.connect()
        XCTAssertEqual(r.model.enterCode.error, "Use the Link server's home or Tailscale address.")

        r.model.setAddress("10.42.0.40")
        r.model.connect()
        await r.settle()
        XCTAssertEqual(r.connector.probes.map(\.absoluteString), ["https://10.42.0.40:8443/"])
        XCTAssertTrue(r.transport.requests.isEmpty, "the code isn't sent before the pin is confirmed")
        XCTAssertEqual(r.model.enterCode.pinPrefix, Pins.displayPrefix(CertificateSamples.all[0].pin))

        r.model.pinDifferent()
        XCTAssertEqual(r.model.enterCode.error, LinkModel.pinMismatch)
        XCTAssertNil(r.model.enterCode.pinPrefix)
        r.model.pinMatches()
        await r.settle()
        XCTAssertTrue(r.transport.requests.isEmpty, "a refused pin can't be confirmed afterwards")

        r.model.connect()
        await r.settle()
        r.transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        r.emptyHistory()
        r.model.pinMatches()
        await r.settle()
        XCTAssertEqual(try r.body(0)["code"] as? String, "7KQ4MZ2X9TPH")
        XCTAssertEqual(r.connector.apis.first?.pin, CertificateSamples.all[0].pin)
        XCTAssertTrue(r.model.enrolled)
        XCTAssertEqual(r.model.page, .welcome)
        XCTAssertEqual(r.model.enterCode, EnterCodeState())

        let off = ModelRig()
        off.connector.probeResult = .failure(TransportError.unreachable("down"))
        off.model.setAddress("10.42.0.40")
        off.model.setCode("7KQ4MZ2X9TPH")
        off.model.connect()
        await off.settle()
        XCTAssertEqual(off.model.enterCode.error, LinkModel.unreachable)
        XCTAssertFalse(off.model.enterCode.busy)
    }

    func testRefreshReRegistersPushWhenTheEnvironmentChanged() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        r.emptyHistory()
        r.model.refresh()
        await r.settle()
        let put = try r.assertRefreshRegistered()
        XCTAssertEqual(try r.body(put)["environment"] as? String, "sandbox")
        XCTAssertEqual(r.model.line.status, .ready)
        XCTAssertTrue(r.model.recents.loaded)
    }

    /// The registration carries the app's version, so a new version registers once and the
    /// server then has it: a version that differs never registers again on every refresh.
    func testRefreshReRegistersPushForANewAppVersionOnlyOnce() async throws {
        let r = ModelRig(enrolled: true)
        r.tokens.environment = .production
        // The same alert token as the server's (device_view.json): only the version differs.
        r.tokens.alert = .token(ModelPushAndContactsTests.alertToken)
        let updated = String(decoding: try Repo.fixture("device_view.json"), as: UTF8.self)
            .replacingOccurrences(of: #""0.1.0 (1)""#, with: #""0.1.0 (2)""#)
        XCTAssertTrue(updated.contains(#""0.1.0 (2)""#))
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.transport.answer("PUT /v1/devices/self/push", body: updated)
        r.emptyHistory()
        r.model.refresh()
        await r.settle()
        let put = try r.assertRefreshRegistered()
        XCTAssertEqual(try r.body(put)["app_version"] as? String, "0.1.0 (2)")
        XCTAssertEqual(r.model.line.status, .ready)

        r.transport.answer("GET /v1/devices/self", body: updated)
        await r.model.refreshDevice()
        XCTAssertEqual(r.paths().last, "GET /v1/devices/self")
        XCTAssertEqual(r.paths().filter { $0 == "PUT /v1/devices/self/push" }.count, 1, "the server has this version now")
        XCTAssertEqual(r.model.line.status, .ready)
    }

    func testExternalEnrollLinkRequiresConfirmation() async {
        let r = ModelRig()
        r.model.requestEnrollFromExternalLink(link)
        XCTAssertNotNil(r.model.pendingEnrollLink)
        XCTAssertEqual(r.model.pendingEnrollLink?.host, "10.42.0.40")
        XCTAssertEqual(r.model.pendingEnrollLink?.pinPrefix, Pins.displayPrefix(CertificateSamples.all[0].pin))
        XCTAssertTrue(r.transport.requests.isEmpty, "must not contact the server before confirmation")

        r.model.dismissExternalEnroll()
        XCTAssertNil(r.model.pendingEnrollLink)
        XCTAssertTrue(r.transport.requests.isEmpty)

        r.model.requestEnrollFromExternalLink(link)
        r.transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        r.emptyHistory()
        r.model.confirmExternalEnroll()
        await r.settle()
        XCTAssertTrue(r.model.enrolled)
        XCTAssertNil(r.model.pendingEnrollLink)
    }

    func testPinMismatchSurfacesAndRecoversOnCheckConnection() async {
        let r = ModelRig(enrolled: true)
        r.tokens.environment = .production
        r.transport.fail("GET /v1/devices/self", TransportError.pinMismatch)
        await r.model.refreshDevice()
        XCTAssertEqual(r.model.line.status, .pinMismatch)
        XCTAssertTrue(r.model.line.pinMismatch)

        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        // device_view.json has an older app version: the phone registers again (with its version).
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        r.model.checkConnection()
        await r.settle()
        XCTAssertFalse(r.model.line.pinMismatch)
        XCTAssertEqual(r.model.line.status, .ready)
    }

    func testRefreshOfflinePausedAndPreservesDisabledOnServerError() async {
        let r = ModelRig(enrolled: true)
        r.transport.fail("GET /v1/devices/self", TransportError.unreachable("down"))
        await r.model.refreshDevice()
        XCTAssertEqual(r.model.line.status, .offline)
        r.transport.answer("GET /v1/devices/self", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        await r.model.refreshDevice()
        XCTAssertEqual(r.model.line.status, .paused)
        r.transport.answer("GET /v1/devices/self", status: 503, body: #"{"error":{"code":"service_unavailable","message":"x"}}"#)
        await r.model.refreshDevice()
        XCTAssertEqual(r.model.line.status, .paused, "unrelated 503 must not clear paused state")
    }

    func testRecentsArePagedCachedAndKeptOffline() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/history", fixture: "history_response.json")
        r.emptyHistory()
        await r.model.refreshRecents()
        XCTAssertEqual(r.transport.requests.count, 2)
        let second = try XCTUnwrap(URLComponents(url: r.transport.requests[1].url, resolvingAgainstBaseURL: false)?.queryItems)
        XCTAssertEqual(second.first { $0.name == "before" }?.value, "MTc5NjkzNTg2MjAwMC41YTZiN2M4ZC05ZTBmLTRhMWItOGMyZC0zZTRmNWE2YjdjOGQ")
        XCTAssertEqual(second.first { $0.name == "limit" }?.value, "100")
        XCTAssertEqual(r.model.recents.entries.count, 2)
        XCTAssertEqual(r.cache.load()?.entries.count, 2)
        XCTAssertEqual(r.model.recents.unseenMissed, 1)

        r.transport.fail("GET /v1/history", TransportError.unreachable("down"))
        await r.model.refreshRecents()
        XCTAssertTrue(r.model.recents.offline)
        XCTAssertEqual(r.model.recents.entries.count, 2, "the cached list stays")

        // A relaunch shows the cache at once.
        let again = LinkModel(
            store: r.store, local: r.local, cache: r.cache, tokens: r.tokens, connector: r.connector, sip: r.sip, system: r.system,
            notices: FakeNotices(), clock: r.clock, appVersion: "0.1.0 (2)", deviceName: { "iPhone" }
        )
        XCTAssertEqual(again.recents.entries.count, 2)
    }

    func testOpeningRecentsMarksMissedCallsSeen() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/history", fixture: "history_response.json")
        r.emptyHistory()
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recents.unseenMissed, 1)
        r.model.markRecentsSeen()
        XCTAssertEqual(r.model.recents.unseenMissed, 0)
        XCTAssertEqual(r.local.recentsSeenUpTo, date("2026-12-10T21:04:29Z"))
        XCTAssertEqual(r.notices.cleared, 1)
    }

    func testTheServerSigningThePhoneOutErasesItAndSaysSo() async {
        let r = ModelRig(enrolled: true)
        r.cache.save(HistoryResponse(entries: []))
        r.local.onboarded = true
        r.transport.answer("GET /v1/devices/self", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        await r.model.refreshDevice()
        XCTAssertFalse(r.model.enrolled)
        XCTAssertNil(try r.store.load())
        XCTAssertNil(r.cache.load())
        XCTAssertTrue(r.model.signedOutByServer)
        XCTAssertTrue(r.local.signedOutByServer)
        XCTAssertFalse(r.local.onboarded)
        XCTAssertEqual(r.tokens.unregistered, 1)
        r.model.acknowledgeServerSignOut()
        XCTAssertFalse(r.model.signedOutByServer)
        XCTAssertFalse(r.local.signedOutByServer)
    }

    func testSignOutRevokesFirstAndOfflineOffersThisPhoneOnly() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("DELETE /v1/devices/self", status: 204)
        r.model.askSignOut()
        r.model.signOut()
        XCTAssertEqual(r.model.dialog, .signOut(busy: true))
        r.model.dismissDialog()
        XCTAssertEqual(r.model.dialog, .signOut(busy: true), "can't be dismissed while busy")
        await r.settle()
        XCTAssertNil(r.model.dialog)
        XCTAssertFalse(r.model.enrolled)
        XCTAssertFalse(r.model.signedOutByServer)

        let off = ModelRig(enrolled: true)
        off.transport.fail("DELETE /v1/devices/self", TransportError.unreachable("down"))
        off.model.signOut()
        await off.settle()
        XCTAssertEqual(off.model.dialog, .offline(deviceId: ModelRig.credentials.deviceId))
        XCTAssertTrue(off.model.enrolled, "nothing changes until the person chooses")
        off.model.signOutHere()
        XCTAssertNil(off.model.dialog)
        XCTAssertFalse(off.model.enrolled)
        XCTAssertNil(try off.store.load())

        // Already revoked on the server (401): erased like a normal sign-out.
        let gone = ModelRig(enrolled: true)
        gone.transport.answer("DELETE /v1/devices/self", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        let result = await gone.model.revokeAndErase()
        XCTAssertEqual(result, .done)
        XCTAssertFalse(gone.model.enrolled)
    }

    func testALockedKeychainIsNotASignOut() async throws {
        let r = ModelRig(enrolled: true, locked: true)
        XCTAssertTrue(r.model.credentialsLocked)
        XCTAssertFalse(r.model.enrolled)
        XCTAssertFalse(r.model.signedOutByServer)
        // A push before the first unlock is still reported to CallKit, then ended.
        var done = false
        r.model.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(60), sentAt: nil))) { done = true }
        XCTAssertTrue(done)
        XCTAssertEqual(r.system.ended.map(\.reason), [.failed])
        // The phone was unlocked.
        r.store.locked = false
        r.model.loadCredentials()
        XCTAssertFalse(r.model.credentialsLocked)
        XCTAssertTrue(r.model.enrolled)
    }

    func testCheckConnectionChecksTheAPIThenSIP() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        r.model.checkConnection()
        XCTAssertTrue(r.model.checking)
        await r.settle()
        XCTAssertFalse(r.model.checking)
        XCTAssertEqual(r.sip.checks, 1)
        XCTAssertEqual(r.model.line.sipOk, true)
        XCTAssertEqual(r.model.line.sipCheckedAt, r.clock.now)
        XCTAssertEqual(r.local.lastSipCheckAt, r.clock.now)

        r.sip.accountOk = false
        let ok = await r.model.checkSip()
        XCTAssertFalse(ok)
        XCTAssertEqual(r.model.line.sipOk, false)
    }

    func testKeypadRefusalsShowUnderTheNumber() {
        let r = ModelRig(enrolled: true)
        r.model.setKeypad("112")
        r.model.call(r.model.keypadNumber)
        XCTAssertEqual(r.model.keypadError, NumberRefusal.emergency.message)
        r.model.setKeypad("1121")
        XCTAssertNil(r.model.keypadError)
    }

    func testOnboardingIsRemembered() {
        let r = ModelRig(enrolled: true)
        XCTAssertFalse(r.model.onboarded)
        r.model.finishOnboarding()
        XCTAssertTrue(r.local.onboarded)
    }
}
