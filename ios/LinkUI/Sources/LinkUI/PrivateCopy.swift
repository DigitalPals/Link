import Foundation
import UIKit
import UniformTypeIdentifiers

/// Copies private text (a call's summary): on this iPhone only, so Universal Clipboard doesn't
/// send it to the owner's other Apple devices, and only for a few minutes. Android marks the same
/// copy sensitive (`SystemAccess.copySensitive`).
enum PrivateCopy {
    /// How long the copy stays on the pasteboard.
    static let lifetime: TimeInterval = 5 * 60

    /// The pasteboard options of a private copy made at `now`.
    static func options(now: Date) -> [UIPasteboard.OptionsKey: Any] {
        [.localOnly: true, .expirationDate: now.addingTimeInterval(lifetime)]
    }

    @MainActor
    static func copy(_ text: String, to pasteboard: UIPasteboard = .general, now: Date = Date()) {
        pasteboard.setItems([[UTType.utf8PlainText.identifier: text]], options: options(now: now))
    }
}
