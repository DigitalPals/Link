import Foundation
import LinkKit

/// The recents cache: up to 200 history entries as JSON in
/// `Application Support/Link/recents.json`, excluded from backups and readable from the
/// first unlock on (like every other file of the app).
final class FileRecentsStore: RecentsStore {
    private let json: JSONFile<HistoryResponse>
    var file: URL { json.file }

    init(directory: URL = AppFiles.directory) {
        json = JSONFile(directory.appendingPathComponent("recents.json"), what: "recents cache")
    }

    func load() -> HistoryResponse? {
        guard var history = json.load() else { return nil }
        let now = Date()
        var changed = false
        for i in history.entries.indices {
            guard let deadline = history.entries[i].contentExpiresAt,
                  (Timestamp.parse(deadline) ?? .distantPast) <= now else { continue }
            history.entries[i].contentExpiresAt = nil
            history.entries[i].transcript = nil
            if history.entries[i].assistant?.message != nil {
                history.entries[i].assistant?.message = nil
                history.entries[i].assistant?.outcome = AssistantOutcome.noMessage.rawValue
            }
            changed = true
        }
        if changed { save(history) }
        return history
    }

    func save(_ history: HistoryResponse) {
        json.save(HistoryResponse(entries: Array(history.entries.prefix(RecentsLimits.cached))))
    }

    func clear() {
        json.clear()
    }

    /// Waits for the file writes asked for so far (tests).
    func flush() {
        json.flush()
    }
}
