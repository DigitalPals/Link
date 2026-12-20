import ContactsUI
import LinkKit
import SwiftUI

/// What Link may read of the address book, as Contacts shows it.
public enum ContactsAccess: Sendable, Equatable {
    /// All contacts.
    case all
    /// The contacts the person picked (iOS's limited access): "Choose more" under them.
    case limited
    /// Not allowed (not asked yet, or turned off): the card asking for them.
    case ask
    /// "Not now" on that card: one line in its place.
    case later
}

public struct ContactsUiState: Sendable, Equatable {
    public var access: ContactsAccess
    /// The index is being built (about a second after launch): placeholder rows.
    public var loading: Bool
    /// Everyone with a phone number, A–Z.
    public var people: [ContactPerson]
    public var favourites: [FavouriteTile]
    /// Edit, add and remove need the Link server.
    public var favouritesEditable: Bool
    /// The last favourites request couldn't reach the server.
    public var favouritesOffline: Bool
    public var line: LineStatus
    public var query: String
    /// Search's results for `query`.
    public var results: [ContactResult]
    /// Unfolded: the contact open on the right.
    public var selectedId: String?
    /// `people`'s sections as the contacts index has them; nil: worked out from `people`.
    public var index: [ContactNames.Section]?

    public init(
        access: ContactsAccess = .all, loading: Bool = false, people: [ContactPerson] = [], index: [ContactNames.Section]? = nil,
        favourites: [FavouriteTile] = [], favouritesEditable: Bool = true, favouritesOffline: Bool = false, line: LineStatus = .ready,
        query: String = "", results: [ContactResult] = [], selectedId: String? = nil
    ) {
        self.access = access
        self.loading = loading
        self.people = people
        self.index = index
        self.favourites = favourites
        self.favouritesEditable = favouritesEditable
        self.favouritesOffline = favouritesOffline
        self.line = line
        self.query = query
        self.results = results
        self.selectedId = selectedId
    }

    /// The A–Z list by first letter ("#" last): each letter and its run of `people` (a slice,
    /// nothing copied).
    public var sections: [(letter: String, people: ArraySlice<ContactPerson>)] {
        if let index, index.last?.range.upperBound ?? 0 == people.count, index.first?.range.lowerBound ?? 0 == 0 {
            return index.map { ($0.letter, people[$0.range]) }
        }
        var out: [(letter: String, people: ArraySlice<ContactPerson>)] = []
        var start = 0
        for i in people.indices where i + 1 == people.count || people[i + 1].section != people[i].section {
            out.append((people[i].section, people[start...i]))
            start = i + 1
        }
        return out
    }
}

public enum ContactsText {
    public static let askTitle = "Show your contacts here"
    public static let askBody = "Link reads names and numbers from this phone's address book, to show who's calling and texting. They stay on this phone: the Link server never gets them."
    public static let askNote = "Without them Link shows numbers, as it does now. The person button on the keypad still picks a contact; that needs no permission."
    public static let later = "Contacts are off: Link shows numbers. Settings can turn them on."
    public static let noFavourites = "Star a number to keep it here"
    public static let noContacts = "No contacts with a phone number"
    public static let favouritesOffline = "Can't reach the Link server: favourites can't be changed now."
}

/// Where Link opens: the favourites as big tiles (a tap opens the person), then everyone in the
/// phone's address book who has a phone number, A–Z with the letter index. Search finds
/// names, numbers, and numbers from Recents and Messages.
public struct ContactsScreen: View {
    var state: ContactsUiState
    var onQuery: (String) -> Void
    var onPerson: (PersonRef) -> Void
    var onCall: (String) -> Void
    var onMessage: (String) -> Void
    var onEditFavourites: () -> Void
    var onRemoveFavourite: (String) -> Void
    var onAllow: () -> Void
    var onNotNow: () -> Void
    var onChooseMore: () -> Void
    var onSettings: () -> Void
    var onRefresh: @Sendable () async -> Void

    @Environment(\.foldSplit) private var split
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    public init(
        state: ContactsUiState,
        onQuery: @escaping (String) -> Void = { _ in },
        onPerson: @escaping (PersonRef) -> Void = { _ in },
        onCall: @escaping (String) -> Void = { _ in },
        onMessage: @escaping (String) -> Void = { _ in },
        onEditFavourites: @escaping () -> Void = {},
        onRemoveFavourite: @escaping (String) -> Void = { _ in },
        onAllow: @escaping () -> Void = {},
        onNotNow: @escaping () -> Void = {},
        onChooseMore: @escaping () -> Void = {},
        onSettings: @escaping () -> Void = {},
        onRefresh: @escaping @Sendable () async -> Void = {}
    ) {
        self.state = state
        self.onQuery = onQuery
        self.onPerson = onPerson
        self.onCall = onCall
        self.onMessage = onMessage
        self.onEditFavourites = onEditFavourites
        self.onRemoveFavourite = onRemoveFavourite
        self.onAllow = onAllow
        self.onNotNow = onNotNow
        self.onChooseMore = onChooseMore
        self.onSettings = onSettings
        self.onRefresh = onRefresh
    }

    public var body: some View {
        List {
            if state.query.allSatisfy(\.isWhitespace) {
                home
            } else {
                results
            }
        }
        // White rounded groups on the grey page, a letter's people in each, as design B.
        .listStyle(.insetGrouped)
        .listSectionSpacing(.compact)
        .listSectionIndexVisibility(state.query.isEmpty && state.people.count > 12 ? .visible : .hidden)
        .scrollContentBackground(.hidden)
        .background(LinkColor.surface)
        .searchable(
            text: Binding(get: { state.query }, set: onQuery),
            placement: .navigationBarDrawer(displayMode: .always),
            prompt: canRead ? "Search" : "Search numbers"
        )
        .refreshable { [onRefresh] in await onRefresh() }
        .navigationTitle("Contacts")
        // A short screen keeps the title small, so search and the favourites stay in view.
        // Unfolded: the large title beside the toolbar's buttons, so the list keeps its room.
        .toolbarTitleDisplayMode(split ? .inlineLarge : (verticalSizeClass == .compact ? .inline : .large))
        .tint(LinkColor.primary)
    }

    private var canRead: Bool { state.access == .all || state.access == .limited }

    // MARK: The list

    @ViewBuilder private var home: some View {
        LineBannerSection(status: state.line, onTap: onSettings)
        favourites
        switch state.access {
        case .ask:
            Section { askCard }
                .listRowSeparator(.hidden)
                .listRowBackground(Color.clear)
        case .later:
            Section {
                Button(action: onSettings) {
                    Banner(symbol: "person.crop.circle.badge.xmark", text: ContactsText.later)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
            }
            .listRowSeparator(.hidden)
        case .all, .limited:
            if state.loading {
                Section {
                    ForEach(0..<8, id: \.self) { ContactPlaceholderRow(index: $0) }
                }
                .listRowSeparator(.hidden)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Loading contacts")
            } else if state.people.isEmpty {
                Section {
                    Label(ContactsText.noContacts, systemImage: "person.crop.circle")
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .padding(.vertical, 8)
                }
                .listRowSeparator(.hidden)
            } else {
                ForEach(state.sections, id: \.letter) { section in
                    Section {
                        ForEach(section.people) { person in
                            ContactRow(person: person, selected: person.id == state.selectedId) { onPerson(.contact(person.id)) }
                        }
                    } header: {
                        Text(section.letter)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                    }
                    .sectionIndexLabel(Text(verbatim: section.letter))
                }
            }
            if state.access == .limited && !state.loading {
                Section {
                    Button(action: onChooseMore) {
                        Label("Choose more contacts", systemImage: "person.crop.circle.badge.plus")
                    }
                } footer: {
                    Text("Link reads only the contacts you picked.")
                }
                .listRowSeparator(.hidden)
            }
        }
    }

    @ViewBuilder private var favourites: some View {
        Section {
            if state.favourites.isEmpty {
                Label(ContactsText.noFavourites, systemImage: "star")
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.vertical, 6)
            } else {
                ScrollView(.horizontal) {
                    HStack(alignment: .top, spacing: 10) {
                        ForEach(state.favourites) { tile in
                            FavouriteTileView(
                                tile: tile,
                                editable: state.favouritesEditable,
                                onCall: { onCall(tile.number) },
                                onMessage: { onMessage(tile.number) },
                                onPage: { onPerson(tile.contactId.map(PersonRef.contact) ?? .number(tile.number)) },
                                onEdit: onEditFavourites,
                                onRemove: { onRemoveFavourite(tile.number) }
                            )
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 4)
                }
                .scrollIndicators(.hidden)
                .listRowInsets(EdgeInsets())
            }
            if state.favouritesOffline && state.line != .offline {
                Text(ContactsText.favouritesOffline)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
        } header: {
            HStack(alignment: .firstTextBaseline) {
                Text("Favourites")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(LinkColor.onSurface)
                Spacer()
                Button("Edit", action: onEditFavourites)
                    .font(.body)
                    .disabled(!state.favouritesEditable)
            }
            .textCase(nil)
        }
        .listRowSeparator(.hidden)
        .listRowBackground(Color.clear)
    }

    private var askCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            ToneCard(tone: .high) {
                Banner(symbol: "person.crop.circle", title: ContactsText.askTitle, text: ContactsText.askBody)
                HStack(spacing: 8) {
                    Spacer()
                    Button("Not now", action: onNotNow)
                        .buttonStyle(.borderless)
                    Button("Allow", action: onAllow)
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                }
                .font(.subheadline.weight(.semibold))
                .padding(.top, 10)
            }
            Text(ContactsText.askNote)
                .font(.footnote)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(.horizontal, 4)
        }
        .padding(.vertical, 4)
    }

    // MARK: Search

    @ViewBuilder private var results: some View {
        if state.results.isEmpty {
            ContentUnavailableView.search(text: state.query)
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
        } else {
            Section {
                ForEach(state.results) { result in
                    ResultRow(result: result, query: state.query, selected: result.contactId != nil && result.contactId == state.selectedId) {
                        onPerson(result.contactId.map(PersonRef.contact) ?? .number(result.number))
                    } onCall: {
                        onCall(result.dialable)
                    }
                }
            }
        }
        if state.access == .limited {
            Section {
                // iOS shares what's picked here; the address book's change rebuilds the index.
                ContactAccessButton(queryString: state.query)
            } footer: {
                Text("Contacts you haven't shared with Link.")
            }
            .listRowSeparator(.hidden)
        }
    }
}

/// A favourite: a big avatar and the first name; a tap opens the person's page (calling is
/// explicit there), a long press offers Call and the rest.
struct FavouriteTileView: View {
    var tile: FavouriteTile
    var editable: Bool
    var onCall: () -> Void
    var onMessage: () -> Void
    var onPage: () -> Void
    var onEdit: () -> Void
    var onRemove: () -> Void

    var body: some View {
        Button(action: onPage) {
            VStack(spacing: 6) {
                PersonAvatar(name: tile.name, contactId: tile.contactId, size: 58)
                Text(tile.label)
                    .font(.caption)
                    .foregroundStyle(LinkColor.onSurface)
                    .lineLimit(1)
                    .truncationMode(.tail)
            }
            .frame(width: 70)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button("Call", systemImage: "phone", action: onCall)
            if SMSRules.replyBlock(peer: tile.number) == nil {
                Button("Send message", systemImage: "message", action: onMessage)
            }
            Button(tile.name == nil ? "Open page" : "Open \(tile.label.components(separatedBy: " · ")[0])'s page", systemImage: "person.crop.circle", action: onPage)
            Button("Edit favourites", systemImage: "pencil", action: onEdit)
                .disabled(!editable)
            Button("Remove from favourites", systemImage: "star.slash", role: .destructive, action: onRemove)
                .disabled(!editable)
        }
        .accessibilityLabel(tile.name ?? tile.label)
        .accessibilityHint("Opens their page. Touch and hold to call.")
        .accessibilityAction(named: "Call", onCall)
    }
}

/// One contact in the A–Z list.
struct ContactRow: View {
    var person: ContactPerson
    var selected: Bool
    var onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            HStack(spacing: 12) {
                PersonAvatar(name: person.name, contactId: person.id, size: 34)
                Text(person.name)
                    .font(.body)
                    .foregroundStyle(LinkColor.onSurface)
                    .lineLimit(1)
                Spacer(minLength: 0)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .listRowBackground(selected ? LinkColor.primaryContainer : LinkColor.groupedRow)
        .alignmentGuide(.listRowSeparatorLeading) { _ in 46 }
    }
}

/// A search result: the name (or number) with the match in bold, the number, and Call.
struct ResultRow: View {
    var result: ContactResult
    var query: String
    var selected = false
    var onTap: () -> Void
    var onCall: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            Button(action: onTap) {
                HStack(spacing: 12) {
                    PersonAvatar(name: result.name, contactId: result.contactId, size: 36)
                    VStack(alignment: .leading, spacing: 2) {
                        MatchText(text: result.title, query: query, isNumber: result.name == nil)
                            .font(.body)
                            .foregroundStyle(LinkColor.onSurface)
                            .lineLimit(1)
                        if let subtitle = result.subtitle {
                            MatchText(text: subtitle, query: query, isNumber: true)
                                .font(.subheadline)
                                .foregroundStyle(LinkColor.onSurfaceVariant)
                                .lineLimit(1)
                        }
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if FavouritesRules.canStar(result.dialable) {
                RoundIconButton(symbol: "phone.fill", label: "Call \(result.title)", action: onCall)
            }
        }
        .listRowBackground(selected ? LinkColor.primaryContainer : LinkColor.groupedRow)
    }
}

private struct ContactPlaceholderRow: View {
    var index: Int

    var body: some View {
        HStack(spacing: 12) {
            Circle().fill(LinkColor.surfaceContainerHighest).frame(width: 34, height: 34)
            Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: [130, 110, 150, 96][index % 4], height: 14)
        }
        .padding(.vertical, 4)
    }
}
