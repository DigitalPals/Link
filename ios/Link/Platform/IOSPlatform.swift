import AVFoundation
import Contacts
import ContactsUI
import EventKit
import LinkKit
import LinkUI
import UIKit
import UserNotifications

/// What the screens ask of iOS: the microphone, notification and contacts permissions,
/// the contact picker, and Link's page in Settings.
@MainActor
final class IOSPlatform: LinkPlatform {
    /// The notification permission was answered: the alert token is asked for (or dropped).
    var notificationsAnswered: @MainActor () -> Void = {}

    private var picker: ContactPicker?
    private var editor: ContactEditor?
    /// Reminders and Calendar, for a call's Follow up (made the first time it is used).
    private var events: EKEventStore?

    /// Saves a reminder (full access to Reminders) or an event (write-only access to Calendar),
    /// asking iOS the first time. Only what the owner confirmed in the sheet is saved: the call's
    /// summary goes into the notes only when he switched it on for this draft.
    func saveFollowUp(_ draft: FollowUpRules.Draft) async -> FollowUpSaveResult {
        let store = events ?? EKEventStore()
        events = store
        do {
            switch draft.kind {
            case .reminder:
                guard try await store.requestFullAccessToReminders() else { return .denied }
                let reminder = EKReminder(eventStore: store)
                reminder.title = draft.title
                reminder.notes = draft.savedNotes
                reminder.calendar = store.defaultCalendarForNewReminders()
                var due = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute], from: draft.start)
                due.timeZone = .current
                reminder.dueDateComponents = due
                reminder.addAlarm(EKAlarm(absoluteDate: draft.start))
                guard reminder.calendar != nil else { return .failed }
                try store.save(reminder, commit: true)
            case .event:
                guard try await store.requestWriteOnlyAccessToEvents() else { return .denied }
                let event = EKEvent(eventStore: store)
                event.title = draft.title
                event.notes = draft.savedNotes
                event.startDate = draft.start
                event.endDate = draft.end
                event.calendar = store.defaultCalendarForNewEvents
                guard event.calendar != nil else { return .failed }
                try store.save(event, span: .thisEvent, commit: true)
            }
            return .saved
        } catch {
            return .failed
        }
    }

    func permissions() async -> LinkPermissions {
        LinkPermissions(
            microphone: microphonePermission(),
            notifications: await Self.notificationState(),
            contacts: Self.contactsState()
        )
    }

    func microphonePermission() -> PermissionState {
        Self.state(AVAudioApplication.shared.recordPermission)
    }

    func requestMicrophone() async -> PermissionState {
        await AVAudioApplication.requestRecordPermission() ? .granted : .denied
    }

    func requestNotifications() async -> PermissionState {
        let state: PermissionState
        do {
            state = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) ? .granted : .denied
        } catch {
            state = await Self.notificationState()
        }
        notificationsAnswered()
        return state
    }

    func requestContacts() async -> PermissionState {
        // iOS offers all contacts, a selection, or none; the status says which.
        _ = try? await CNContactStore().requestAccess(for: .contacts)
        return Self.contactsState()
    }

    func pickPhoneNumber() async -> String? {
        picker?.finish(nil)
        guard let top = Self.topViewController() else { return nil }
        return await withCheckedContinuation { continuation in
            let picker = ContactPicker { [weak self] number in
                self?.picker = nil
                continuation.resume(returning: number)
            }
            self.picker = picker
            picker.present(from: top)
        }
    }

    func openSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }

    func createContact(number: String) async {
        let contact = CNMutableContact()
        contact.phoneNumbers = [CNLabeledValue(label: CNLabelPhoneNumberMobile, value: CNPhoneNumber(stringValue: number))]
        await edit(CNContactViewController(forNewContact: contact), closeButton: false)
    }

    func addToContact(number: String) async {
        let contact = CNMutableContact()
        contact.phoneNumbers = [CNLabeledValue(label: CNLabelPhoneNumberMobile, value: CNPhoneNumber(stringValue: number))]
        let screen = CNContactViewController(forUnknownContact: contact)
        screen.contactStore = CNContactStore()
        screen.allowsActions = false
        await edit(screen)
    }

    func editContact(id: String) async {
        let keys = [CNContactViewController.descriptorForRequiredKeys()]
        guard let contact = try? CNContactStore().unifiedContact(withIdentifier: id, keysToFetch: keys) else { return }
        let screen = CNContactViewController(for: contact)
        screen.allowsEditing = true
        screen.allowsActions = false
        await edit(screen)
    }

    /// Shows one of iOS's contact screens until it's closed.
    private func edit(_ screen: CNContactViewController, closeButton: Bool = true) async {
        editor?.finish()
        guard let top = Self.topViewController() else { return }
        await withCheckedContinuation { continuation in
            let editor = ContactEditor(screen, closeButton: closeButton) { [weak self] in
                self?.editor = nil
                continuation.resume()
            }
            self.editor = editor
            editor.present(from: top)
        }
    }

    static func state(_ p: AVAudioApplication.recordPermission) -> PermissionState {
        switch p {
        case .granted: .granted
        case .denied: .denied
        default: .undetermined
        }
    }

    static func state(_ s: UNAuthorizationStatus) -> PermissionState {
        switch s {
        case .authorized, .provisional, .ephemeral: .granted
        case .denied: .denied
        default: .undetermined
        }
    }

    static func state(_ s: CNAuthorizationStatus) -> PermissionState {
        switch s {
        case .authorized: .granted
        case .limited: .limited
        case .denied, .restricted: .denied
        case .notDetermined: .undetermined
        @unknown default: .undetermined
        }
    }

    static func contactsState() -> PermissionState {
        state(CNContactStore.authorizationStatus(for: .contacts))
    }

    nonisolated static func notificationState() async -> PermissionState {
        let status = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        return await state(status)
    }

    /// The view controller on top, to present the contact picker from.
    static func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let scene = scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
        var top = scene?.keyWindow?.rootViewController
        while let presented = top?.presentedViewController, !presented.isBeingDismissed { top = presented }
        return top
    }
}

/// The system's contact picker, for one phone number. It runs outside Link's process and
/// needs no Contacts permission: Link only learns the number that was picked.
@MainActor
final class ContactPicker: NSObject, CNContactPickerDelegate {
    private var done: ((String?) -> Void)?

    init(done: @escaping (String?) -> Void) {
        self.done = done
    }

    func present(from presenter: UIViewController) {
        let picker = CNContactPickerViewController()
        picker.delegate = self
        picker.displayedPropertyKeys = [CNContactPhoneNumbersKey]
        // Only contacts with a number; one with a single number is picked at once, one with
        // several opens its card to pick the number.
        picker.predicateForEnablingContact = NSPredicate(format: "phoneNumbers.@count > 0")
        picker.predicateForSelectionOfContact = NSPredicate(format: "phoneNumbers.@count == 1")
        picker.predicateForSelectionOfProperty = NSPredicate(format: "key == 'phoneNumbers'")
        presenter.present(picker, animated: true)
    }

    /// Calls back once.
    func finish(_ number: String?) {
        let done = self.done
        self.done = nil
        done?(number)
    }

    nonisolated func contactPicker(_ picker: CNContactPickerViewController, didSelect contact: CNContact) {
        let number = contact.phoneNumbers.first?.value.stringValue
        MainActor.assumeIsolated { finish(number) }
    }

    nonisolated func contactPicker(_ picker: CNContactPickerViewController, didSelect contactProperty: CNContactProperty) {
        let number = (contactProperty.value as? CNPhoneNumber)?.stringValue
        MainActor.assumeIsolated { finish(number) }
    }

    nonisolated func contactPickerDidCancel(_ picker: CNContactPickerViewController) {
        MainActor.assumeIsolated { finish(nil) }
    }
}

/// iOS's own contact screens (new contact, add to an existing one, a contact's card with
/// Edit). iOS saves what the person changes there; Link never writes contacts and doesn't
/// ask for that permission.
@MainActor
final class ContactEditor: NSObject, CNContactViewControllerDelegate {
    private let screen: CNContactViewController
    private let closeButton: Bool
    private var done: (() -> Void)?
    private weak var navigation: UINavigationController?

    /// - Parameter closeButton: false for the new-contact screen, which has its own Cancel.
    init(_ screen: CNContactViewController, closeButton: Bool, done: @escaping () -> Void) {
        self.screen = screen
        self.closeButton = closeButton
        self.done = done
    }

    func present(from presenter: UIViewController) {
        screen.delegate = self
        let navigation = UINavigationController(rootViewController: screen)
        // The new-contact screen has its own Cancel and Done; the others get a button to close.
        if closeButton {
            screen.navigationItem.leftBarButtonItem = UIBarButtonItem(systemItem: .close, primaryAction: UIAction { [weak self] _ in
                self?.close()
            })
        }
        navigation.presentationController?.delegate = self
        self.navigation = navigation
        presenter.present(navigation, animated: true)
    }

    private func close() {
        navigation?.dismiss(animated: true)
        finish()
    }

    /// Calls back once.
    func finish() {
        let done = self.done
        self.done = nil
        done?()
    }

    nonisolated func contactViewController(_ viewController: CNContactViewController, didCompleteWith contact: CNContact?) {
        MainActor.assumeIsolated { close() }
    }

    nonisolated func contactViewController(_ viewController: CNContactViewController, shouldPerformDefaultActionFor property: CNContactProperty) -> Bool {
        false
    }
}

extension ContactEditor: UIAdaptivePresentationControllerDelegate {
    /// Swiped down.
    nonisolated func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        MainActor.assumeIsolated { finish() }
    }
}
