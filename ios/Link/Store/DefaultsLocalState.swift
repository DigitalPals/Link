import Foundation
import LinkKit

/// Link's small, non-secret state in UserDefaults.
///
/// Before the first unlock after a restart UserDefaults reads as empty, and a write then
/// could replace what's stored with that empty view, so writes wait for `writable` (the
/// app passes `FirstUnlock`). `LinkModel.reloadLocalState()` reads everything again after
/// the first unlock.
@MainActor
final class DefaultsLocalState: LocalState {
    enum Key {
        static let recentsSeenUpTo = "link.recentsSeenUpTo"
        static let lastSipCheckAt = "link.lastSipCheckAt"
        static let onboarded = "link.onboarded"
        static let signedOutByServer = "link.signedOutByServer"
        static let dedupe = "link.pushDedupe"
        static let smsReadUpTo = "link.smsReadUpTo"
        static let smsBaseline = "link.smsBaseline"
        static let pushKeyStale = "link.pushKeyStale"
        static let declineToAssistantOff = "link.declineToAssistantOff"
        static let assistantAvailable = "link.assistantAvailable"
        static let whatsappSeen = "link.whatsappSeen"
        static let whatsappAlertsSent = "link.whatsappAlertsSent"
        /// Reply suggestions agreed to for OpenAI. The Gemini-era choice (`legacyWhatsappSmartReplies`)
        /// is never read: the texts now go to another company, so the person agrees again.
        static let whatsappSmartReplies = "link.whatsappSmartRepliesOpenAI"
        static let legacyWhatsappSmartReplies = "link.whatsappSmartReplies"
        static let account = [
            recentsSeenUpTo, lastSipCheckAt, onboarded, dedupe, smsReadUpTo, smsBaseline, pushKeyStale, declineToAssistantOff,
            assistantAvailable, whatsappSeen, whatsappAlertsSent, whatsappSmartReplies, legacyWhatsappSmartReplies,
        ]
    }

    private let defaults: UserDefaults
    private let writable: @MainActor () -> Bool

    init(defaults: UserDefaults = .standard, writable: @escaping @MainActor () -> Bool = { true }) {
        self.defaults = defaults
        self.writable = writable
    }

    var recentsSeenUpTo: Date? {
        get { defaults.object(forKey: Key.recentsSeenUpTo) as? Date }
        set { write(Key.recentsSeenUpTo, newValue) }
    }

    var lastSipCheckAt: Date? {
        get { defaults.object(forKey: Key.lastSipCheckAt) as? Date }
        set { write(Key.lastSipCheckAt, newValue) }
    }

    var onboarded: Bool {
        get { defaults.bool(forKey: Key.onboarded) }
        set { write(Key.onboarded, newValue) }
    }

    var signedOutByServer: Bool {
        get { defaults.bool(forKey: Key.signedOutByServer) }
        set { write(Key.signedOutByServer, newValue) }
    }

    var dedupe: [String: Date] {
        get { (defaults.dictionary(forKey: Key.dedupe) as? [String: Date]) ?? [:] }
        set { write(Key.dedupe, newValue.isEmpty ? nil : newValue) }
    }

    var smsReadUpTo: [String: Date] {
        get { (defaults.dictionary(forKey: Key.smsReadUpTo) as? [String: Date]) ?? [:] }
        set { write(Key.smsReadUpTo, newValue.isEmpty ? nil : newValue) }
    }

    var smsBaseline: Date? {
        get { defaults.object(forKey: Key.smsBaseline) as? Date }
        set { write(Key.smsBaseline, newValue) }
    }

    var pushKeyStale: Bool {
        get { defaults.bool(forKey: Key.pushKeyStale) }
        set { write(Key.pushKeyStale, newValue ? true : nil) }
    }

    var declineToAssistantOff: Bool {
        get { defaults.bool(forKey: Key.declineToAssistantOff) }
        set { write(Key.declineToAssistantOff, newValue ? true : nil) }
    }

    var assistantAvailable: Bool {
        get { defaults.bool(forKey: Key.assistantAvailable) }
        set { write(Key.assistantAvailable, newValue ? true : nil) }
    }

    var whatsappSeen: Bool {
        get { defaults.bool(forKey: Key.whatsappSeen) }
        set { write(Key.whatsappSeen, newValue ? true : nil) }
    }

    var whatsappAlertsSent: Bool {
        get { defaults.bool(forKey: Key.whatsappAlertsSent) }
        set { write(Key.whatsappAlertsSent, newValue ? true : nil) }
    }

    var whatsappSmartReplies: Bool {
        get { defaults.bool(forKey: Key.whatsappSmartReplies) }
        set {
            write(Key.whatsappSmartReplies, newValue ? true : nil)
            write(Key.legacyWhatsappSmartReplies, nil)
        }
    }

    var whatsappRepliesAskAgain: Bool {
        defaults.bool(forKey: Key.legacyWhatsappSmartReplies) && !whatsappSmartReplies
    }

    func clearAccountState() {
        guard writable() else {
            Log.store.notice("local state not cleared before the first unlock")
            return
        }
        for key in Key.account { defaults.removeObject(forKey: key) }
    }

    private func write(_ key: String, _ value: Any?) {
        guard writable() else {
            Log.store.notice("local state not written before the first unlock")
            return
        }
        if let value { defaults.set(value, forKey: key) } else { defaults.removeObject(forKey: key) }
    }
}
