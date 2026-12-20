import Foundation
import LinkKit

/// One of the app's JSON files in `Application Support/Link` (recents, favourites, deleted
/// items): excluded from backups, readable from the first unlock on.
///
/// Cache files (`syncWrites: false`) return from `save` at once and write on a serial queue
/// in call order; `clear` always runs synchronously on that queue so sign-out never leaves
/// an old account's cache on disk. Files whose updates must survive an immediate app kill
/// (`deleted.json`, `syncWrites: true`) write synchronously on the queue. Until a write
/// fails, `load` answers with the value last saved, or nil after a `clear`, without
/// reading the file. A failed write (before the first unlock, a full disk) forgets that
/// value, so `load` reads what the file really holds. A file that can't be read isn't
/// remembered either: after the first unlock it reads again.
final class JSONFile<Value: Codable & Sendable>: @unchecked Sendable {
    let file: URL
    /// For the log line of a failed write ("recents cache").
    private let what: String
    private let syncWrites: Bool
    private let queue: DispatchQueue
    private let lock = NSLock()
    /// What `load` answers without reading: set by `save` and `clear`, and by a read that
    /// found the file. Nil: read the file.
    private var known: Value??
    /// Counts saves and clears: a failed write forgets `known` only if nothing came after it.
    private var writes = 0

    init(_ file: URL, what: String, syncWrites: Bool = false) {
        self.file = file
        self.what = what
        self.syncWrites = syncWrites
        queue = DispatchQueue(label: "nl.digitalpals.link.file.\(file.lastPathComponent)", qos: .userInitiated)
    }

    func load() -> Value? {
        lock.lock()
        defer { lock.unlock() }
        if let known { return known }
        guard let data = try? Data(contentsOf: file),
              let value = try? LinkJSON.decode(Value.self, from: data)
        else { return nil }
        known = .some(value)
        return value
    }

    func save(_ value: Value) {
        let n = remember(.some(value))
        let work = { [self] in
            do {
                let data = try LinkJSON.encode(value)
                try write(data)
            } catch {
                forget(after: n)
                Log.store.error("\(self.what, privacy: .public) not written: \(error.localizedDescription)")
            }
        }
        if syncWrites {
            queue.sync(execute: work)
        } else {
            queue.async(execute: work)
        }
    }

    func clear() {
        remember(.some(nil))
        queue.sync { [file] in
            try? FileManager.default.removeItem(at: file)
        }
    }

    /// Waits for the writes asked for so far (tests).
    func flush() {
        queue.sync {}
    }

    @discardableResult
    private func remember(_ value: Value??) -> Int {
        lock.lock()
        defer { lock.unlock() }
        writes += 1
        known = value
        return writes
    }

    private func forget(after n: Int) {
        lock.lock()
        defer { lock.unlock() }
        if writes == n { known = nil }
    }

    private func write(_ data: Data) throws {
        let directory = file.deletingLastPathComponent()
        do {
            try AppFiles.ensure(directory)
            try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            // The folder may have gone since it was made: make it again, once.
            AppFiles.forget(directory)
            try AppFiles.ensure(directory)
            try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        }
        // An atomic write replaces the file, so the flag is set again each time.
        try AppFiles.excludeFromBackup(file)
    }
}
