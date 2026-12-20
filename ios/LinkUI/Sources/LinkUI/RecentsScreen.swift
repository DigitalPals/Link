import LinkKit
import SwiftUI

/// Recents' Conversations section: calls whose transcript, summary or assistant message has
/// what is typed in the search field (`POST /v1/history/search`).
public struct ConversationResultsUiState: Sendable, Equatable {
    /// The query searched (trimmed).
    public var query: String
    public var rows: [RecentRow]
    /// The first page is on its way.
    public var searching: Bool
    /// Show more is on its way.
    public var loadingMore: Bool
    /// Another page waits.
    public var canLoadMore: Bool
    /// Why the search failed; Try again shows.
    public var error: String?
    /// The query is longer than Link takes.
    public var tooLong: Bool
    /// Link answered the query (even with nothing).
    public var answered: Bool

    public init(
        query: String, rows: [RecentRow] = [], searching: Bool = false, loadingMore: Bool = false, canLoadMore: Bool = false,
        error: String? = nil, tooLong: Bool = false, answered: Bool = false
    ) {
        self.query = query
        self.rows = rows
        self.searching = searching
        self.loadingMore = loadingMore
        self.canLoadMore = canLoadMore
        self.error = error
        self.tooLong = tooLong
        self.answered = answered
    }

    /// Something shows besides "no results": rows, a spinner, an error or the length note.
    var showsSomething: Bool { !rows.isEmpty || searching || error != nil || tooLong }
}

public struct RecentsUiState: Sendable, Equatable {
    public var sections: [RecentsSection]
    public var missedOnly: Bool
    /// Unseen missed calls, shown on the Missed filter ("Missed · 2").
    public var unseenMissed: Int
    /// Nothing saved yet and the first fetch is running: the placeholder rows.
    public var loading: Bool
    public var offline: Bool
    /// Folded: the row showing its details.
    public var expandedId: String?
    /// Unfolded: the row whose number is on the keypad.
    public var selectedId: String?
    public var line: LineStatus
    public var query: String
    /// The favourites' contact keys (the long press's Add to or Remove from favourites).
    public var favouriteKeys: Set<String>
    public var favouritesEditable: Bool
    /// "The assistant is answering · Anna de Vries" while the assistant has a call (contract
    /// 4.16): shown above the list, which this phone can only watch.
    public var assistantCall: String?
    /// The assistant's call is suspected spam (contract 4.19): the bar says so.
    public var assistantCallSpam: Bool
    /// The Conversations section while something is typed; nil hides it (nothing typed, or a
    /// Link without conversation search).
    public var conversations: ConversationResultsUiState?

    public init(
        sections: [RecentsSection] = [], missedOnly: Bool = false, unseenMissed: Int = 0, loading: Bool = false,
        offline: Bool = false, expandedId: String? = nil, selectedId: String? = nil, line: LineStatus = .ready, query: String = "",
        favouriteKeys: Set<String> = [], favouritesEditable: Bool = true, assistantCall: String? = nil, assistantCallSpam: Bool = false,
        conversations: ConversationResultsUiState? = nil
    ) {
        self.sections = sections
        self.missedOnly = missedOnly
        self.unseenMissed = unseenMissed
        self.loading = loading
        self.offline = offline
        self.expandedId = expandedId
        self.selectedId = selectedId
        self.line = line
        self.query = query
        self.favouriteKeys = favouriteKeys
        self.favouritesEditable = favouritesEditable
        self.assistantCall = assistantCall
        self.assistantCallSpam = assistantCallSpam
        self.conversations = conversations
    }

    func favourite(_ row: RecentRow) -> Bool {
        row.callBack.flatMap(ContactNumber.key).map(favouriteKeys.contains) ?? false
    }
}

/// The shared call list: every phone's calls on the home line, by day, calls in a row from
/// one number folded into one row.
public struct RecentsScreen: View {
    var state: RecentsUiState
    var onFilter: @MainActor (Bool) -> Void
    var onRow: (RecentRow) -> Void
    var onCallBack: (RecentRow) -> Void
    var onCopy: (RecentRow) -> Void
    var onInfo: (RecentRow) -> Void
    var onMessage: (RecentRow) -> Void
    var onFavourite: (RecentRow) -> Void
    /// The row's swipe: deletes every call it stands for, on every phone, at once.
    var onDelete: (RecentRow) -> Void
    /// A call's transcript (its call id): the call's detail.
    var onTranscript: (String) -> Void
    var onQuery: (String) -> Void
    var onSettings: () -> Void
    var onRefresh: @Sendable () async -> Void
    /// The bar of the call the assistant has: its view.
    var onAssistantCall: () -> Void
    /// Conversations: Show more.
    var onMoreConversations: () -> Void
    /// Conversations: Try again after a failed search.
    var onRetryConversations: () -> Void

    @Environment(\.foldSplit) private var split
    /// Unfolded, a row's details (a tap there puts its number on the keypad instead).
    @State private var detailRow: RecentRow?

    public init(
        state: RecentsUiState,
        onFilter: @escaping @MainActor (Bool) -> Void = { _ in },
        onRow: @escaping (RecentRow) -> Void = { _ in },
        onCallBack: @escaping (RecentRow) -> Void = { _ in },
        onCopy: @escaping (RecentRow) -> Void = { _ in },
        onInfo: @escaping (RecentRow) -> Void = { _ in },
        onMessage: @escaping (RecentRow) -> Void = { _ in },
        onFavourite: @escaping (RecentRow) -> Void = { _ in },
        onDelete: @escaping (RecentRow) -> Void = { _ in },
        onTranscript: @escaping (String) -> Void = { _ in },
        onQuery: @escaping (String) -> Void = { _ in },
        onSettings: @escaping () -> Void = {},
        onRefresh: @escaping @Sendable () async -> Void = {},
        onAssistantCall: @escaping () -> Void = {},
        onMoreConversations: @escaping () -> Void = {},
        onRetryConversations: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onFilter = onFilter
        self.onRow = onRow
        self.onCallBack = onCallBack
        self.onCopy = onCopy
        self.onInfo = onInfo
        self.onMessage = onMessage
        self.onFavourite = onFavourite
        self.onDelete = onDelete
        self.onTranscript = onTranscript
        self.onQuery = onQuery
        self.onSettings = onSettings
        self.onRefresh = onRefresh
        self.onAssistantCall = onAssistantCall
        self.onMoreConversations = onMoreConversations
        self.onRetryConversations = onRetryConversations
    }

    public var body: some View {
        List {
            LineBannerSection(status: state.line, onTap: onSettings)
            if let assistantCall = state.assistantCall {
                Section {
                    AssistantCallBar(text: assistantCall, suspectedSpam: state.assistantCallSpam, action: onAssistantCall)
                }
                .listRowBackground(LinkColor.quietContainer)
            }
            Section {
                Picker("Show", selection: Binding(get: { state.missedOnly }, set: onFilter)) {
                    Text("All").tag(false)
                    Text(state.unseenMissed > 0 ? "Missed · \(state.unseenMissed)" : "Missed").tag(true)
                }
                .pickerStyle(.segmented)
                .labelsHidden()
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
            }
            .listSectionSpacing(8)
            // The line banner says it already when the whole server is out of reach.
            if state.offline && state.line != .offline {
                Section {
                    Banner(symbol: "icloud.slash", text: "Can't reach the Link server. Showing recents saved on this phone.")
                        .foregroundStyle(LinkColor.onSurface)
                }
                .listRowBackground(LinkColor.surfaceContainerHigh)
            }
            if state.loading {
                Section {
                    ForEach(0..<6, id: \.self) { PlaceholderRow(index: $0) }
                }
                .listRowBackground(LinkColor.groupedRow)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Loading recents")
            } else if state.sections.isEmpty && state.conversations?.showsSomething != true {
                Group {
                    if state.query.allSatisfy(\.isWhitespace) {
                        ContentUnavailableView(state.missedOnly ? "No missed calls" : "No calls yet", systemImage: "clock")
                    } else {
                        ContentUnavailableView.search(text: state.query)
                    }
                }
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .listRowBackground(Color.clear)
            } else {
                ForEach(state.sections) { section in
                    Section {
                        ForEach(section.rows) { row in
                            RecentRowView(
                                row: row,
                                expanded: row.callId == state.expandedId,
                                favourite: state.favourite(row),
                                favouritesEditable: state.favouritesEditable,
                                split: split,
                                onRow: { onRow(row) },
                                onCallBack: { onCallBack(row) },
                                onCopy: { onCopy(row) },
                                onInfo: { onInfo(row) },
                                onMessage: { onMessage(row) },
                                onFavourite: { onFavourite(row) },
                                onShowDetails: { detailRow = row },
                                onTranscript: onTranscript
                            )
                            .listRowBackground(row.callId == state.selectedId ? LinkColor.primaryContainer : LinkColor.groupedRow)
                            // As in the Phone app: no question, and a full swipe deletes too.
                            .swipeActions(edge: .trailing) {
                                Button("Delete", systemImage: "trash", role: .destructive) { onDelete(row) }
                            }
                        }
                    } header: {
                        Text(section.label)
                    }
                }
            }
            if !state.loading, let c = state.conversations, c.showsSomething || !state.sections.isEmpty {
                conversationsSection(c)
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .refreshable { [onRefresh] in await onRefresh() }
        // Unfolded, search sits under the title: the pane's tab bar is at the bottom.
        .searchable(
            text: Binding(get: { state.query }, set: onQuery),
            placement: split ? .navigationBarDrawer(displayMode: .always) : .automatic,
            prompt: "Name or number"
        )
        .searchToolbarBehavior(split ? .automatic : .minimize)
        .navigationTitle("Recents")
        // Unfolded: the large title beside the toolbar's buttons, so the list keeps its room.
        .toolbarTitleDisplayMode(split ? .inlineLarge : .large)
        .toolbar {
            if state.offline {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Refresh", systemImage: "arrow.clockwise") { Task { [onRefresh] in await onRefresh() } }
                }
            }
        }
        .tint(LinkColor.primary)
        .sheet(item: $detailRow) { row in
            DialogSheet(title: row.titleWithCount) {
                // As the folded row opens: each call of a folded row, else the one call's details.
                if row.count > 1 {
                    ForEach(row.calls) { call in
                        Text(call.line)
                    }
                } else {
                    Text(row.subtitle)
                    Text(RecentRowView.capitalizedFirst(row.detail))
                }
            } actions: {
                ForEach(row.calls.filter(\.hasDetail)) { call in
                    Button(RecentRowView.transcriptLabel(call, folded: row.count > 1)) {
                        detailRow = nil
                        onTranscript(call.callId)
                    }
                    .buttonStyle(WideButtonStyle(prominent: false))
                }
                if let number = row.callBack {
                    if SMSRules.callable(peer: number) {
                        Button("Call back") {
                            detailRow = nil
                            onCallBack(row)
                        }
                        .buttonStyle(WideButtonStyle())
                    }
                    Button("Copy number") {
                        onCopy(row)
                        detailRow = nil
                    }
                    .buttonStyle(WideButtonStyle(prominent: false))
                }
                Button("Close") { detailRow = nil }
                    .buttonStyle(WideButtonStyle(prominent: false))
            }
        }
    }
}

extension RecentsScreen {
    /// Conversations: the calls found on Link, each opening its detail; a spinner while the
    /// first page comes, Show more while there are more, and Try again after a failure.
    private func conversationsSection(_ c: ConversationResultsUiState) -> some View {
        Section {
            if c.tooLong {
                Text(ConversationSearchRules.tooLong)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            } else if c.searching {
                HStack(spacing: 10) {
                    ProgressView().controlSize(.small)
                    Text(ConversationSearchRules.searching)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
                .accessibilityElement(children: .combine)
            } else if c.rows.isEmpty && c.answered && !c.canLoadMore && c.error == nil {
                Text(ConversationSearchRules.none(c.query))
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
            ForEach(c.rows) { row in
                Button { onTranscript(row.callId) } label: {
                    ConversationResultRow(row: row)
                }
                .buttonStyle(.plain)
                .accessibilityHint("Opens the call's transcript")
            }
            if let error = c.error {
                VStack(alignment: .leading, spacing: 8) {
                    Text(error)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.error)
                    Button(ConversationSearchRules.tryAgain, systemImage: "arrow.clockwise", action: onRetryConversations)
                        .font(.subheadline.weight(.medium))
                }
            } else if c.loadingMore {
                ProgressView()
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel("Loading more conversations")
            } else if c.canLoadMore {
                Button(ConversationSearchRules.showMore, action: onMoreConversations)
                    .font(.subheadline.weight(.medium))
            }
        } header: {
            Text(ConversationSearchRules.section)
        } footer: {
            Text(ConversationSearchRules.footer)
        }
        .listRowBackground(LinkColor.groupedRow)
    }
}

/// A call found by Conversations: who and when, opening its transcript.
struct ConversationResultRow: View {
    var row: RecentRow

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: row.urgent ? "exclamationmark.bubble" : "text.bubble")
                .foregroundStyle(LinkColor.primary)
                .frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(row.title)
                    .font(.body)
                    .foregroundStyle(row.missed ? LinkColor.error : LinkColor.onSurface)
                    .lineLimit(1)
                Text(RecentRowView.capitalizedFirst(row.detail))
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .lineLimit(1)
            }
            Spacer(minLength: 8)
            Image(systemName: "chevron.right")
                .font(.footnote.weight(.semibold))
                .foregroundStyle(LinkColor.outline)
                .accessibilityHidden(true)
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

struct RecentRowView: View {
    var row: RecentRow
    var expanded: Bool
    var favourite = false
    var favouritesEditable = true
    var split = false
    var onRow: () -> Void
    var onCallBack: () -> Void
    var onCopy: () -> Void
    var onInfo: () -> Void = {}
    var onMessage: () -> Void = {}
    var onFavourite: () -> Void = {}
    var onShowDetails: () -> Void = {}
    /// A call's detail (the assistant's message, the transcript), by its call id.
    var onTranscript: (String) -> Void = { _ in }

    /// The calls the opened row offers a detail for: a transcript in any state (failed says
    /// why there's none), or the assistant answered.
    private var transcriptCalls: [RecentCall] { row.calls.filter(\.hasDetail) }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onRow) {
                    HStack(spacing: 12) {
                        PersonAvatar(name: row.contactName, size: 36, dot: row.unseen ? LinkColor.error : nil)
                        VStack(alignment: .leading, spacing: 2) {
                            // The label beside the name or number, or under it when both don't fit.
                            SpamBeside(spam: row.suspectedSpam) {
                                Text(row.titleWithCount)
                                    .font(.body)
                                    .foregroundStyle(row.missed ? LinkColor.error : LinkColor.onSurface)
                                    .lineLimit(1)
                            }
                            // "Missed · assistant couldn't answer" is never cut off: when one line
                            // is too narrow, it wraps. Other rows are as they were.
                            if row.wrapsSummary {
                                ViewThatFits(in: .horizontal) {
                                    summaryLine(wraps: false)
                                    summaryLine(wraps: true)
                                }
                            } else {
                                summaryLine(wraps: false)
                            }
                        }
                        Spacer(minLength: 0)
                        Text(row.time)
                            .font(.subheadline)
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityElement(children: .combine)
                .accessibilityLabel(accessibilityText)
                .accessibilityHint(split ? "Puts the number on the keypad" : (expanded ? "Hides the details" : "Shows the details"))
                if row.callBack != nil {
                    Button(action: onInfo) {
                        Image(systemName: "info.circle")
                            .font(.title3)
                            .foregroundStyle(LinkColor.primary)
                            .frame(width: 32, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.borderless)
                    .accessibilityLabel("About \(row.title)")
                }
            }
            if expanded {
                VStack(alignment: .leading, spacing: 10) {
                    VStack(alignment: .leading, spacing: 4) {
                        if row.count > 1 {
                            ForEach(row.calls) { call in
                                HStack(spacing: 8) {
                                    SpamBeside(spam: call.suspectedSpam) {
                                        Text(call.line)
                                    }
                                    if call.hasDetail {
                                        Spacer(minLength: 0)
                                        Button(Self.transcriptLabel(call, folded: false), systemImage: Self.detailSymbol(call)) { onTranscript(call.callId) }
                                            .buttonStyle(.borderless)
                                            .font(.subheadline.weight(.medium))
                                            .foregroundStyle(LinkColor.primary)
                                    }
                                }
                            }
                        } else {
                            Text(Self.capitalizedFirst(row.detail))
                        }
                    }
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    if let number = row.callBack {
                        HStack(spacing: 8) {
                            Button("Call back", systemImage: "phone.fill", action: onCallBack)
                                .buttonStyle(.bordered)
                            if SMSRules.replyBlock(peer: number) == nil {
                                Button("Message", systemImage: "message", action: onMessage)
                                    .buttonStyle(.bordered)
                            }
                        }
                        .buttonBorderShape(.capsule)
                        .font(.subheadline.weight(.medium))
                    }
                    // A call's transcript: on its own line, so the buttons above keep their width.
                    if row.count == 1, let single = transcriptCalls.first {
                        Button(Self.transcriptLabel(single, folded: false), systemImage: Self.detailSymbol(single)) { onTranscript(single.callId) }
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                            .font(.subheadline.weight(.medium))
                            .lineLimit(1)
                    }
                }
                .padding(.leading, 48)
                .padding(.top, 8)
                .padding(.bottom, 4)
            }
        }
        .padding(.vertical, 2)
        // The separator starts under the title (avatar 36 + spacing 12), also when the details are open.
        .alignmentGuide(.listRowSeparatorLeading) { _ in 48 }
        .contextMenu {
            if let number = row.callBack {
                if SMSRules.callable(peer: number) {
                    Button("Call back", systemImage: "phone", action: onCallBack)
                }
                if SMSRules.replyBlock(peer: number) == nil {
                    Button("Send message", systemImage: "message", action: onMessage)
                }
                if FavouritesRules.canStar(number) {
                    Button(favourite ? "Remove from favourites" : "Add to favourites", systemImage: favourite ? "star.slash" : "star", action: onFavourite)
                        .disabled(!favouritesEditable)
                }
                Button("Copy number", systemImage: "doc.on.doc", action: onCopy)
            }
            if split {
                Button("Details", systemImage: "info.circle", action: onShowDetails)
            }
            // Unfolded a tap puts the number on the keypad: the transcript is here (and in Details).
            if split, row.count == 1, let call = transcriptCalls.first {
                Button(Self.transcriptLabel(call, folded: false), systemImage: Self.detailSymbol(call)) { onTranscript(call.callId) }
            }
        }
    }

    /// Under the name: the call's symbol, its summary and marks, on one line (cut off when
    /// too long) or, `wraps` (`RecentRow.wrapsSummary` only), on as many as the summary needs.
    private func summaryLine(wraps: Bool) -> some View {
        HStack(alignment: wraps ? .firstTextBaseline : .center, spacing: 4) {
            Image(systemName: CallSymbol.small(row.icon))
                .font(.caption2.weight(.semibold))
                .foregroundStyle(row.missed ? LinkColor.error : LinkColor.onSurfaceVariant)
            Text(row.summary)
                .font(.subheadline)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .lineLimit(wraps ? nil : 1)
                .fixedSize(horizontal: false, vertical: wraps)
            if let mark = row.transcript {
                TranscriptMarkView(mark: mark)
            }
            if row.urgent {
                UrgentMark()
            }
        }
    }

    private var accessibilityText: String {
        [
            row.titleWithCount, row.suspectedSpam ? SpamRules.label : nil, row.summary, row.time, row.transcript.map(TranscriptRules.markText),
            row.urgent ? ReceptionistRules.urgentMark : nil, row.unseen ? "Not seen yet" : nil,
        ]
            .compactMap { $0 }.joined(separator: ", ")
    }

    /// The button to a call's detail: "Read message" when the assistant took one, "Transcript",
    /// "Transcribing…" while it's on its way, "Assistant" for another call it answered; a folded
    /// row's sheet says which call ("Transcript · 21:04").
    static func transcriptLabel(_ call: RecentCall, folded: Bool) -> String {
        let word = call.detailButton ?? TranscriptRules.open
        guard folded, let time = call.line.split(separator: " · ").first else { return word }
        return "\(word) · \(time)"
    }

    /// The detail button's symbol: the assistant's for a call it answered.
    static func detailSymbol(_ call: RecentCall) -> String {
        call.assistant != nil ? CallSymbol.assistant : "text.alignleft"
    }

    static func capitalizedFirst(_ text: String) -> String {
        guard let first = text.first else { return text }
        return first.uppercased() + text.dropFirst()
    }
}

/// The symbols for a call's direction and outcome.
enum CallSymbol {
    /// The assistant (contract 4.16): its calls, its Settings and its message.
    static let assistant = "person.wave.2"

    /// A call on a person page.
    static func row(_ icon: RowIcon) -> String {
        switch icon {
        case .incoming: "phone.arrow.down.left"
        case .outgoing: "phone.arrow.up.right"
        case .missed: "phone.arrow.down.left"
        case .outgoingMissed: "phone.down"
        case .declined: "nosign"
        case .assistant: assistant
        }
    }

    /// Next to a Recents row's time.
    static func small(_ icon: RowIcon) -> String {
        switch icon {
        case .incoming, .missed: "arrow.down.left"
        case .outgoing, .outgoingMissed: "arrow.up.right"
        case .declined: "nosign"
        case .assistant: assistant
        }
    }
}

/// The assistant has a call now: a quiet line, its symbol pulsing while it talks.
struct AssistantCallBar: View {
    var text: String
    /// The call is suspected spam (contract 4.19): the label under the caller.
    var suspectedSpam = false
    /// Opens the call's view: what is said, and Pick up.
    var action: () -> Void = {}

    var body: some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Image(systemName: CallSymbol.assistant)
                    .font(.body.weight(.semibold))
                    .symbolEffect(.pulse, options: .repeating)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 4) {
                    // Three lines with large text, so the number at its end stays whole.
                    Text(text)
                        .font(.subheadline.weight(.medium))
                        .lineLimit(3)
                    if suspectedSpam {
                        SpamMark()
                    }
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right")
                    .font(.footnote.weight(.semibold))
                    .accessibilityHidden(true)
            }
            .foregroundStyle(LinkColor.onQuietContainer)
            .padding(.vertical, 2)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityHint("Shows what is said, and Pick up")
        .probe("assistant call")
    }
}

/// The red "Urgent" after a row's subtitle: the assistant took an urgent message.
struct UrgentMark: View {
    var body: some View {
        Text(ReceptionistRules.urgentMark)
            .font(.caption.weight(.semibold))
            .foregroundStyle(LinkColor.error)
            .lineLimit(1)
            .fixedSize()
    }
}

private struct PlaceholderRow: View {
    var index: Int

    var body: some View {
        HStack(spacing: 14) {
            Circle().fill(LinkColor.surfaceContainerHighest).frame(width: 40, height: 40)
            VStack(alignment: .leading, spacing: 8) {
                Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: index % 2 == 0 ? 140 : 118, height: 14)
                Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: index % 3 == 0 ? 180 : 150, height: 12)
            }
        }
        .padding(.vertical, 6)
    }
}
