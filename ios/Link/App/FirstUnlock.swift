import Foundation

/// Has the phone been unlocked since it last started?
///
/// A VoIP push can launch Link after a restart, before the first unlock. Until then the
/// Keychain item (`AfterFirstUnlockThisDeviceOnly`), UserDefaults and every file of the
/// app are unreadable: they read as missing or empty, and writing them can lose what's
/// stored. `UIApplication.isProtectedDataAvailable` doesn't answer this (it is false
/// whenever the phone is locked), so a small marker file with the same protection as the
/// app's other files is the probe: readable means the first unlock has happened.
@MainActor
enum FirstUnlock {
    private static var passedOnce = false

    /// `Application Support/Link/.unlocked`.
    static var marker: URL { AppFiles.directory.appendingPathComponent(".unlocked") }

    /// True once the first unlock has happened (it stays true until the phone restarts,
    /// which ends the app too). `protectedDataAvailable` is
    /// `UIApplication.isProtectedDataAvailable`: true means unlocked right now.
    static func passed(protectedDataAvailable: Bool, marker: URL = marker) -> Bool {
        if passedOnce { return true }
        let ok = probe(protectedDataAvailable: protectedDataAvailable, marker: marker)
        if ok { passedOnce = true }
        return ok
    }

    static func probe(protectedDataAvailable: Bool, marker: URL) -> Bool {
        let exists = FileManager.default.fileExists(atPath: marker.path)
        if exists, (try? Data(contentsOf: marker)) != nil { return true }
        guard protectedDataAvailable || !exists else { return false }
        // Unlocked now, or no marker yet: write one. Before the first unlock the write fails.
        do {
            try FileManager.default.createDirectory(at: marker.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data("1".utf8).write(to: marker, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return true
        } catch {
            return protectedDataAvailable
        }
    }
}

/// Where Link keeps its files: `Application Support/Link`, excluded from backups.
enum AppFiles {
    static var directory: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Link", isDirectory: true)
    }

    /// Creates `directory` (excluded from backups) if needed; once per folder while the app
    /// runs (`forget` when it may have gone).
    static func ensure(_ directory: URL) throws {
        let path = directory.standardizedFileURL.path
        if ensured.contains(path) { return }
        if !FileManager.default.fileExists(atPath: directory.path) {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }
        try excludeFromBackup(directory)
        ensured.insert(path)
    }

    /// `directory` is checked again at its next `ensure`.
    static func forget(_ directory: URL) {
        ensured.remove(directory.standardizedFileURL.path)
    }

    /// The folders made and flagged since launch.
    private static let ensured = PathSet()

    private final class PathSet: @unchecked Sendable {
        private let lock = NSLock()
        private var paths: Set<String> = []

        func contains(_ path: String) -> Bool { lock.withLock { paths.contains(path) } }
        func insert(_ path: String) { lock.withLock { _ = paths.insert(path) } }
        func remove(_ path: String) { lock.withLock { _ = paths.remove(path) } }
    }

    static func excludeFromBackup(_ url: URL) throws {
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var target = url
        try target.setResourceValues(values)
    }
}
