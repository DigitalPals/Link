import Contacts
import Foundation
import LinkKit

/// The phone's address book, read-only, for names instead of numbers (LinkKit's
/// `ContactDirectory`).
///
/// With access (all contacts, or the ones the person picked) it keeps an index of contact
/// key → name and label in memory, built off the main thread when Link comes to the
/// foreground, after enrollment and when the address book changes; never for a push in
/// the background, where one number is looked up instead, off the main thread and after
/// the call was reported. With access to all contacts, a foreground whose address book
/// is unchanged since the index was read (the store's history token) keeps the index.
/// Contact photos are read one at a time when an avatar first shows them, and only for a
/// contact with one. Nothing about contacts is written to disk, sent anywhere or logged.
@MainActor
final class ContactsDirectory: ContactDirectory {
    var onChange: (@MainActor (ContactNames) -> Void)?
    private(set) var names = ContactNames.none
    private(set) var indexed = false

    /// The model asked for the index (enrolled) and hasn't dropped it since.
    private var wanted = false
    /// Each build gets a number; only the latest one is kept.
    private var generation = 0
    private var building: Task<Void, Never>?
    private var observer: NSObjectProtocol?
    /// The address book's history token when the current index was read with access to
    /// all contacts; nil otherwise (then every refresh reads it again).
    private var builtToken: Data?

    init() {
        observer = NotificationCenter.default.addObserver(forName: .CNContactStoreDidChange, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, self.wanted else { return }
                // A change always reads the address book again.
                self.build(evenIfUnchanged: true)
            }
        }
    }

    /// One store for the app's life: Contacts' store is safe to use from any thread.
    private final class Store: @unchecked Sendable {
        let store = CNContactStore()
    }

    nonisolated private static let shared = Store()
    nonisolated static var store: CNContactStore { shared.store }

    /// All contacts or the picked ones.
    static var readable: Bool {
        switch CNContactStore.authorizationStatus(for: .contacts) {
        case .authorized, .limited: true
        default: false
        }
    }

    /// What the index needs: the name as shown, the first name (a favourite's tile), the
    /// company, the numbers.
    nonisolated static var keys: [CNKeyDescriptor] {
        [
            CNContactFormatter.descriptorForRequiredKeys(for: .fullName),
            CNContactGivenNameKey as CNKeyDescriptor,
            CNContactOrganizationNameKey as CNKeyDescriptor,
            CNContactPhoneNumbersKey as CNKeyDescriptor,
            CNContactImageDataAvailableKey as CNKeyDescriptor,
        ]
    }

    func refresh() {
        build(evenIfUnchanged: false)
    }

    /// Reads the address book into a new index off the main thread. With access to all
    /// contacts and an index already built, an unchanged history token keeps that index
    /// (unless `evenIfUnchanged`); with picked contacts (limited access) the token doesn't
    /// follow the selection, so it is read every time.
    private func build(evenIfUnchanged: Bool) {
        wanted = true
        generation += 1
        building?.cancel()
        guard Self.readable else {
            building = nil
            builtToken = nil
            publish(.none, indexed: false)
            return
        }
        let current = generation
        let all = CNContactStore.authorizationStatus(for: .contacts) == .authorized
        let known = !evenIfUnchanged && all && indexed ? builtToken : nil
        building = Task.detached(priority: .utility) { [weak self] in
            // Read before the contacts: a change during the read shows as a new token next time.
            let token = all ? Self.store.currentHistoryToken : nil
            if let known, token == known {
                await self?.unchanged(generation: current)
                return
            }
            let index = ContactNames(Self.readCards())
            guard !Task.isCancelled else { return }
            await self?.built(index, token: token, changed: evenIfUnchanged, generation: current)
        }
    }

    func clear() {
        wanted = false
        generation += 1
        building?.cancel()
        building = nil
        builtToken = nil
        publish(.none, indexed: false)
    }

    /// One number, without the index: the call that a VoIP push brought, before the index
    /// exists. Runs off the main thread (the call is already reported to CallKit). Apple's
    /// phone number matching finds the candidates; the contact key decides.
    func lookup(_ number: String) async -> ContactMatch? {
        guard Self.readable else { return nil }
        return await Task.detached(priority: .userInitiated) { Self.find(number) }.value
    }

    /// A contact's photo: the address book's thumbnail (small JPEG or PNG data), read off the
    /// main thread with access only (no prompt); nil without a photo. Link keeps decoded
    /// photos in memory only.
    func thumbnail(contactId: String) async -> Data? {
        guard Self.readable else { return nil }
        return await Task.detached(priority: .userInitiated) { Self.readThumbnail(contactId) }.value
    }

    nonisolated static func readThumbnail(_ contactId: String) -> Data? {
        let keys = [CNContactImageDataAvailableKey as CNKeyDescriptor, CNContactThumbnailImageDataKey as CNKeyDescriptor]
        guard let contact = try? store.unifiedContact(withIdentifier: contactId, keysToFetch: keys),
              contact.imageDataAvailable
        else { return nil }
        return contact.thumbnailImageData
    }

    /// The forms Apple's matching is asked for, each once: as written, the key, and the
    /// national form of a Dutch number (`+31…` written as `+31…` is asked once, not twice).
    nonisolated static func forms(_ number: String) -> [String] {
        guard let key = ContactNumber.key(number) else { return [] }
        var forms = [number, key]
        if DialingProfile.current.isDutch, key.hasPrefix("+31") { forms.append("0" + key.dropFirst(3)) }
        var seen = Set<String>()
        return forms.filter { seen.insert($0).inserted }
    }

    /// The first name of the contact with this number, without the index (a call sent to the
    /// assistant before the index was built), off the main thread.
    func givenName(_ number: String) async -> String? {
        guard Self.readable else { return nil }
        return await Task.detached(priority: .userInitiated) { Self.cards(number).person(for: number)?.givenName }.value
    }

    nonisolated static func find(_ number: String) -> ContactMatch? {
        cards(number).match(number)
    }

    /// The contacts Apple's matching finds for a number, as an index of just them.
    nonisolated static func cards(_ number: String) -> ContactNames {
        var seen = Set<String>()
        var cards: [ContactCard] = []
        var reader = CardReader()
        for form in forms(number) {
            let predicate = CNContact.predicateForContacts(matching: CNPhoneNumber(stringValue: form))
            guard let found = try? store.unifiedContacts(matching: predicate, keysToFetch: keys) else { continue }
            for contact in found where seen.insert(contact.identifier).inserted {
                if let card = reader.card(contact) { cards.append(card) }
            }
        }
        return ContactNames(cards)
    }

    /// A new index. One read after a change (`changed`, a new history token, or limited
    /// access where iOS gives no token) is published even with the same names and numbers:
    /// a photo may have changed, and the avatars read theirs again at a new index.
    private func built(_ index: ContactNames, token: Data?, changed: Bool, generation: Int) {
        guard wanted, generation == self.generation else { return }
        building = nil
        let newToken = token == nil || token != builtToken
        builtToken = token
        publish(index, indexed: true, always: changed || newToken)
    }

    /// The address book hasn't changed since the index was read: it stays.
    private func unchanged(generation: Int) {
        guard wanted, generation == self.generation else { return }
        building = nil
    }

    private func publish(_ index: ContactNames, indexed: Bool, always: Bool = false) {
        let changed = always || index != names || indexed != self.indexed
        names = index
        self.indexed = indexed
        if changed { onChange?(index) }
    }

    /// Every contact with a phone number (unified, as the Contacts app shows them).
    nonisolated static func readCards() -> [ContactCard] {
        let request = CNContactFetchRequest(keysToFetch: keys)
        request.unifyResults = true
        var cards: [ContactCard] = []
        var reader = CardReader()
        do {
            try store.enumerateContacts(with: request) { contact, stop in
                if Task.isCancelled { stop.pointee = true }
                if let card = reader.card(contact) { cards.append(card) }
            }
        } catch {
            // The error's code only: its text could name a contact.
            Log.app.error("contacts not read (\((error as NSError).domain, privacy: .public) \((error as NSError).code, privacy: .public))")
            return []
        }
        return cards
    }

    /// The name as the Contacts app shows it (a company's name for a company), the first
    /// name, and each number with its label ("Mobile", "iPhone", a custom label).
    nonisolated static func card(_ contact: CNContact) -> ContactCard? {
        var reader = CardReader()
        return reader.card(contact)
    }

    /// Makes the cards of one read of the address book: one name formatter for all of them,
    /// and each number label translated once ("_$!<Mobile>!$_" → "Mobile").
    struct CardReader {
        private let formatter: CNContactFormatter = {
            let f = CNContactFormatter()
            f.style = .fullName
            return f
        }()
        private var labels: [String: String?] = [:]

        mutating func card(_ contact: CNContact) -> ContactCard? {
            guard !contact.phoneNumbers.isEmpty else { return nil }
            let formatted = formatter.string(from: contact)
            let name = formatted.flatMap { $0.isEmpty ? nil : $0 } ?? contact.organizationName
            guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            var phones: [ContactPhone] = []
            phones.reserveCapacity(contact.phoneNumbers.count)
            for labeled in contact.phoneNumbers {
                phones.append(ContactPhone(labeled.value.stringValue, label: label(labeled.label)))
            }
            // iOS has no public API for the Phone app's favourites: no contact is starred.
            let given = contact.givenName.trimmingCharacters(in: .whitespacesAndNewlines)
            // Without the key (a card made in a test) the photo is asked for, as before.
            let photo = contact.isKeyAvailable(CNContactImageDataAvailableKey) ? contact.imageDataAvailable : true
            return ContactCard(id: contact.identifier, name: name, givenName: given.isEmpty ? nil : given, starred: false, phones: phones, hasPhoto: photo)
        }

        private mutating func label(_ raw: String?) -> String? {
            guard let raw else { return ContactText.label(nil) }
            if let known = labels[raw] { return known }
            let shown = ContactText.label(CNLabeledValue<CNPhoneNumber>.localizedString(forLabel: raw))
            labels[raw] = shown
            return shown
        }
    }
}
