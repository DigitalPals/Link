import Foundation
import LinkKit

/// What this phone deleted and still hides (`DeletedItems`: call and message ids, and the
/// numbers of deleted conversations with a cut-off time), as JSON in
/// `Application Support/Link/deleted.json`. Excluded from backups, readable from the first
/// unlock on, erased at sign-out and when nothing is left to hide. Never message bodies.
final class FileDeletedStore: DeletedStore {
    private let json: JSONFile<DeletedItems>
    var file: URL { json.file }

    init(directory: URL = AppFiles.directory) {
        json = JSONFile(directory.appendingPathComponent("deleted.json"), what: "deleted items", syncWrites: true)
    }

    func load() -> DeletedItems? {
        json.load()
    }

    func save(_ items: DeletedItems) {
        json.save(items)
    }

    func clear() {
        json.clear()
    }

    /// Waits for the file writes asked for so far (tests).
    func flush() {
        json.flush()
    }
}
