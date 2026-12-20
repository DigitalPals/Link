import Foundation
import LinkKit

/// WhatsApp sends whose outcome isn't known yet (`WhatsAppOutboxEntry`: the key, the chat or
/// number, the text), as JSON in `Application Support/Link/whatsapp-outbox.json`, so a send
/// cut off by the app ending is asked about (never sent again) at the next launch. Never
/// logged.
///
/// A send goes only once `save` returned: the file was replaced atomically, with its data
/// protection (readable from the first unlock on), flagged out of backups, and read back as
/// written. When any of that fails `save` throws and the file holds what it held before.
/// A file that can't be read (before the first unlock, a read error) is `.unreadable` and
/// left alone; a damaged one is set aside as `whatsapp-outbox.damaged.json`, never erased,
/// until sign-out or unlink clear both.
final class FileWhatsAppOutbox: WhatsAppOutbox, @unchecked Sendable {
    let file: URL
    /// Where a file that isn't the outbox's JSON is set aside.
    var damaged: URL { file.deletingLastPathComponent().appendingPathComponent("whatsapp-outbox.damaged.json") }
    private let lock = NSLock()
    private static let protection: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]

    init(directory: URL = AppFiles.directory) {
        file = directory.appendingPathComponent("whatsapp-outbox.json")
    }

    func load() -> WhatsAppOutboxContents {
        lock.withLock {
            let data: Data
            do {
                data = try Data(contentsOf: file)
            } catch {
                if Self.missing(error) { return .entries([]) }
                Log.store.error("whatsapp outbox not readable now")
                return .unreadable
            }
            if let entries = try? LinkJSON.decode([WhatsAppOutboxEntry].self, from: data) { return .entries(entries) }
            // Not the outbox's JSON: set aside as it is, so nothing in it is lost, and the
            // outbox starts empty.
            do {
                if FileManager.default.fileExists(atPath: damaged.path) { try FileManager.default.removeItem(at: damaged) }
                try FileManager.default.moveItem(at: file, to: damaged)
                try? AppFiles.excludeFromBackup(damaged)
                Log.store.error("whatsapp outbox damaged; set aside")
                return .entries([])
            } catch {
                Log.store.error("whatsapp outbox damaged and not set aside")
                return .unreadable
            }
        }
    }

    func save(_ entries: [WhatsAppOutboxEntry]) throws {
        try lock.withLock {
            // What it holds now, to put back if this save fails. A file that exists but can't
            // be read is never written over or removed.
            let before: Data?
            do {
                before = try Data(contentsOf: file)
            } catch {
                guard Self.missing(error) else {
                    Log.store.error("whatsapp outbox not readable now; not written")
                    throw WhatsAppOutboxError()
                }
                before = nil
            }
            do {
                if entries.isEmpty {
                    if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
                    return
                }
                let data = try LinkJSON.encode(entries)
                try write(data)
                // An atomic write replaces the file, so the flag is set again each time.
                try AppFiles.excludeFromBackup(file)
                guard try Data(contentsOf: file) == data else { throw WhatsAppOutboxError() }
            } catch {
                Log.store.error("whatsapp outbox not written")
                restore(before)
                throw error
            }
        }
    }

    func clear() {
        lock.withLock {
            for url in [file, damaged] where FileManager.default.fileExists(atPath: url.path) {
                do {
                    try FileManager.default.removeItem(at: url)
                } catch {
                    Log.store.error("whatsapp outbox not erased")
                }
            }
        }
    }

    private func write(_ data: Data) throws {
        let directory = file.deletingLastPathComponent()
        do {
            try AppFiles.ensure(directory)
            try data.write(to: file, options: Self.protection)
        } catch {
            // The folder may have gone since it was made: make it again, once.
            AppFiles.forget(directory)
            try AppFiles.ensure(directory)
            try data.write(to: file, options: Self.protection)
        }
    }

    /// After a failed save: the file as it was (best effort; a write that never happened
    /// changed nothing).
    private func restore(_ before: Data?) {
        let now = try? Data(contentsOf: file)
        guard now != before else { return }
        if let before {
            try? before.write(to: file, options: Self.protection)
            try? AppFiles.excludeFromBackup(file)
        } else {
            try? FileManager.default.removeItem(at: file)
        }
    }

    private static func missing(_ error: Error) -> Bool {
        let e = error as NSError
        if e.domain == NSCocoaErrorDomain, e.code == NSFileReadNoSuchFileError { return true }
        if e.domain == NSPOSIXErrorDomain, e.code == Int(ENOENT) { return true }
        if let underlying = e.userInfo[NSUnderlyingErrorKey] as? NSError, underlying.domain == NSPOSIXErrorDomain, underlying.code == Int(ENOENT) { return true }
        return false
    }
}
