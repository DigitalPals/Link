import Foundation
import LinkKit

/// A permission the app asks for.
public enum PermissionState: Sendable, Equatable {
    case undetermined
    case granted
    /// Contacts only: the person picked which contacts Link may read (iOS's limited access).
    case limited
    case denied
}

public struct LinkPermissions: Sendable, Equatable {
    /// Needed for every call.
    public var microphone: PermissionState
    /// Missed-call notifications, and the SMS and line alerts (calls themselves ring
    /// through CallKit either way).
    public var notifications: PermissionState
    /// Optional: names for numbers. Without it everything works with numbers.
    public var contacts: PermissionState

    public init(microphone: PermissionState, notifications: PermissionState, contacts: PermissionState = .undetermined) {
        self.microphone = microphone
        self.notifications = notifications
        self.contacts = contacts
    }
}

/// What the screens need from iOS beyond the model: permissions, the contact picker and
/// the Settings app. The app implements it (AVAudioApplication, UNUserNotificationCenter,
/// CNContactStore, CNContactPickerViewController, UIApplication); previews and tests use
/// `PreviewPlatform`.
@MainActor
public protocol LinkPlatform: AnyObject {
    /// The current answers, read again whenever the app comes to the foreground.
    func permissions() async -> LinkPermissions
    /// The microphone's answer alone, at once: placing or answering a call checks it
    /// without waiting for the other permissions.
    func microphonePermission() -> PermissionState
    func requestMicrophone() async -> PermissionState
    func requestNotifications() async -> PermissionState
    /// Asks for Contacts (iOS offers all, some or none).
    func requestContacts() async -> PermissionState
    /// The system's contact picker for one phone number (needs no permission); nil when
    /// the person cancelled. The number as the address book has it.
    func pickPhoneNumber() async -> String?
    /// Opens Link's page in the Settings app (after a permission was denied).
    func openSettings()
    /// iOS's own new-contact screen with the number filled in. Returns when it closes.
    /// iOS saves the contact; Link has no write access.
    func createContact(number: String) async
    /// iOS's own screen for a number that isn't a contact, with "Add to Existing Contact".
    func addToContact(number: String) async
    /// iOS's own card for a contact, with Edit. Returns when it closes.
    func editContact(id: String) async
    /// Adds a reminder or an event the owner filled in and confirmed (a call's Follow up), asking
    /// iOS for access the first time: reminders need full access, events only write access.
    func saveFollowUp(_ draft: FollowUpRules.Draft) async -> FollowUpSaveResult
}

#if DEBUG
/// A platform with fixed answers, for previews and screenshot tests.
@MainActor
public final class PreviewPlatform: LinkPlatform {
    public var current: LinkPermissions
    public var picked: String?
    /// What the contact screens were opened for ("create 0612345678", "edit sample-1").
    public private(set) var opened: [String] = []

    public init(_ current: LinkPermissions = LinkPermissions(microphone: .granted, notifications: .granted, contacts: .granted), picked: String? = nil) {
        self.current = current
        self.picked = picked
    }

    public func permissions() async -> LinkPermissions { current }
    public func microphonePermission() -> PermissionState { current.microphone }
    public func requestMicrophone() async -> PermissionState { current.microphone }
    public func requestNotifications() async -> PermissionState { current.notifications }
    public func requestContacts() async -> PermissionState { current.contacts }
    public func pickPhoneNumber() async -> String? { picked }
    public func openSettings() {}
    public func createContact(number: String) async { opened.append("create \(number)") }
    public func addToContact(number: String) async { opened.append("add \(number)") }
    public func editContact(id: String) async { opened.append("edit \(id)") }
    public func saveFollowUp(_ draft: FollowUpRules.Draft) async -> FollowUpSaveResult {
        opened.append("follow up \(draft.kind.rawValue)")
        return .saved
    }
}
#endif
