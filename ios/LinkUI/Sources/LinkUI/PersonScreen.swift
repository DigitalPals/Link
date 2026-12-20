import LinkKit
import SwiftUI

public struct PersonUiState: Sendable, Equatable {
    public var info: PersonInfo
    /// Starring needs the Link server.
    public var favouritesEditable: Bool
    /// Why the last star didn't stick.
    public var favouriteError: String?

    public init(info: PersonInfo, favouritesEditable: Bool = true, favouriteError: String? = nil) {
        self.info = info
        self.favouritesEditable = favouritesEditable
        self.favouriteError = favouriteError
    }

    /// The first 20 calls and texts; "Show all" for the rest.
    public var shown: [TimelineItem] { Array(info.timeline.prefix(PersonRules.shown)) }
    public var more: Bool { info.timeline.count > PersonRules.shown }
    /// Under a number that isn't a contact: "Mobile", "Landline".
    public var subtitle: String? {
        guard info.name == nil, let number = info.numbers.first else { return nil }
        return number.label
    }
    /// Call, Message and the star act on this number.
    public var main: PersonNumber? { info.main }
    public var refusal: NumberRefusal? { main?.refusal }
}

/// One page per person, like iOS's contact card: the avatar and name, Call, Message and the
/// star for the first number, every number with its own buttons, then their calls and texts
/// from both phones, newest first.
public struct PersonScreen: View {
    var state: PersonUiState
    var onCall: (String) -> Void
    var onMessage: (String) -> Void
    var onFavourite: (String) -> Void
    var onCopy: (String) -> Void
    var onEdit: (String) -> Void
    var onCreate: (String) -> Void
    var onAddToExisting: (String) -> Void
    var onUsePhoneApp: (String) -> Void
    var onShowAll: () -> Void
    var onDismissError: () -> Void
    /// A call's transcript, by its call id.
    var onTranscript: (String) -> Void

    @Environment(\.foldSplit) private var split
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    public init(
        state: PersonUiState,
        onCall: @escaping (String) -> Void = { _ in },
        onMessage: @escaping (String) -> Void = { _ in },
        onFavourite: @escaping (String) -> Void = { _ in },
        onCopy: @escaping (String) -> Void = { _ in },
        onEdit: @escaping (String) -> Void = { _ in },
        onCreate: @escaping (String) -> Void = { _ in },
        onAddToExisting: @escaping (String) -> Void = { _ in },
        onUsePhoneApp: @escaping (String) -> Void = { _ in },
        onShowAll: @escaping () -> Void = {},
        onDismissError: @escaping () -> Void = {},
        onTranscript: @escaping (String) -> Void = { _ in }
    ) {
        self.onTranscript = onTranscript
        self.state = state
        self.onCall = onCall
        self.onMessage = onMessage
        self.onFavourite = onFavourite
        self.onCopy = onCopy
        self.onEdit = onEdit
        self.onCreate = onCreate
        self.onAddToExisting = onAddToExisting
        self.onUsePhoneApp = onUsePhoneApp
        self.onShowAll = onShowAll
        self.onDismissError = onDismissError
    }

    public var body: some View {
        let info = state.info
        List {
            Section {
                header
                    .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 4, trailing: 0))
                    .listRowBackground(Color.clear)
                if let error = state.favouriteError {
                    ToneCard(tone: .error, padding: 12) {
                        HStack(alignment: .firstTextBaseline) {
                            Banner(symbol: "star.slash", text: error)
                            Spacer(minLength: 0)
                            Button("OK", action: onDismissError).buttonStyle(.borderless)
                        }
                    }
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                }
            }
            .listSectionSpacing(8)
            Section {
                ForEach(info.numbers) { number in
                    NumberRow(
                        number: number, editable: state.favouritesEditable,
                        onCall: { onCall(number.dialable) }, onMessage: { onMessage(number.dialable) },
                        onFavourite: { onFavourite(number.dialable) }, onCopy: { onCopy(number.dialable) }
                    )
                }
            }
            if info.name == nil, let number = info.numbers.first {
                Section {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("Not in your contacts")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(LinkColor.onSurface)
                        HStack(spacing: 8) {
                            Button("Create contact", systemImage: "person.crop.circle.badge.plus") { onCreate(number.dialable) }
                                .buttonStyle(.borderedProminent)
                            Button("Add to existing") { onAddToExisting(number.dialable) }
                                .buttonStyle(.bordered)
                        }
                        .buttonBorderShape(.capsule)
                        .font(.subheadline.weight(.medium))
                    }
                    .padding(.vertical, 4)
                }
            }
            if let refusal = state.refusal, let number = state.main {
                Section {
                    refusalCard(refusal, number: number)
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                }
            }
            Section {
                if info.timeline.isEmpty {
                    Text("None on your mobile number.")
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                } else {
                    ForEach(state.shown) { TimelineRow(item: $0, onTranscript: onTranscript) }
                    if state.more {
                        Button("Show all", action: onShowAll)
                    }
                }
            } header: {
                Text("Calls and texts")
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .navigationTitle(info.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .principal) { Text("") }
            // Unfolded, the right pane has no navigation bar: the menu is in the header.
            if !split && hasMore {
                ToolbarItem(placement: .topBarTrailing) { moreMenu }
            }
        }
        .tint(LinkColor.primary)
    }

    /// ⋯: Edit in Contacts, Copy number.
    private var hasMore: Bool { state.info.contactId != nil || state.main != nil }

    private var moreMenu: some View {
        Menu("More", systemImage: "ellipsis") {
            if let id = state.info.contactId {
                Button("Edit in Contacts", systemImage: "pencil") { onEdit(id) }
            }
            if let number = state.main {
                Button("Copy number", systemImage: "doc.on.doc") { onCopy(number.dialable) }
            }
        }
    }

    /// Folded: the avatar over the name, centred. Unfolded, or on a short screen (a phone on
    /// its side): the avatar beside the name, so the numbers stay in view; unfolded with the
    /// ⋯ menu at the end of the row. Call, Message and the star under either.
    private var header: some View {
        let compact = verticalSizeClass == .compact && !split
        return VStack(spacing: 0) {
            if split || compact {
                HStack(spacing: 16) {
                    PersonAvatar(name: state.info.name, contactId: state.info.contactId, size: compact ? 56 : 72)
                    VStack(alignment: .leading, spacing: 2) {
                        title.font(.title2.weight(.semibold))
                        subtitle
                    }
                    Spacer(minLength: 0)
                    if split && hasMore {
                        moreMenu
                            .labelStyle(.iconOnly)
                            .buttonStyle(.glass)
                            .buttonBorderShape(.circle)
                            .controlSize(.large)
                    }
                }
                .padding(.horizontal, 4)
            } else {
                PersonAvatar(name: state.info.name, contactId: state.info.contactId, size: 88)
                title
                    .font(.title.weight(.regular))
                    .multilineTextAlignment(.center)
                    .padding(.top, 12)
                subtitle.padding(.top, 2)
            }
            tiles.padding(.top, compact ? 10 : 16)
        }
        .frame(maxWidth: .infinity)
        .padding(.top, compact ? 0 : 8)
    }

    private var title: some View {
        Text(state.info.title)
            .foregroundStyle(LinkColor.onSurface)
            .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private var subtitle: some View {
        if let subtitle = state.subtitle {
            Text(subtitle)
                .font(.subheadline)
                .foregroundStyle(LinkColor.onSurfaceVariant)
        }
    }

    private var tiles: some View {
        let main = state.main
        let callable = main?.callable == true
        return HStack(spacing: 8) {
            ActionTile(title: "Call", symbol: "phone.fill", prominent: true, enabled: callable) {
                if let main { onCall(main.dialable) }
            }
            ActionTile(title: "Message", symbol: "message.fill", enabled: callable) {
                if let main { onMessage(main.dialable) }
            }
            ActionTile(
                title: "Favourite",
                symbol: main?.favourite == true ? "star.fill" : "star",
                enabled: callable && state.favouritesEditable
            ) {
                if let main { onFavourite(main.dialable) }
            }
            .accessibilityLabel(main?.favourite == true ? "Remove from favourites" : "Add to favourites")
        }
    }

    private func refusalCard(_ refusal: NumberRefusal, number: PersonNumber) -> some View {
        ToneCard(tone: .error, padding: 14) {
            Banner(symbol: "nosign", title: refusal.message, text: "The phone's own dialer can call this number on your SIM.")
            HStack {
                Spacer()
                Button("Use phone app", systemImage: "arrow.up.forward.app") { onUsePhoneApp(number.dialable) }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .tint(LinkColor.onErrorContainer)
                    .foregroundStyle(LinkColor.errorContainer)
                    .font(.subheadline.weight(.semibold))
            }
            .padding(.top, 8)
        }
    }
}

/// Call, Message or the star under the name: a symbol over a word, on a rounded tile.
struct ActionTile: View {
    var title: String
    var symbol: String
    var prominent = false
    var enabled = true
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: symbol)
                    .font(.system(size: 17, weight: .semibold))
                Text(title)
                    .font(.caption)
            }
            .foregroundStyle(foreground)
            .frame(maxWidth: .infinity, minHeight: 56)
            .background(background, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
    }

    private var foreground: Color {
        guard enabled else { return LinkColor.onSurface.opacity(0.38) }
        return prominent ? LinkColor.onCall : LinkColor.primary
    }

    private var background: Color {
        guard enabled else { return LinkColor.onSurface.opacity(0.08) }
        // Call is blue: green only ever means answering.
        return prominent ? LinkColor.dial : LinkColor.groupedRow
    }
}

/// A number on a person page: its label (and the star when it's a favourite), the number,
/// and its own Message and Call.
struct NumberRow: View {
    var number: PersonNumber
    var editable: Bool
    var onCall: () -> Void
    var onMessage: () -> Void
    var onFavourite: () -> Void
    var onCopy: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 4) {
                    Text(number.label ?? "Phone")
                    if number.favourite {
                        Text("·")
                        Image(systemName: "star.fill").imageScale(.small).foregroundStyle(LinkColor.primary)
                        Text("Favourite")
                    }
                }
                .font(.footnote)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                Text(number.shown)
                    .font(.body)
                    .foregroundStyle(number.callable ? LinkColor.primary : LinkColor.onSurface)
                    .textSelection(.enabled)
            }
            .accessibilityElement(children: .combine)
            Spacer(minLength: 0)
            if number.callable {
                RoundIconButton(symbol: "message.fill", label: "Message \(number.shown)", action: onMessage)
                RoundIconButton(symbol: "phone.fill", label: "Call \(number.shown)", action: onCall)
            }
        }
        .padding(.vertical, 2)
        .contextMenu {
            if number.callable {
                Button("Call", systemImage: "phone", action: onCall)
                Button("Send message", systemImage: "message", action: onMessage)
                Button(number.favourite ? "Remove from favourites" : "Add to favourites", systemImage: number.favourite ? "star.slash" : "star", action: onFavourite)
                    .disabled(!editable)
            }
            Button("Copy number", systemImage: "doc.on.doc", action: onCopy)
        }
    }
}

/// A call or a text on a person page. A call with a transcript, or one the assistant
/// answered, opens its detail.
struct TimelineRow: View {
    var item: TimelineItem
    var onTranscript: (String) -> Void = { _ in }

    var body: some View {
        if item.opensDetail {
            Button { onTranscript(item.id) } label: { row }
                .buttonStyle(.plain)
                .accessibilityHint(item.assistant == .message ? "Opens the message" : item.transcript != nil ? "Opens the transcript" : "Opens the call")
        } else {
            row
        }
    }

    private var row: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Image(systemName: symbol)
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(item.missed ? LinkColor.error : LinkColor.onSurfaceVariant)
                .frame(width: 22)
            VStack(alignment: .leading, spacing: 2) {
                Text(item.title)
                    .font(.body)
                    .foregroundStyle(item.missed ? LinkColor.error : LinkColor.onSurface)
                    .lineLimit(2)
                if !item.detail.isEmpty || item.transcriptMark != nil || item.urgent {
                    HStack(spacing: 4) {
                        Text(item.detail)
                            .font(.footnote)
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                            .lineLimit(1)
                        if let mark = item.transcriptMark {
                            TranscriptMarkView(mark: mark)
                        }
                        if item.urgent {
                            UrgentMark()
                        }
                    }
                }
            }
            Spacer(minLength: 0)
            Text(item.time)
                .font(.subheadline)
                .foregroundStyle(LinkColor.onSurfaceVariant)
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    private var symbol: String {
        switch item.kind {
        case .call(let icon): CallSymbol.row(icon)
        case .textReceived: "message"
        case .textSent: "arrowshape.turn.up.right"
        }
    }
}

/// "Show all": every call and text with a person.
public struct PersonHistoryScreen: View {
    var title: String
    var items: [TimelineItem]
    var onTranscript: (String) -> Void

    @Environment(\.foldSplit) private var split

    public init(title: String, items: [TimelineItem], onTranscript: @escaping (String) -> Void = { _ in }) {
        self.title = title
        self.items = items
        self.onTranscript = onTranscript
    }

    public var body: some View {
        List {
            Section {
                ForEach(items) { TimelineRow(item: $0, onTranscript: onTranscript) }
            } header: {
                // Unfolded there's no navigation bar for the name.
                Text(split ? "Calls and texts · \(title)" : "Calls and texts")
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .tint(LinkColor.primary)
    }
}

/// A contact that's gone (deleted, or Contacts access changed) while its page was open.
public struct PersonGoneScreen: View {
    public init() {}

    public var body: some View {
        ContentUnavailableView("Contact not found", systemImage: "person.crop.circle.badge.questionmark", description: Text("It may have been deleted, or Link may no longer read it."))
            .foregroundStyle(LinkColor.onSurfaceVariant)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(LinkColor.surface)
    }
}
