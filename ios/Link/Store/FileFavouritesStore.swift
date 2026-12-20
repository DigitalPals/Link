import Foundation
import LinkKit

/// The favourites as the Link server last gave them (numbers and the list's version), as
/// JSON in `Application Support/Link/favourites.json`, so favourites call offline. Excluded
/// from backups, readable from the first unlock on, erased at sign-out. Numbers only: no
/// names or contact ids.
final class FileFavouritesStore: FavouritesStore {
    private let json: JSONFile<FavouritesResponse>
    var file: URL { json.file }

    init(directory: URL = AppFiles.directory) {
        json = JSONFile(directory.appendingPathComponent("favourites.json"), what: "favourites cache")
    }

    func load() -> FavouritesResponse? {
        json.load()
    }

    func save(_ favourites: FavouritesResponse) {
        json.save(favourites)
    }

    func clear() {
        json.clear()
    }

    /// Waits for the file writes asked for so far (tests).
    func flush() {
        json.flush()
    }
}
