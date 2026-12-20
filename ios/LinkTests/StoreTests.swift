import LinkKit
import Security
import XCTest
@testable import Link

enum Fixtures {
    static let callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"

    static let credentials = Credentials(
        apiBase: "https://10.42.0.40:8443/", pin: PinTests.pin, deviceId: "0b6c3f8e-2a51-4c7e-9d10-5e4f3a2b1c0d",
        deviceName: "iPhone Duo", enrolledAt: "2026-12-10T21:04:05Z", apiToken: "lnkd_test", sipUsername: "dev-0b6c3f8e",
        sipPassword: "pw", sipRealm: "link", sipPort: 5060, sipTransports: ["tcp", "udp"],
        pushKey: pushKey
    )

    /// The first caller vector's key (server/callsvc/contract/testdata/push_caller.json).
    static let pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    /// Callers sealed with `pushKey` for `callId` (push_caller.json).
    enum Caller {
        /// +31612345678
        static let mobile = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI"
        /// No number (withheld or unavailable).
        static let withheld = "UFFSU1RVVldYWVpbkic2dORQueZctj1lzeGD1c7dos-eT3v9ap2Hw8IMG5s"
        /// `mobile` with its last tag byte changed.
        static let tampered = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qM"
    }

    /// A VoIP push's payload as PushKit hands it over (JSON numbers as NSNumber).
    static func push(
        _ callId: String = callId, expiresIn: TimeInterval = 50, v: Int = 1, kind: String = "call.incoming", caller: String? = nil,
        screened: Bool = false
    ) -> [AnyHashable: Any] {
        let now = Date().timeIntervalSince1970
        let sealed = caller.map { #","caller":"\#($0)""# } ?? ""
        let flag = screened ? #","screened":true"# : ""
        let json = """
        {"v":\(v),"kind":"\(kind)","call_id":"\(callId)"\(sealed)\(flag),"expires_at":\(Int(now + expiresIn)),"sent_at_ms":\(Int64(now * 1000))}
        """
        return try! JSONSerialization.jsonObject(with: Data(json.utf8)) as! [AnyHashable: Any]
    }

    static func entry(_ i: Int) -> HistoryEntry {
        HistoryEntry(
            callId: String(format: "00000000-0000-4000-8000-%012d", i), direction: "inbound", outcome: "missed",
            endReason: "caller_cancelled", remote: RemoteParty(), startedAt: "2026-12-10T21:04:05Z", endedAt: "2026-12-10T21:04:25Z"
        )
    }
}

final class KeychainCredentialStoreTests: XCTestCase {
    private let store = KeychainCredentialStore(service: "nl.digitalpals.link.tests")

    override func setUp() { store.clear() }
    override func tearDown() { store.clear() }

    func testRoundTrip() throws {
        XCTAssertNil(try store.load())
        try store.save(Fixtures.credentials)
        XCTAssertEqual(try store.load(), Fixtures.credentials)
        XCTAssertEqual(try store.load()?.pushKey, Fixtures.pushKey, "the push key is in the same item, readable after the first unlock")

        var rotated = Fixtures.credentials
        rotated.apiToken = "lnkd_rotated"
        try store.save(rotated) // the update path
        XCTAssertEqual(try store.load(), rotated)

        store.clear()
        XCTAssertNil(try store.load())
    }

    func testItemIsAfterFirstUnlockThisDeviceOnly() throws {
        try store.save(Fixtures.credentials)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: store.service,
            kSecAttrAccount as String: store.account,
            kSecReturnAttributes as String: true,
        ]
        var out: CFTypeRef?
        XCTAssertEqual(SecItemCopyMatching(query as CFDictionary, &out), errSecSuccess)
        let attributes = try XCTUnwrap(out as? [String: Any])
        XCTAssertEqual(attributes[kSecAttrAccessible as String] as? String, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    }

    func testDescriptionHidesSecrets() {
        let text = "\(Fixtures.credentials)"
        XCTAssertFalse(text.contains("lnkd_test"))
        XCTAssertFalse(text.contains(Fixtures.pushKey))
        XCTAssertFalse(text.contains(Fixtures.credentials.sipPassword + ")"))
    }
}

final class FileFavouritesStoreTests: XCTestCase {
    private var directory: URL!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("link-favourites-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: directory) }

    func testRoundTripExcludesFromBackupAndClears() throws {
        let store = FileFavouritesStore(directory: directory)
        XCTAssertNil(store.load())
        let list = FavouritesResponse(numbers: ["+31612345678", "+31201234567", "1233"], version: 7)
        store.save(list)
        XCTAssertEqual(store.load(), list)
        store.flush()
        XCTAssertEqual(FileFavouritesStore(directory: directory).load(), list, "on disk")
        XCTAssertEqual(try store.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
        let text = String(decoding: try Data(contentsOf: store.file), as: UTF8.self)
        XCTAssertFalse(text.contains("name"), "numbers only")

        store.save(FavouritesResponse(numbers: [], version: 8))
        XCTAssertEqual(store.load(), FavouritesResponse(numbers: [], version: 8))
        store.flush()
        XCTAssertEqual(FileFavouritesStore(directory: directory).load(), FavouritesResponse(numbers: [], version: 8))
        XCTAssertEqual(try store.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)

        store.clear()
        XCTAssertNil(store.load())
        store.flush()
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.file.path))
    }

    func testDamagedFileReadsAsNothing() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let store = FileFavouritesStore(directory: directory)
        try Data("{".utf8).write(to: store.file)
        XCTAssertNil(store.load())
    }
}

final class FileDeletedStoreTests: XCTestCase {
    private var directory: URL!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("link-deleted-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: directory) }

    func testRoundTripExcludesFromBackupAndClears() throws {
        let store = FileDeletedStore(directory: directory)
        XCTAssertNil(store.load())
        var items = DeletedItems()
        items.pendingCalls = ["00000000-0000-4000-8000-000000000001"]
        items.hiddenMessages = ["00000000-0000-4000-8000-000000000002"]
        items.pendingConversations = [DeletedConversation(peer: "+31612345678", upTo: Date(timeIntervalSince1970: 1_797_000_000.25))]
        store.save(items)
        store.flush()
        XCTAssertEqual(FileDeletedStore(directory: directory).load(), items, "the cut-off keeps its fractions of a second")
        XCTAssertEqual(store.load(), items)
        XCTAssertEqual(try store.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)

        store.clear()
        XCTAssertNil(store.load())
        store.flush()
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.file.path))
    }

    func testDamagedFileReadsAsNothing() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let store = FileDeletedStore(directory: directory)
        try Data("{".utf8).write(to: store.file)
        XCTAssertNil(store.load())
    }
}

final class FileRecentsStoreTests: XCTestCase {
    private var directory: URL!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("link-recents-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: directory) }

    func testOfflineExpiryKeepsTheCallWithoutItsMessage() throws {
        let store = FileRecentsStore(directory: directory)
        var row = Fixtures.entry(7)
        row.transcript = "ready"
        row.contentExpiresAt = "2001-01-01T00:00:00Z"
        row.assistant = HistoryAssistant(answeredAt: row.startedAt, outcome: "message", message: AssistantMessage(reason: "Test note"))
        store.save(HistoryResponse(entries: [row]))
        let result = try XCTUnwrap(store.load()?.entries.first)
        XCTAssertEqual(result.callId, row.callId)
        XCTAssertNil(result.transcript)
        XCTAssertNil(result.assistant?.message)
        store.flush()
        XCTAssertFalse(try String(contentsOf: store.file, encoding: .utf8).contains("Test note"))
    }

    func testRoundTripCapsAndExcludesFromBackup() throws {
        let store = FileRecentsStore(directory: directory)
        XCTAssertNil(store.load())
        store.save(HistoryResponse(entries: (0..<250).map(Fixtures.entry), nextBefore: "x"))
        let loaded = try XCTUnwrap(store.load())
        XCTAssertEqual(loaded.entries.count, RecentsLimits.cached)
        XCTAssertEqual(loaded.entries.first, Fixtures.entry(0))
        XCTAssertNil(loaded.nextBefore)
        store.flush()
        XCTAssertEqual(FileRecentsStore(directory: directory).load(), loaded, "on disk")

        XCTAssertEqual(try store.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
        XCTAssertEqual(try directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)

        // A second write replaces the file (atomically) and keeps the flag.
        store.save(HistoryResponse(entries: [Fixtures.entry(7)]))
        XCTAssertEqual(store.load()?.entries, [Fixtures.entry(7)])
        store.flush()
        XCTAssertEqual(FileRecentsStore(directory: directory).load()?.entries, [Fixtures.entry(7)])
        XCTAssertEqual(try store.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)

        store.clear()
        XCTAssertNil(store.load())
        store.flush()
        XCTAssertNil(FileRecentsStore(directory: directory).load())
    }

    /// Writes happen in the order asked for: a clear right after a save leaves no file, and
    /// the last of several saves is what stays.
    func testWritesKeepTheirOrder() throws {
        let store = FileRecentsStore(directory: directory)
        store.save(HistoryResponse(entries: [Fixtures.entry(1)]))
        store.clear()
        XCTAssertNil(store.load())
        store.flush()
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.file.path))

        for i in 0..<20 { store.save(HistoryResponse(entries: [Fixtures.entry(i)])) }
        store.clear()
        store.save(HistoryResponse(entries: [Fixtures.entry(42)]))
        XCTAssertEqual(store.load()?.entries, [Fixtures.entry(42)])
        store.flush()
        XCTAssertEqual(FileRecentsStore(directory: directory).load()?.entries, [Fixtures.entry(42)])
    }

    /// A write that fails isn't remembered: the store answers with what the file holds.
    func testAFailedWriteReadsTheFileAgain() throws {
        // A file where the folder should be: nothing can be written inside it.
        try FileManager.default.createDirectory(at: directory.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data("x".utf8).write(to: directory)
        let store = FileRecentsStore(directory: directory)
        store.save(HistoryResponse(entries: [Fixtures.entry(3)]))
        store.flush()
        XCTAssertNil(store.load())
    }

    /// A file that couldn't be read (before the first unlock) is read again later.
    func testAMissingFileIsReadAgain() throws {
        let store = FileRecentsStore(directory: directory)
        XCTAssertNil(store.load())
        let other = FileRecentsStore(directory: directory)
        other.save(HistoryResponse(entries: [Fixtures.entry(5)]))
        other.flush()
        XCTAssertEqual(store.load()?.entries, [Fixtures.entry(5)])
    }

    func testDamagedFileReadsAsNothing() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let store = FileRecentsStore(directory: directory)
        try Data("{".utf8).write(to: store.file)
        XCTAssertNil(store.load())
    }
}

@MainActor
final class DefaultsLocalStateTests: XCTestCase {
    private let suite = "nl.digitalpals.link.tests"
    private var defaults: UserDefaults!

    override func setUp() async throws {
        defaults = UserDefaults(suiteName: suite)
        defaults.removePersistentDomain(forName: suite)
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suite)
    }

    func testRoundTripAndAccountClear() {
        let a = DefaultsLocalState(defaults: defaults)
        XCTAssertNil(a.recentsSeenUpTo)
        XCTAssertFalse(a.onboarded)
        XCTAssertEqual(a.dedupe, [:])
        XCTAssertEqual(a.smsReadUpTo, [:])
        XCTAssertNil(a.smsBaseline)
        XCTAssertFalse(a.pushKeyStale)

        let seen = Date(timeIntervalSince1970: 1_796_936_705)
        a.recentsSeenUpTo = seen
        a.lastSipCheckAt = seen.addingTimeInterval(10)
        a.onboarded = true
        a.signedOutByServer = true
        a.dedupe = ["\(Fixtures.callId)|call.incoming": seen]
        a.smsReadUpTo = ["+31612345678": seen, "Odido": seen.addingTimeInterval(-60)]
        a.smsBaseline = seen.addingTimeInterval(-3600)
        a.pushKeyStale = true

        let b = DefaultsLocalState(defaults: defaults)
        XCTAssertEqual(b.recentsSeenUpTo, seen)
        XCTAssertEqual(b.lastSipCheckAt, seen.addingTimeInterval(10))
        XCTAssertTrue(b.onboarded)
        XCTAssertTrue(b.signedOutByServer)
        XCTAssertEqual(b.dedupe, ["\(Fixtures.callId)|call.incoming": seen])
        XCTAssertEqual(b.smsReadUpTo, ["+31612345678": seen, "Odido": seen.addingTimeInterval(-60)])
        XCTAssertEqual(b.smsBaseline, seen.addingTimeInterval(-3600))
        XCTAssertTrue(b.pushKeyStale)

        b.clearAccountState()
        XCTAssertNil(b.recentsSeenUpTo)
        XCTAssertNil(b.lastSipCheckAt)
        XCTAssertFalse(b.onboarded)
        XCTAssertEqual(b.dedupe, [:])
        XCTAssertEqual(b.smsReadUpTo, [:])
        XCTAssertNil(b.smsBaseline)
        XCTAssertFalse(b.pushKeyStale)
        XCTAssertTrue(b.signedOutByServer, "survives to explain the sign-out")
    }

    /// Reply suggestions turned on while they went to Google Gemini stay off: the texts now go to
    /// OpenAI, so the person agrees again. The old choice goes at the next change or sign-out.
    func testGeminiRepliesChoiceNeedsNewConsent() {
        defaults.set(true, forKey: "link.whatsappSmartReplies")
        let a = DefaultsLocalState(defaults: defaults)
        XCTAssertFalse(a.whatsappSmartReplies, "agreed for Gemini, not for OpenAI")
        a.whatsappSmartReplies = true
        XCTAssertTrue(DefaultsLocalState(defaults: defaults).whatsappSmartReplies)
        XCTAssertNil(defaults.object(forKey: "link.whatsappSmartReplies"))
        defaults.set(true, forKey: "link.whatsappSmartReplies")
        a.clearAccountState()
        XCTAssertFalse(a.whatsappSmartReplies)
        XCTAssertNil(defaults.object(forKey: "link.whatsappSmartReplies"))
    }

    /// Before the first unlock nothing is written (UserDefaults reads as empty then).
    func testNoWritesBeforeFirstUnlock() {
        DefaultsLocalState(defaults: defaults).onboarded = true
        let locked = DefaultsLocalState(defaults: defaults, writable: { false })
        locked.onboarded = false
        locked.dedupe = [:]
        locked.clearAccountState()
        XCTAssertTrue(DefaultsLocalState(defaults: defaults).onboarded)
    }
}

@MainActor
final class FirstUnlockTests: XCTestCase {
    func testMarkerIsWrittenAndRead() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("link-unlock-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let marker = dir.appendingPathComponent(".unlocked")
        XCTAssertTrue(FirstUnlock.probe(protectedDataAvailable: true, marker: marker))
        XCTAssertTrue(FileManager.default.fileExists(atPath: marker.path))
        // Locked now, but the marker reads: the first unlock has happened.
        XCTAssertTrue(FirstUnlock.probe(protectedDataAvailable: false, marker: marker))
    }
}
