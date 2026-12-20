import LinkKit
import SwiftUI
import UIKit

// The Messages screens (docs/sms.md 5.1): the conversation list, a conversation and a new
// message. They take plain values; LinkRootView builds them from the model's SMS state.

public struct MessagesUiState: Sendable, Equatable {
    public var rows: [SMSConversationRow]
    /// The server's SMS status or "can't reach the Link server" (docs/sms.md 5.1).
    public var banner: String?
    public var offline: Bool
    /// Nothing loaded yet and the first load is running: placeholder rows.
    public var loading: Bool
    /// Unfolded: the conversation open in the right pane.
    public var selectedPeer: String?
    public var line: LineStatus
    public var query: String
    /// The favourites' contact keys (the long press's Add to or Remove from favourites).
    public var favouriteKeys: Set<String>
    public var favouritesEditable: Bool
    /// WhatsApp's lane (design B); nil: the server has no WhatsApp, Messages is texts only.
    public var whatsapp: WhatsAppLaneUiState?

    public init(
        rows: [SMSConversationRow] = [], banner: String? = nil, offline: Bool = false, loading: Bool = false, selectedPeer: String? = nil,
        line: LineStatus = .ready, query: String = "", favouriteKeys: Set<String> = [], favouritesEditable: Bool = true,
        whatsapp: WhatsAppLaneUiState? = nil
    ) {
        self.whatsapp = whatsapp
        self.rows = rows
        self.banner = banner
        self.offline = offline
        self.loading = loading
        self.selectedPeer = selectedPeer
        self.line = line
        self.query = query
        self.favouriteKeys = favouriteKeys
        self.favouritesEditable = favouritesEditable
    }

    /// The list's own banner, unless the line banner says the same (the server is out of reach).
    var listBanner: String? { offline && line == .offline ? nil : banner }

    func favourite(_ peer: String) -> Bool {
        ContactNumber.key(peer).map(favouriteKeys.contains) ?? false
    }
}

public struct ConversationUiState: Sendable, Equatable {
    /// E.164, or the sender's name ("Odido").
    public var peer: String
    /// The contact with this number, if any.
    public var contact: ContactMatch?
    public var items: [SMSThreadItem]
    public var draft: String
    public var check: SMSBodyCheck
    public var banner: String?
    public var offline: Bool
    public var composerOn: Bool
    /// WhatsApp shows in Messages: the Texts lane's intro and route line.
    public var lanes: Bool
    /// The same person's WhatsApp chat: the lane switch in the header.
    public var whatsappChat: String?
    /// That chat has unread messages: a dot on the switch.
    public var whatsappUnread: Bool
    /// A WhatsApp draft just moved here: says it goes as an SMS only on Send.
    public var movedNote: Bool

    public init(
        peer: String, contact: ContactMatch? = nil, items: [SMSThreadItem] = [], draft: String = "", check: SMSBodyCheck? = nil,
        banner: String? = nil, offline: Bool = false, composerOn: Bool = true, lanes: Bool = false, whatsappChat: String? = nil,
        whatsappUnread: Bool = false, movedNote: Bool = false
    ) {
        self.lanes = lanes
        self.whatsappChat = whatsappChat
        self.whatsappUnread = whatsappUnread
        self.movedNote = movedNote
        self.peer = peer
        self.contact = contact
        self.items = items
        self.draft = draft
        self.check = check ?? SMSRules.check(draft)
        self.banner = banner
        self.offline = offline
        self.composerOn = composerOn
    }

    /// The contact's name, the number, or the sender's name.
    public var title: String { contact?.name ?? SMSRules.title(peer: peer) }
    /// Under a contact's name its number and label ("06 1234 5678 · Mobile"); under a
    /// number "Mobile" or "Landline".
    public var subtitle: String? {
        if let contact { return ContactText.numberLine(peer, label: contact.label) }
        return SMSRules.subtitle(peer: peer)
    }
    public var callable: Bool { SMSRules.callable(peer: peer) }
    /// Instead of the composer: "You can't reply to Odido." or the number's refusal.
    public var replyBlock: String? { SMSRules.replyBlock(peer: peer) }
    public var canSend: Bool { composerOn && replyBlock == nil && check.ok }
}

public struct NewMessageUiState: Sendable, Equatable {
    /// As typed.
    public var to: String
    /// The refusal from the last tap on Send, until the number changes.
    public var toError: String?
    /// The contact with the number in "To", if any.
    public var toContact: ContactMatch?
    public var draft: String
    public var check: SMSBodyCheck
    public var banner: String?
    public var offline: Bool
    public var composerOn: Bool
    /// Contacts and numbers for what "To" holds, a row per number.
    public var suggestions: [ContactResult]
    /// WhatsApp shows in Messages: WhatsApp | Text at the top, and the route under the composer.
    public var lanes: Bool

    public init(
        to: String = "", toError: String? = nil, toContact: ContactMatch? = nil, draft: String = "", check: SMSBodyCheck? = nil,
        banner: String? = nil, offline: Bool = false, composerOn: Bool = true, suggestions: [ContactResult] = [], lanes: Bool = false
    ) {
        self.lanes = lanes
        self.to = to
        self.toError = toError
        self.toContact = toContact
        self.draft = draft
        self.check = check ?? SMSRules.check(draft)
        self.banner = banner
        self.offline = offline
        self.composerOn = composerOn
        self.suggestions = suggestions
    }

    /// Suggestions show until "To" holds a whole number.
    public var suggesting: Bool {
        guard !suggestions.isEmpty, !to.allSatisfy(\.isWhitespace) else { return false }
        if case .allowed = NumberRules.normalizeOutbound(to) { return false }
        return true
    }

    /// Under "To" when the number can be texted: the contact ("Sanne Visser · Mobile") or
    /// the kind of number.
    public var toDetail: String? {
        if let toContact { return [toContact.name, toContact.label ?? PhoneFormat.kindLabel(to)].compactMap { $0 }.joined(separator: " · ") }
        return PhoneFormat.kindLabel(to)
    }

    /// Under "To": the last refusal, or one more digits can't fix (112, 0900…, +44…).
    public var toLine: String? { toError ?? NumberRules.liveRefusal(to).map(SMSRules.recipientMessage) }
    public var canSend: Bool { composerOn && check.ok && !to.allSatisfy(\.isWhitespace) && toLine == nil }
}

// MARK: - The list

/// Every conversation of the shared inbox, newest first.
public struct MessagesScreen: View {
    var state: MessagesUiState
    var onRow: (String) -> Void
    var onNew: () -> Void
    var onQuery: (String) -> Void
    var onFavourite: (String) -> Void
    var onCopy: (String) -> Void
    /// Delete the messages currently shown for this peer on every phone.
    var onDelete: (String) -> Void
    var onSettings: () -> Void
    var onRefresh: @Sendable () async -> Void
    var onLane: (MessagesLane) -> Void
    var onChat: (String) -> Void
    var onWhatsApp: (WhatsAppLaneAction) -> Void
    var onMoreChats: () -> Void

    @Environment(\.foldSplit) private var split
    /// The conversation "Delete conversation?" asks about.
    @State private var confirming: SMSConversationRow?

    /// - Parameter confirmingPeer: opens with "Delete conversation?" asked about this
    ///   conversation (screenshots).
    public init(
        state: MessagesUiState,
        onRow: @escaping (String) -> Void = { _ in },
        onNew: @escaping () -> Void = {},
        onQuery: @escaping (String) -> Void = { _ in },
        onFavourite: @escaping (String) -> Void = { _ in },
        onCopy: @escaping (String) -> Void = { _ in },
        onDelete: @escaping (String) -> Void = { _ in },
        onSettings: @escaping () -> Void = {},
        onRefresh: @escaping @Sendable () async -> Void = {},
        onLane: @escaping (MessagesLane) -> Void = { _ in },
        onChat: @escaping (String) -> Void = { _ in },
        onWhatsApp: @escaping (WhatsAppLaneAction) -> Void = { _ in },
        onMoreChats: @escaping () -> Void = {},
        confirmingPeer: String? = nil
    ) {
        self.state = state
        self.onLane = onLane
        self.onChat = onChat
        self.onWhatsApp = onWhatsApp
        self.onMoreChats = onMoreChats
        self.onRow = onRow
        self.onNew = onNew
        self.onQuery = onQuery
        self.onFavourite = onFavourite
        self.onCopy = onCopy
        self.onDelete = onDelete
        self.onSettings = onSettings
        self.onRefresh = onRefresh
        _confirming = State(initialValue: confirmingPeer.flatMap { peer in state.rows.first { $0.peer == peer } })
    }

    public var body: some View {
        List {
            LineBannerSection(status: state.line, onTap: onSettings)
            if let wa = state.whatsapp {
                lanes(wa)
            } else {
                texts
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .refreshable { [onRefresh] in await onRefresh() }
        // Unfolded, search sits under the title: the pane's tab bar is at the bottom.
        .searchable(
            text: Binding(get: { state.query }, set: onQuery),
            placement: split ? .navigationBarDrawer(displayMode: .always) : .automatic,
            prompt: state.whatsapp == nil ? "Name or number" : WhatsAppText.searchPrompt
        )
        .searchToolbarBehavior(split ? .automatic : .minimize)
        // Swipe left for texts, right for WhatsApp (a text row's own swipe stays Delete).
        .simultaneousGesture(laneSwipe)
        .navigationTitle("Messages")
        // Unfolded: the large title beside the toolbar's buttons, so the list keeps its room.
        .toolbarTitleDisplayMode(split ? .inlineLarge : .large)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("New message", systemImage: "square.and.pencil", action: onNew)
            }
        }
        .confirmationDialog(
            "Delete conversation?",
            isPresented: Binding(get: { confirming != nil }, set: { if !$0 { confirming = nil } }),
            titleVisibility: .visible,
            presenting: confirming
        ) { row in
            Button("Delete", role: .destructive) { onDelete(row.peer) }
            Button("Cancel", role: .cancel) {}
        } message: { row in
            Text("Link will delete the messages shown here with \(row.title) from all your phones. New messages will stay.")
        }
        .tint(LinkColor.primary)
    }

    private var laneSwipe: some Gesture {
        DragGesture(minimumDistance: 30).onEnded { value in
            guard let wa = state.whatsapp, state.query.allSatisfy(\.isWhitespace) else { return }
            let dx = value.translation.width
            guard abs(dx) > 80, abs(dx) > abs(value.translation.height) * 2 else { return }
            if dx < 0, wa.lane == .whatsapp { onLane(.texts) }
            if dx > 0, wa.lane == .texts { onLane(.whatsapp) }
        }
    }

    // MARK: Lanes

    @ViewBuilder private func lanes(_ wa: WhatsAppLaneUiState) -> some View {
        if !state.query.allSatisfy(\.isWhitespace) {
            searchResults(wa)
        } else {
            Section {
                LaneSegment(
                    lane: wa.lane, unread: wa.unread, textsUnread: wa.textsUnread, waOff: !wa.connection.canSend && wa.connection != .absent,
                    onPick: onLane
                )
                .listRowInsets(EdgeInsets(top: 2, leading: 0, bottom: 6, trailing: 0))
                .listRowBackground(Color.clear)
                laneHeader(wa)
                    .listRowInsets(EdgeInsets(top: 0, leading: 6, bottom: 0, trailing: 6))
                    .listRowBackground(Color.clear)
            }
            .listRowSeparator(.hidden)
            // The lane's rows follow their header closely, as one block.
            .listSectionSpacing(4)
            if wa.lane == .whatsapp {
                whatsapp(wa)
            } else {
                texts
            }
            Section {
            } footer: {
                Text(wa.lane == .whatsapp ? WhatsAppText.laneFooter : WhatsAppText.textsFooter)
            }
        }
    }

    /// The lane's card shows instead of its header and rows: WhatsApp can't be used. While
    /// Link's WhatsApp is only unavailable, the chats kept on this phone show instead.
    private func showsCard(_ wa: WhatsAppLaneUiState) -> Bool {
        wa.unusable != nil && (wa.rows.isEmpty || wa.connection != .unavailable)
    }

    @ViewBuilder private func laneHeader(_ wa: WhatsAppLaneUiState) -> some View {
        if wa.lane == .texts {
            LaneHeader(symbol: "message.fill", tint: LinkColor.primary, text: WhatsAppText.textsHeader)
        } else if !showsCard(wa), let header = WhatsAppText.header(wa.connection) {
            // Resume while paused; Manage only while Link reports a link it can change.
            let paused = wa.connection == .paused
            LaneHeader(
                symbol: paused ? "pause.circle.fill" : "bubble.left.fill", tint: LinkColor.wa, text: header.text, warn: header.warn,
                action: paused ? WhatsAppText.resume : wa.connection.linked ? WhatsAppText.manage : nil,
                busy: paused && wa.resuming, note: paused ? wa.resumeNote : nil
            ) { onWhatsApp(paused ? .resume : .settings) }
        }
    }

    @ViewBuilder private func whatsapp(_ wa: WhatsAppLaneUiState) -> some View {
        if let unusable = wa.unusable, showsCard(wa) {
            Section {
                VStack(spacing: 10) {
                    Image(systemName: "bubble.left.and.bubble.right")
                        .font(.largeTitle)
                        .foregroundStyle(LinkColor.wa)
                        .accessibilityHidden(true)
                    Text(unusable.title).font(.headline).foregroundStyle(LinkColor.onSurface).multilineTextAlignment(.center)
                    Text(unusable.body)
                        .font(.subheadline)
                        .multilineTextAlignment(.center)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                    // Only where Link links from the state it reports.
                    if unusable.canLink {
                        Button { onWhatsApp(.settings) } label: {
                            HStack(spacing: 6) {
                                Image(systemName: "link").accessibilityHidden(true)
                                Text(WhatsAppText.linkWhatsApp)
                            }
                            .padding(.horizontal, 6)
                        }
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .padding(.top, 4)
                    }
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 18)
            }
            .listRowBackground(LinkColor.groupedRow)
        } else if wa.loading && wa.rows.isEmpty {
            Section {
                ForEach(0..<5, id: \.self) { MessagePlaceholderRow(index: $0) }
            }
            .listRowBackground(LinkColor.groupedRow)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Loading WhatsApp")
        } else if wa.rows.isEmpty {
            Section {
                Text("No WhatsApp chats on Link yet. New messages show here as they arrive. Older ones stay on your primary phone.")
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.vertical, 8)
            }
            .listRowBackground(LinkColor.groupedRow)
        } else {
            Section {
                ForEach(wa.rows) { row in
                    WhatsAppRowView(row: row) { onChat(row.chatId) }
                        .listRowBackground(row.chatId == wa.selectedChat ? LinkColor.waContainer : LinkColor.groupedRow)
                }
                if wa.moreChats {
                    ProgressView()
                        .frame(maxWidth: .infinity)
                        .onAppear(perform: onMoreChats)
                        .listRowBackground(LinkColor.groupedRow)
                }
            }
        }
    }

    @ViewBuilder private func searchResults(_ wa: WhatsAppLaneUiState) -> some View {
        if wa.connection.linked || wa.connection == .unreachable || wa.connection == .unavailable {
            if !wa.searchRows.isEmpty || wa.searching {
                Section {
                    if wa.searchRows.isEmpty {
                        ProgressView().frame(maxWidth: .infinity)
                    }
                    // A chat can match more than once (its name, and words in its messages):
                    // each hit has its own id.
                    ForEach(wa.searchRows) { row in
                        WhatsAppRowView(row: row) { onChat(row.chatId) }
                    }
                } header: {
                    Label(WhatsAppText.lane, systemImage: "bubble.left.fill").foregroundStyle(LinkColor.waText)
                }
                .listRowBackground(LinkColor.groupedRow)
            }
        }
        if !state.rows.isEmpty {
            Section {
                ForEach(state.rows) { row in
                    ConversationRowView(row: row) { onRow(row.peer) }
                }
            } header: {
                Label(WhatsAppText.textsLane, systemImage: "message.fill").foregroundStyle(LinkColor.primary)
            }
            .listRowBackground(LinkColor.groupedRow)
        }
        if state.rows.isEmpty && wa.searchRows.isEmpty && !wa.searching {
            Text(WhatsAppText.noResults(state.query.trimmingCharacters(in: .whitespacesAndNewlines)))
                .font(.subheadline)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .frame(maxWidth: .infinity)
                .listRowBackground(Color.clear)
        }
    }

    /// The texts: the inbox's banner, its rows, or why there are none.
    @ViewBuilder private var texts: some View {
            if let banner = state.listBanner {
                Section {
                    Banner(symbol: state.offline ? "icloud.slash" : "exclamationmark.bubble", text: banner)
                        .foregroundStyle(LinkColor.onSurface)
                }
                .listRowBackground(LinkColor.surfaceContainerHigh)
            }
            if state.loading {
                Section {
                    ForEach(0..<6, id: \.self) { MessagePlaceholderRow(index: $0) }
                }
                .listRowBackground(LinkColor.groupedRow)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Loading messages")
            } else if state.rows.isEmpty {
                Group {
                    if state.query.allSatisfy(\.isWhitespace) {
                        ContentUnavailableView {
                            Label(SMSRules.emptyTitle, systemImage: "message")
                        } description: {
                            Text(SMSRules.emptyBody)
                        }
                    } else {
                        ContentUnavailableView.search(text: state.query)
                    }
                }
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .listRowBackground(Color.clear)
            } else {
                Section {
                    ForEach(state.rows) { row in
                        ConversationRowView(row: row) { onRow(row.peer) }
                            .listRowBackground(row.peer == state.selectedPeer ? LinkColor.primaryContainer : LinkColor.groupedRow)
                            .contextMenu {
                                if SMSRules.looksLikeNumber(row.peer) {
                                    if FavouritesRules.canStar(row.peer) {
                                        let favourite = state.favourite(row.peer)
                                        Button(favourite ? "Remove from favourites" : "Add to favourites", systemImage: favourite ? "star.slash" : "star") {
                                            onFavourite(row.peer)
                                        }
                                        .disabled(!state.favouritesEditable)
                                    }
                                    Button("Copy number", systemImage: "doc.on.doc") { onCopy(row.peer) }
                                }
                            }
                            // Asks first, so a swipe by mistake doesn't lose a conversation. Not
                            // the destructive role: that takes the row away before the answer.
                            .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                Button("Delete", systemImage: "trash") { confirming = row }
                                    .tint(.red)
                            }
                    }
                }
            }
    }
}

/// What the WhatsApp lane's header and empty state ask for.
public enum WhatsAppLaneAction: Sendable, Equatable {
    case settings, resume
}

struct ConversationRowView: View {
    var row: SMSConversationRow
    var onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            HStack(spacing: 14) {
                PersonAvatar(look: .peer(row.peer, name: row.isContact ? row.title : nil), dot: row.unread > 0 ? LinkColor.primary : nil)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        Text(row.title)
                            .font(row.unread > 0 ? .body.weight(.semibold) : .body)
                            .foregroundStyle(LinkColor.onSurface)
                            .lineLimit(1)
                        Spacer(minLength: 0)
                        Text(row.time)
                            .font(.subheadline)
                            .foregroundStyle(row.unread > 0 ? LinkColor.primary : LinkColor.onSurfaceVariant)
                    }
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        if let trouble = row.trouble {
                            Text(trouble.text)
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(trouble == .notSure ? LinkColor.onWarnContainer : LinkColor.error)
                                .lineLimit(1)
                        } else {
                            Text(row.preview)
                                .font(row.unread > 0 ? .subheadline.weight(.medium) : .subheadline)
                                .foregroundStyle(row.unread > 0 ? LinkColor.onSurface : LinkColor.onSurfaceVariant)
                                .lineLimit(1)
                        }
                        Spacer(minLength: 0)
                        if row.unread > 0 {
                            Text("\(row.unread)")
                                .font(.caption.weight(.bold))
                                .monospacedDigit()
                                .foregroundStyle(LinkColor.onPrimary)
                                .padding(.horizontal, 6)
                                .frame(minWidth: 20, minHeight: 20)
                                .background(LinkColor.primary, in: Capsule())
                        }
                    }
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .padding(.vertical, 2)
        .alignmentGuide(.listRowSeparatorLeading) { _ in 54 }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(accessibilityText)
        .accessibilityAddTraits(.isButton)
    }

    private var accessibilityText: String {
        var parts = [row.title]
        if row.unread > 0 { parts.append(row.unread == 1 ? "1 unread" : "\(row.unread) unread") }
        parts.append(row.trouble?.text ?? row.preview)
        parts.append(row.time)
        return parts.joined(separator: ", ")
    }
}

struct MessagePlaceholderRow: View {
    var index: Int

    var body: some View {
        HStack(spacing: 14) {
            Circle().fill(LinkColor.surfaceContainerHighest).frame(width: 40, height: 40)
            VStack(alignment: .leading, spacing: 8) {
                Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: index % 2 == 0 ? 120 : 100, height: 14)
                Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: index % 3 == 0 ? 220 : 180, height: 12)
            }
        }
        .padding(.vertical, 6)
    }
}

/// Unfolded, before a conversation is picked.
public struct MessagesPlaceholder: View {
    public init() {}

    public var body: some View {
        ContentUnavailableView {
            Label("Messages", systemImage: "message")
        } description: {
            Text(SMSRules.pickConversation)
        }
        .foregroundStyle(LinkColor.onSurfaceVariant)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinkColor.surface)
    }
}

// MARK: - A conversation

/// One conversation: bubbles oldest first under day headers, the composer at the bottom.
/// Folded it's pushed over the list with its title in the navigation bar; unfolded it fills
/// the right pane under the Keypad · Messages · Settings picker, with its own header.
public struct ConversationScreen: View {
    var state: ConversationUiState
    var onDraft: (String) -> Void
    var onSend: () -> Void
    var onAction: (SMSAction, String) -> Void
    var onCall: () -> Void
    /// The title opens the person page (numbers only).
    var onTitle: (() -> Void)?
    /// The header's WhatsApp | Texts switch: to the same person's WhatsApp chat.
    var onWhatsApp: () -> Void

    @Environment(\.foldSplit) private var split

    public init(
        state: ConversationUiState,
        onDraft: @escaping (String) -> Void = { _ in },
        onSend: @escaping () -> Void = {},
        onAction: @escaping (SMSAction, String) -> Void = { _, _ in },
        onCall: @escaping () -> Void = {},
        onTitle: (() -> Void)? = nil,
        onWhatsApp: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onWhatsApp = onWhatsApp
        self.onDraft = onDraft
        self.onSend = onSend
        self.onAction = onAction
        self.onCall = onCall
        self.onTitle = onTitle
    }

    public var body: some View {
        ScrollView {
            LazyVStack(spacing: 6) {
                if state.lanes {
                    LaneIntro(whatsapp: false, text: WhatsAppText.textsIntro(state.title))
                }
                ForEach(state.items) { item in
                    switch item {
                    case .day(let label):
                        Text(label)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                            .padding(.top, 14)
                            .padding(.bottom, 4)
                            .accessibilityAddTraits(.isHeader)
                    case .bubble(let bubble):
                        BubbleView(bubble: bubble) { onAction($0, bubble.id) }
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .defaultScrollAnchor(.bottom)
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .top, spacing: 0) {
            if split {
                header
            } else if state.lanes {
                laneHeader
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) { bottom }
        .background(LinkColor.surfaceContainerLowest)
        .navigationTitle(split || state.lanes ? "" : state.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if !split {
                if !state.lanes {
                    ToolbarItem(placement: .principal) {
                        Button { onTitle?() } label: {
                            VStack(spacing: 0) {
                                Text(state.title).font(.headline).foregroundStyle(LinkColor.onSurface)
                                if let subtitle = state.subtitle {
                                    Text(subtitle).font(.caption).foregroundStyle(LinkColor.onSurfaceVariant)
                                }
                            }
                        }
                        .buttonStyle(.plain)
                        .disabled(onTitle == nil)
                        .accessibilityElement(children: .combine)
                        .accessibilityHint(onTitle == nil ? "" : "Opens their page")
                    }
                }
                if state.callable {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Call \(state.title)", systemImage: "phone.fill", action: onCall)
                    }
                }
            }
        }
        .toolbar(split ? .automatic : .hidden, for: .tabBar)
        .tint(LinkColor.primary)
    }

    private var header: some View {
        HStack(spacing: 12) {
            Button { onTitle?() } label: {
                HStack(spacing: 12) {
                    PersonAvatar(look: .peer(state.peer, name: state.contact?.name))
                    VStack(alignment: .leading, spacing: 1) {
                        Text(state.title)
                            .font(.headline)
                            .foregroundStyle(LinkColor.onSurface)
                            .lineLimit(1)
                        if let subtitle = state.subtitle {
                            Text(subtitle).font(.subheadline).foregroundStyle(LinkColor.onSurfaceVariant)
                        }
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(onTitle == nil)
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
            .accessibilityHint(onTitle == nil ? "" : "Opens their page")
            Spacer(minLength: 0)
            if state.whatsappChat != nil {
                switcher
            } else if state.lanes {
                LaneTag(text: WhatsAppText.textsLane, whatsapp: false)
            }
            if state.callable {
                Button(action: onCall) {
                    Image(systemName: "phone.fill")
                        .frame(width: 22, height: 22)
                }
                .buttonStyle(.bordered)
                .buttonBorderShape(.circle)
                .accessibilityLabel("Call \(state.title)")
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(LinkColor.surfaceContainerLowest)
        .overlay(alignment: .bottom) { Divider() }
    }

    private var switcher: some View {
        LaneSwitch(lane: .texts, otherUnread: state.whatsappUnread, name: state.title) { lane in
            if lane == .whatsapp { onWhatsApp() }
        }
    }

    /// Folded with WhatsApp around: the face, the name and the lane switch (or a Texts tag)
    /// under the navigation bar, as the WhatsApp chat has them.
    private var laneHeader: some View {
        VStack(spacing: 6) {
            Button { onTitle?() } label: {
                VStack(spacing: 6) {
                    PersonAvatar(look: .peer(state.peer, name: state.contact?.name), size: 42)
                    Text(state.title)
                        .font(.headline)
                        .foregroundStyle(LinkColor.onSurface)
                        .lineLimit(1)
                }
            }
            .buttonStyle(.plain)
            .disabled(onTitle == nil)
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
            .accessibilityHint(onTitle == nil ? "" : "Opens their page")
            if state.whatsappChat != nil {
                switcher
            } else {
                LaneTag(text: WhatsAppText.textsLane, whatsapp: false)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, 16)
        .padding(.bottom, 10)
        .background(LinkColor.surfaceContainerLowest)
        .overlay(alignment: .bottom) { Divider() }
    }

    @ViewBuilder private var bottom: some View {
        if let block = state.replyBlock {
            ComposerNote(symbol: "nosign", text: block)
        } else if !state.composerOn {
            ComposerNote(symbol: "exclamationmark.bubble", text: state.banner ?? "")
        } else {
            Composer(
                draft: state.draft, check: state.check, canSend: state.canSend, banner: state.banner, offline: state.offline,
                note: state.movedNote ? WhatsAppText.movedToTexts : nil, route: state.lanes ? WhatsAppText.textRoute : nil,
                onDraft: onDraft, onSend: onSend
            )
        }
    }
}

/// A bubble with its status line, its buttons and what Check now or Try again said.
struct BubbleView: View {
    var bubble: SMSBubble
    var onAction: (SMSAction) -> Void

    var body: some View {
        let alignment: HorizontalAlignment = bubble.outgoing ? .trailing : .leading
        VStack(alignment: alignment, spacing: 4) {
            MessageText(bubble.body, linkColor: bubble.outgoing ? LinkColor.onPrimary : LinkColor.primary)
                .font(.body)
                // Sent: white on blue; received: on grey, as iPhone Messages.
                .foregroundStyle(bubble.outgoing ? LinkColor.onPrimary : LinkColor.onSurface)
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .background(
                    bubble.outgoing ? LinkColor.primary : LinkColor.surfaceContainerHigh,
                    in: RoundedRectangle(cornerRadius: 18, style: .continuous)
                )
                .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: 18, style: .continuous))
                // The long press: Copy, and Delete for this one message (on every phone).
                .contextMenu {
                    Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = bubble.body }
                    if bubble.deletable {
                        Button("Delete", systemImage: "trash", role: .destructive) { onAction(.delete) }
                    }
                }
            HStack(spacing: 6) {
                if bubble.busy {
                    ProgressView().controlSize(.mini)
                }
                Text(bubble.status)
                    .font(bubble.tone == .plain ? .caption : .caption.weight(.semibold))
                    .foregroundStyle(statusColour)
                    .multilineTextAlignment(bubble.outgoing ? .trailing : .leading)
            }
            .padding(.horizontal, 4)
            if !bubble.actions.isEmpty {
                HStack(spacing: 8) {
                    ForEach(bubble.actions, id: \.self) { action in
                        Button(action.label, role: action == .delete ? .destructive : nil) { onAction(action) }
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                            .controlSize(.small)
                            .disabled(bubble.busy)
                    }
                }
            }
            if let note = bubble.note {
                Text(note)
                    .font(.caption)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .multilineTextAlignment(bubble.outgoing ? .trailing : .leading)
                    .padding(.horizontal, 4)
            }
        }
        .frame(maxWidth: .infinity, alignment: bubble.outgoing ? .trailing : .leading)
        .padding(bubble.outgoing ? .leading : .trailing, 44)
        .padding(.vertical, 2)
        .accessibilityElement(children: .contain)
    }

    private var statusColour: Color {
        switch bubble.tone {
        case .plain: LinkColor.onSurfaceVariant
        case .warn: LinkColor.onWarnContainer
        case .error: LinkColor.error
        }
    }
}

/// "Text message", the counter and Send; the body's refusal under it.
struct Composer: View {
    var draft: String
    var check: SMSBodyCheck
    var canSend: Bool
    var banner: String?
    var offline: Bool
    /// Over the field: a draft moved here from WhatsApp.
    var note: String? = nil
    /// Under the field with WhatsApp around: "Text from the Gateway".
    var route: String? = nil
    var onDraft: (String) -> Void
    var onSend: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let banner {
                Banner(symbol: offline ? "icloud.slash" : "exclamationmark.bubble", text: banner)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 4)
                    .padding(.bottom, 2)
            }
            if let note {
                Banner(symbol: "arrow.right.circle", text: note)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 4)
                    .padding(.bottom, 2)
            }
            HStack(alignment: .bottom, spacing: 8) {
                TextField("Text message", text: Binding(get: { draft }, set: onDraft), axis: .vertical)
                    .lineLimit(1...5)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                Button(action: onSend) {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 34))
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(
                            canSend ? LinkColor.onPrimary : LinkColor.surfaceContainerLowest,
                            canSend ? LinkColor.primary : LinkColor.outlineVariant
                        )
                }
                .buttonStyle(.plain)
                .disabled(!canSend)
                .accessibilityLabel("Send")
            }
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                if let error = check.error {
                    Text(error).foregroundStyle(LinkColor.error)
                } else if let route {
                    HStack(spacing: 4) {
                        Image(systemName: "message.fill").foregroundStyle(LinkColor.primary).accessibilityHidden(true)
                        Text(route).foregroundStyle(LinkColor.onSurfaceVariant)
                    }
                }
                Spacer(minLength: 0)
                Text(check.counter)
                    .monospacedDigit()
                    .foregroundStyle(check.refusal == .tooLong ? LinkColor.error : LinkColor.onSurfaceVariant)
                    .accessibilityLabel("\(check.count) of \(check.maxChars) characters")
            }
            .font(.caption)
            .padding(.horizontal, 6)
        }
        .padding(.horizontal, 12)
        .padding(.top, 8)
        .padding(.bottom, 6)
        .background(LinkColor.surfaceContainerLowest)
        .overlay(alignment: .top) { Divider() }
    }
}

/// In place of the composer: why there is none.
struct ComposerNote: View {
    var symbol: String
    var text: String

    var body: some View {
        Banner(symbol: symbol, text: text)
            .foregroundStyle(LinkColor.onSurfaceVariant)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 20)
            .padding(.vertical, 14)
            .background(LinkColor.surfaceContainerLow)
            .overlay(alignment: .top) { Divider() }
    }
}

// MARK: - New message

/// "To" and the composer. After a send it gives way to that number's conversation.
public struct NewMessageScreen: View {
    var state: NewMessageUiState
    var focusOnAppear: Bool
    var onTo: (String) -> Void
    var onDraft: (String) -> Void
    var onSend: () -> Void
    var onContacts: () -> Void
    var onPick: (ContactResult) -> Void
    /// WhatsApp | Text: to a new WhatsApp message.
    var onWhatsApp: () -> Void

    @Environment(\.foldSplit) private var split
    @FocusState private var toFocused: Bool

    public init(
        state: NewMessageUiState,
        focusOnAppear: Bool = false,
        onTo: @escaping (String) -> Void = { _ in },
        onDraft: @escaping (String) -> Void = { _ in },
        onSend: @escaping () -> Void = {},
        onContacts: @escaping () -> Void = {},
        onPick: @escaping (ContactResult) -> Void = { _ in },
        onWhatsApp: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onWhatsApp = onWhatsApp
        self.focusOnAppear = focusOnAppear
        self.onTo = onTo
        self.onDraft = onDraft
        self.onSend = onSend
        self.onContacts = onContacts
        self.onPick = onPick
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if split {
                Text("New message")
                    .font(.headline)
                    .foregroundStyle(LinkColor.onSurface)
                    .padding(.horizontal, 16)
                    .padding(.top, 14)
                    .accessibilityAddTraits(.isHeader)
            }
            if state.lanes {
                NewLanePicker(lane: .texts) { if $0 == .whatsapp { onWhatsApp() } }
                    .padding(.horizontal, 16)
                    .padding(.top, 10)
            }
            HStack(spacing: 12) {
                Text("To")
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                TextField("Name or number", text: Binding(get: { state.to }, set: onTo))
                    .keyboardType(.namePhonePad)
                    .autocorrectionDisabled()
                    .textContentType(.telephoneNumber)
                    .foregroundStyle(LinkColor.onSurface)
                    .focused($toFocused)
                    .accessibilityLabel("To")
                Button(action: onContacts) {
                    Image(systemName: "person.crop.circle")
                        .font(.title3)
                        .foregroundStyle(LinkColor.primary)
                        .frame(width: 32, height: 32)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Choose from contacts")
            }
            .font(.body)
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            if let line = state.toLine {
                Text(line)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.error)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 10)
            } else if let detail = state.toDetail {
                Text(detail)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 10)
            }
            Divider()
            if state.suggesting {
                suggestions
            }
            Spacer(minLength: 0)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if state.composerOn {
                Composer(
                    draft: state.draft, check: state.check, canSend: state.canSend, banner: state.banner, offline: state.offline,
                    route: state.lanes ? WhatsAppText.textRoute : nil, onDraft: onDraft, onSend: onSend
                )
            } else {
                ComposerNote(symbol: "exclamationmark.bubble", text: state.banner ?? "")
            }
        }
        .background(LinkColor.surface)
        .navigationTitle(split ? "" : "New message")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(split ? .automatic : .hidden, for: .tabBar)
        .tint(LinkColor.primary)
        .onAppear {
            if focusOnAppear && state.to.isEmpty { toFocused = true }
        }
    }

    /// Contacts by name or number, a row per number; a tap puts the number in "To".
    private var suggestions: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text("Contacts")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 16)
                    .padding(.top, 12)
                    .padding(.bottom, 4)
                ForEach(state.suggestions) { result in
                    Button { onPick(result) } label: {
                        HStack(spacing: 12) {
                            PersonAvatar(name: result.name, contactId: result.contactId, size: 36)
                            VStack(alignment: .leading, spacing: 1) {
                                MatchText(text: result.title, query: state.to, isNumber: result.name == nil)
                                    .font(.body)
                                    .foregroundStyle(LinkColor.onSurface)
                                    .lineLimit(1)
                                if let subtitle = result.subtitle {
                                    MatchText(text: subtitle, query: state.to, isNumber: true)
                                        .font(.footnote)
                                        .foregroundStyle(LinkColor.onSurfaceVariant)
                                        .lineLimit(1)
                                }
                            }
                            Spacer(minLength: 0)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .scrollDismissesKeyboard(.never)
    }
}
