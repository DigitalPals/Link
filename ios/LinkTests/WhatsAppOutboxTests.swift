import Foundation
import LinkKit
import XCTest
@testable import Link

/// The WhatsApp outbox on disk: a send goes only once it is kept atomically, protected and
/// out of backups; a file that can't be read is never erased, a damaged one is set aside, and
/// a failed save leaves the file as it was. Made-up keys, numbers and texts.
final class FileWhatsAppOutboxTests: XCTestCase {
    private var directory: URL!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("link-wa-outbox-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDown() {
        try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)
        try? FileManager.default.removeItem(at: directory)
    }

    static func entry(_ i: Int, device: String = "0b6c3f8e-2a51-4c7e-9d10-5e4f3a2b1c0d") -> WhatsAppOutboxEntry {
        WhatsAppOutboxEntry(
            key: String(format: "00000000-0000-4000-8000-%012d", i), chatId: i.isMultiple(of: 2) ? "wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718" : nil,
            to: i.isMultiple(of: 2) ? nil : "+31612345678", text: "Made-up text \(i)", startedAt: Date(timeIntervalSince1970: 1_797_000_000),
            account: "2026-12-18T20:15:00Z", deviceId: device
        )
    }

    func testAMissingFileIsAnEmptyOutbox() {
        XCTAssertEqual(FileWhatsAppOutbox(directory: directory).load(), .entries([]))
    }

    func testRoundTripProtectedOutOfBackupsAndClear() throws {
        let outbox = FileWhatsAppOutbox(directory: directory)
        let entries = [Self.entry(1), Self.entry(2)]
        try outbox.save(entries)
        XCTAssertEqual(FileWhatsAppOutbox(directory: directory).load(), .entries(entries), "on disk, for the next launch")
        XCTAssertEqual(try outbox.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
        let attributes = try FileManager.default.attributesOfItem(atPath: outbox.file.path)
        if let protection = attributes[.protectionKey] as? FileProtectionType {
            XCTAssertEqual(protection, .completeUntilFirstUserAuthentication)
        }

        try outbox.save([Self.entry(3)])
        XCTAssertEqual(outbox.load(), .entries([Self.entry(3)]))
        XCTAssertEqual(try outbox.file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true, "set again after the atomic write")

        try outbox.save([])
        XCTAssertFalse(FileManager.default.fileExists(atPath: outbox.file.path), "nothing in doubt: no file")
        try outbox.save([Self.entry(4)])
        outbox.clear()
        XCTAssertFalse(FileManager.default.fileExists(atPath: outbox.file.path))
        XCTAssertEqual(outbox.load(), .entries([]))
    }

    /// A save that can't be written throws, and the file keeps what it held.
    func testAFailedSaveThrowsAndKeepsTheFile() throws {
        let outbox = FileWhatsAppOutbox(directory: directory)
        try outbox.save([Self.entry(1)])
        // The folder can't take a new file: the atomic write can't make its temporary file.
        try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: directory.path)
        XCTAssertThrowsError(try outbox.save([Self.entry(1), Self.entry(2)]))
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)
        XCTAssertEqual(FileWhatsAppOutbox(directory: directory).load(), .entries([Self.entry(1)]))
    }

    /// A file that can't be read now (here: something else at its path) is never taken for
    /// an empty outbox, and nothing replaces it.
    func testAnUnreadableFileIsLeftAlone() throws {
        let outbox = FileWhatsAppOutbox(directory: directory)
        try FileManager.default.createDirectory(at: outbox.file, withIntermediateDirectories: true)
        XCTAssertEqual(outbox.load(), .unreadable)
        XCTAssertThrowsError(try outbox.save([Self.entry(1)]))
        XCTAssertThrowsError(try outbox.save([]), "not removed either")
        var isDirectory: ObjCBool = false
        XCTAssertTrue(FileManager.default.fileExists(atPath: outbox.file.path, isDirectory: &isDirectory))
        XCTAssertTrue(isDirectory.boolValue, "left as it was")
    }

    /// A damaged file is set aside with every byte, not erased; sign-out clears it too.
    func testADamagedFileIsSetAsideNotErased() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let outbox = FileWhatsAppOutbox(directory: directory)
        let bytes = Data("[{\"key\":".utf8)
        try bytes.write(to: outbox.file)
        XCTAssertEqual(outbox.load(), .entries([]))
        XCTAssertEqual(try Data(contentsOf: outbox.damaged), bytes)
        XCTAssertFalse(FileManager.default.fileExists(atPath: outbox.file.path))
        try outbox.save([Self.entry(5)])
        XCTAssertEqual(outbox.load(), .entries([Self.entry(5)]))
        outbox.clear()
        XCTAssertFalse(FileManager.default.fileExists(atPath: outbox.damaged.path))
    }
}
