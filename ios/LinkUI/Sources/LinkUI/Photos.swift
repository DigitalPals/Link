import SwiftUI
import UIKit

/// Contact photos for the avatars: the address book's thumbnails, read the first time an
/// avatar shows a contact (`loader`, which answers nil without Contacts access), decoded off
/// the main thread and kept in memory. Contacts without a photo are remembered too, so a
/// scrolling list asks once per contact. `clear()` when the address book changes.
@MainActor @Observable
public final class ContactPhotos {
    public typealias Loader = @Sendable (String) async -> Data?

    @ObservationIgnored private let loader: Loader
    @ObservationIgnored private let cache = NSCache<NSString, UIImage>()
    @ObservationIgnored private var none: Set<String> = []
    @ObservationIgnored private var loading: [String: Task<UIImage?, Never>] = [:]
    /// Goes up at every `clear()`: the avatars on screen read their photo again.
    public private(set) var generation = 0

    public init(limit: Int = 400, loader: @escaping Loader) {
        self.loader = loader
        cache.countLimit = limit
    }

    /// The photo if it's decoded already (no waiting, for the first frame).
    public func cached(_ contactId: String) -> UIImage? {
        cache.object(forKey: contactId as NSString)
    }

    /// The contact's photo, read and decoded once; nil when there's none.
    public func photo(_ contactId: String) async -> UIImage? {
        if let image = cached(contactId) { return image }
        if none.contains(contactId) { return nil }
        if let task = loading[contactId] { return await task.value }
        let loader = loader
        let task = Task<UIImage?, Never> {
            guard let data = await loader(contactId) else { return nil }
            return await Task.detached(priority: .userInitiated) { Self.decode(data) }.value
        }
        let current = generation
        loading[contactId] = task
        let image = await task.value
        guard current == generation else { return image }
        loading[contactId] = nil
        if let image {
            cache.setObject(image, forKey: contactId as NSString)
        } else {
            none.insert(contactId)
        }
        return image
    }

    /// The address book changed (or access did): read every photo again when shown.
    public func clear() {
        cache.removeAllObjects()
        none = []
        loading = [:]
        generation += 1
    }

    nonisolated static func decode(_ data: Data) -> UIImage? {
        UIImage(data: data)?.preparingForDisplay()
    }
}

extension EnvironmentValues {
    /// Where avatars get contact photos; nil (previews, tests without photos): initials only.
    @Entry public var contactPhotos: ContactPhotos? = nil
}

/// A contact's photo in a circle of `size`, or `fallback` (the initials) while it has none,
/// before it's read, or without Contacts access.
struct PhotoAvatar<Fallback: View>: View {
    var contactId: String?
    var size: CGFloat
    @ViewBuilder var fallback: Fallback

    @Environment(\.contactPhotos) private var photos
    @State private var loaded: Loaded?

    private struct Loaded {
        var id: String
        var image: UIImage
    }

    var body: some View {
        Group {
            if let image = current {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
                    .frame(width: size, height: size)
                    .clipShape(Circle())
            } else {
                fallback
            }
        }
        .task(id: key) { await load() }
    }

    private var current: UIImage? {
        guard let contactId, let photos else { return nil }
        if let loaded, loaded.id == contactId { return loaded.image }
        return photos.cached(contactId)
    }

    private var key: String { "\(contactId ?? "")#\(photos?.generation ?? 0)" }

    private func load() async {
        guard let contactId, let photos else {
            loaded = nil
            return
        }
        let image = await photos.photo(contactId)
        guard !Task.isCancelled else { return }
        loaded = image.map { Loaded(id: contactId, image: $0) }
    }
}
