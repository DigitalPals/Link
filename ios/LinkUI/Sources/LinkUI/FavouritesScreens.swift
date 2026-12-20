import LinkKit
import SwiftUI

// Edit favourites (drag to reorder, remove) and Add favourite (suggestions, then every
// contact's numbers). Both change the one list on the Link server that both phones show.

public struct EditFavouritesUiState: Sendable, Equatable {
    public var tiles: [FavouriteTile]
    public var editable: Bool
    /// Why the last change didn't happen.
    public var error: String?

    public init(tiles: [FavouriteTile] = [], editable: Bool = true, error: String? = nil) {
        self.tiles = tiles
        self.editable = editable
        self.error = error
    }
}

public enum FavouritesText {
    public static let editNote = "Drag to change the order. Your other phone shows the same favourites, in the same order."
    public static let offline = "Can't reach the Link server. Favourites still call; changing them waits for the server."
    public static let notAContact = "Not in this phone's contacts"
}

/// Edit favourites: drag to change the order, the red button removes, Add favourite at the end.
public struct EditFavouritesScreen: View {
    var state: EditFavouritesUiState
    var onMove: (IndexSet, Int) -> Void
    var onDelete: (IndexSet) -> Void
    var onAdd: () -> Void
    var onDone: () -> Void
    var onDismissError: () -> Void

    public init(
        state: EditFavouritesUiState,
        onMove: @escaping (IndexSet, Int) -> Void = { _, _ in },
        onDelete: @escaping (IndexSet) -> Void = { _ in },
        onAdd: @escaping () -> Void = {},
        onDone: @escaping () -> Void = {},
        onDismissError: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onMove = onMove
        self.onDelete = onDelete
        self.onAdd = onAdd
        self.onDone = onDone
        self.onDismissError = onDismissError
    }

    public var body: some View {
        List {
            if !state.editable {
                Section {
                    Banner(symbol: "icloud.slash", text: FavouritesText.offline)
                        .foregroundStyle(LinkColor.onSurface)
                }
                .listRowBackground(LinkColor.surfaceContainerHigh)
            }
            if let error = state.error {
                Section {
                    HStack(alignment: .firstTextBaseline) {
                        Banner(symbol: "exclamationmark.triangle", text: error)
                        Spacer(minLength: 0)
                        Button("OK", action: onDismissError).buttonStyle(.borderless)
                    }
                    .foregroundStyle(LinkColor.onErrorContainer)
                }
                .listRowBackground(LinkColor.errorContainer)
            }
            Section {
                ForEach(state.tiles) { tile in
                    FavouriteEditRow(tile: tile)
                }
                .onMove(perform: state.editable ? onMove : nil)
                .onDelete(perform: state.editable ? onDelete : nil)
            } header: {
                Text(FavouritesText.editNote)
                    .textCase(nil)
            }
            Section {
                Button(action: onAdd) {
                    Label("Add favourite", systemImage: "plus")
                        .frame(maxWidth: .infinity)
                }
                .disabled(!state.editable || state.tiles.count >= FavouritesRules.maxCount)
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .environment(\.editMode, .constant(.active))
        .navigationTitle("Edit favourites")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("Done", action: onDone)
            }
        }
        .tint(LinkColor.primary)
    }
}

struct FavouriteEditRow: View {
    var tile: FavouriteTile

    var body: some View {
        HStack(spacing: 12) {
            PersonAvatar(name: tile.name, contactId: tile.contactId, size: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(tile.name == nil ? PhoneFormat.display(tile.number) : tile.label)
                    .font(.body)
                    .foregroundStyle(LinkColor.onSurface)
                Text(tile.name == nil ? FavouritesText.notAContact : ContactText.numberLine(tile.number, label: tile.numberLabel))
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
        }
        .padding(.vertical, 2)
        .accessibilityElement(children: .combine)
    }
}

/// A number Add favourite offers.
public struct AddFavouriteRow: Sendable, Equatable, Identifiable {
    public var id: String { "\(contactId ?? "")|\(number)" }
    /// The number to star (dialable).
    public var number: String
    /// The contact's name; nil for a number that isn't a contact.
    public var name: String?
    public var contactId: String?
    /// "06 7788 9900 · Mobile", or for a suggestion "06 7788 9900 · 8 calls and texts".
    public var detail: String
    public var favourite: Bool

    public init(number: String, name: String? = nil, contactId: String? = nil, detail: String, favourite: Bool = false) {
        self.number = number
        self.name = name
        self.contactId = contactId
        self.detail = detail
        self.favourite = favourite
    }

    public var title: String { name ?? PhoneFormat.display(number) }

    /// A suggestion: the contact's name and number, or the number and its kind, with how
    /// often it was called and texted.
    public static func suggestion(_ s: SuggestedFavourite, names: ContactNames) -> AddFavouriteRow {
        let person = names.person(for: s.number)
        let match = names.match(s.number)
        let detail = match != nil
            ? "\(PhoneFormat.display(s.number)) · \(s.activity)"
            : [PhoneFormat.kindLabel(s.number), s.activity].compactMap { $0 }.joined(separator: " · ")
        return AddFavouriteRow(number: s.number, name: match?.name, contactId: person?.id, detail: detail)
    }

    /// A contact's number.
    public static func contact(_ r: ContactResult, favourite: Bool) -> AddFavouriteRow {
        AddFavouriteRow(number: r.dialable, name: r.name, contactId: r.contactId, detail: r.subtitle ?? "", favourite: favourite)
    }
}

public struct AddFavouriteUiState: Sendable, Equatable {
    public var query: String
    public var suggested: [AddFavouriteRow]
    public var contacts: [AddFavouriteRow]
    /// A whole number typed in search that isn't listed.
    public var typed: AddFavouriteRow?
    public var editable: Bool
    public var error: String?

    public init(
        query: String = "", suggested: [AddFavouriteRow] = [], contacts: [AddFavouriteRow] = [], typed: AddFavouriteRow? = nil,
        editable: Bool = true, error: String? = nil
    ) {
        self.query = query
        self.suggested = suggested
        self.contacts = contacts
        self.typed = typed
        self.editable = editable
        self.error = error
    }
}

/// Add favourite: the numbers called and texted most this month that aren't favourites yet,
/// then every contact's numbers (a row per number). The star adds or removes.
public struct AddFavouriteScreen: View {
    var state: AddFavouriteUiState
    var onQuery: (String) -> Void
    var onToggle: (String) -> Void
    var onDismissError: () -> Void

    public init(
        state: AddFavouriteUiState,
        onQuery: @escaping (String) -> Void = { _ in },
        onToggle: @escaping (String) -> Void = { _ in },
        onDismissError: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onQuery = onQuery
        self.onToggle = onToggle
        self.onDismissError = onDismissError
    }

    public var body: some View {
        List {
            if !state.editable {
                Section {
                    Banner(symbol: "icloud.slash", text: FavouritesText.offline)
                        .foregroundStyle(LinkColor.onSurface)
                }
                .listRowBackground(LinkColor.surfaceContainerHigh)
            }
            if let error = state.error {
                Section {
                    HStack(alignment: .firstTextBaseline) {
                        Banner(symbol: "exclamationmark.triangle", text: error)
                        Spacer(minLength: 0)
                        Button("OK", action: onDismissError).buttonStyle(.borderless)
                    }
                    .foregroundStyle(LinkColor.onErrorContainer)
                }
                .listRowBackground(LinkColor.errorContainer)
            }
            if let typed = state.typed {
                Section("Number") { row(typed) }
            }
            if !state.suggested.isEmpty {
                Section("Suggested, from your calls and texts") {
                    ForEach(state.suggested) { row($0) }
                }
            }
            if !state.contacts.isEmpty {
                Section("Contacts") {
                    ForEach(state.contacts) { row($0) }
                }
            }
            if state.typed == nil && state.suggested.isEmpty && state.contacts.isEmpty {
                ContentUnavailableView(
                    state.query.isEmpty ? "Nothing to suggest yet" : "No results",
                    systemImage: "star",
                    description: Text(state.query.isEmpty ? "Type a number, or allow Contacts in Settings." : "Type a whole number to add it.")
                )
                .listRowBackground(Color.clear)
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .searchable(
            text: Binding(get: { state.query }, set: onQuery), placement: .navigationBarDrawer(displayMode: .always), prompt: "Name or number"
        )
        .navigationTitle("Add favourite")
        .navigationBarTitleDisplayMode(.inline)
        .tint(LinkColor.primary)
    }

    private func row(_ r: AddFavouriteRow) -> some View {
        HStack(spacing: 12) {
            PersonAvatar(name: r.name, contactId: r.contactId, size: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(r.title)
                    .font(.body)
                    .foregroundStyle(LinkColor.onSurface)
                    .lineLimit(1)
                Text(r.detail)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .lineLimit(1)
            }
            Spacer(minLength: 0)
            Button {
                onToggle(r.number)
            } label: {
                Image(systemName: r.favourite ? "star.fill" : "star")
                    .font(.title3)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .disabled(!state.editable)
            .accessibilityLabel(r.favourite ? "Remove \(r.title) from favourites" : "Add \(r.title) to favourites")
        }
    }
}
