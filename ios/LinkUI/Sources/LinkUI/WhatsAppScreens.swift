import LinkKit
import PhotosUI
import SwiftUI

// Design B's WhatsApp (docs/ios-app.md 8w): Messages split into a teal WhatsApp lane and the
// blue Texts lane, each with its own count, a WhatsApp chat, New message by WhatsApp and
// Settings › WhatsApp. Every value comes from the model: no made-up statuses, times, people
// or QR codes. Texts, names and the QR code are drawn, never logged.

/// The lane Messages shows.
public enum MessagesLane: String, Sendable, Equatable {
    case whatsapp, texts
}

/// Messages' WhatsApp side; nil when the server has no WhatsApp (Messages looks as before).
public struct WhatsAppLaneUiState: Sendable, Equatable {
    public var lane: MessagesLane
    public var rows: [WhatsAppChatRow]
    public var connection: WhatsAppConnection
    /// The two counts, each its own: WhatsApp's from Link, texts' from this phone.
    public var unread: Int
    public var textsUnread: Int
    public var loading: Bool
    /// Unfolded: the chat open on the right.
    public var selectedChat: String?
    /// Search's WhatsApp hits (the texts' are Messages' own rows).
    public var searchRows: [WhatsAppChatRow]
    public var searching: Bool
    public var moreChats: Bool
    /// WhatsApp can't be used here: the lane's card instead of its header (with Link WhatsApp
    /// only where Link links from that state). Kept chats still show while Link's WhatsApp
    /// is unavailable.
    public var unusable: WhatsAppUnusable?
    /// Resume (paused) is on its way: its check or the change.
    public var resuming: Bool
    /// Why the last Resume here didn't resume.
    public var resumeNote: String?

    public init(
        lane: MessagesLane = .whatsapp, rows: [WhatsAppChatRow] = [], connection: WhatsAppConnection = .connected(syncing: false), unread: Int = 0,
        textsUnread: Int = 0, loading: Bool = false, selectedChat: String? = nil, searchRows: [WhatsAppChatRow] = [], searching: Bool = false,
        moreChats: Bool = false, unusable: WhatsAppUnusable? = nil, resuming: Bool = false, resumeNote: String? = nil
    ) {
        self.unusable = unusable
        self.resuming = resuming
        self.resumeNote = resumeNote
        self.lane = lane
        self.rows = rows
        self.connection = connection
        self.unread = unread
        self.textsUnread = textsUnread
        self.loading = loading
        self.selectedChat = selectedChat
        self.searchRows = searchRows
        self.searching = searching
        self.moreChats = moreChats
    }
}

// MARK: - Lanes

/// WhatsApp | Texts at the top of Messages: the picked one on a white pill, each with its count.
struct LaneSegment: View {
    var lane: MessagesLane
    var unread: Int
    var textsUnread: Int
    /// WhatsApp can't send now: an orange dot after its name.
    var waOff: Bool
    var onPick: (MessagesLane) -> Void

    var body: some View {
        HStack(spacing: 4) {
            item(.whatsapp, title: WhatsAppText.lane, symbol: "bubble.left.fill", count: unread, tint: LinkColor.wa)
            item(.texts, title: WhatsAppText.textsLane, symbol: "message.fill", count: textsUnread, tint: LinkColor.primary)
        }
        .padding(3)
        .background(Capsule().fill(LinkColor.laneTrack))
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Lanes")
    }

    private func item(_ value: MessagesLane, title: String, symbol: String, count: Int, tint: Color) -> some View {
        let on = lane == value
        return Button { onPick(value) } label: {
            HStack(spacing: 6) {
                Image(systemName: on ? symbol : symbol.replacingOccurrences(of: ".fill", with: ""))
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(tint)
                Text(title)
                    .font(.subheadline.weight(on ? .semibold : .medium))
                    .foregroundStyle(LinkColor.onSurface)
                    .lineLimit(1)
                if value == .whatsapp && waOff {
                    Circle().fill(LinkColor.warn).frame(width: 7, height: 7).accessibilityHidden(true)
                }
                if count > 0 {
                    Text(count > 99 ? "99+" : "\(count)")
                        .font(.caption.weight(.bold))
                        .monospacedDigit()
                        .foregroundStyle(LinkColor.onPrimary)
                        .padding(.horizontal, 6)
                        .frame(minWidth: 20, minHeight: 20)
                        .background(LinkColor.primary, in: Capsule())
                }
            }
            .frame(maxWidth: .infinity, minHeight: 36)
            .background {
                if on {
                    Capsule().fill(LinkColor.lanePill).shadow(color: .black.opacity(0.12), radius: 3, y: 1)
                }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
        .accessibilityValue(count > 0 ? "\(count) unread" : "")
        .accessibilityAddTraits(on ? [.isSelected, .isButton] : .isButton)
    }
}

/// The line over a lane's rows: how it reaches its phone, and one action.
struct LaneHeader: View {
    var symbol: String
    var tint: Color
    var text: String
    var warn = false
    var action: String?
    /// The action is on its way (Resume's check or change): a spinner in its place.
    var busy = false
    /// Why the action didn't work, under the line.
    var note: String?
    var onAction: () -> Void = {}

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: symbol)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(warn ? LinkColor.warn : tint)
                    .accessibilityHidden(true)
                Text(text)
                    .font(.footnote)
                    .foregroundStyle(warn ? LinkColor.onWarnContainer : LinkColor.onSurfaceVariant)
                    .lineLimit(2)
                Spacer(minLength: 8)
                if busy {
                    ProgressView().controlSize(.small).accessibilityLabel("\(action ?? "") on its way")
                } else if let action {
                    Button(action, action: onAction)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.primary)
                        .buttonStyle(.plain)
                }
            }
            if let note {
                // Lined up with the line above: the same symbol size and gap.
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Image(systemName: "exclamationmark.circle.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(LinkColor.warn)
                        .accessibilityHidden(true)
                    Text(note)
                        .font(.footnote)
                        .foregroundStyle(LinkColor.onWarnContainer)
                }
            }
        }
        .accessibilityElement(children: .combine)
    }
}

/// Two ticks: delivered, or read (teal).
struct WhatsAppTicksView: View {
    var ticks: WhatsAppTicks

    var body: some View {
        Group {
            switch ticks {
            case .sent:
                Image(systemName: "checkmark")
            case .delivered, .read:
                ZStack(alignment: .leading) {
                    Image(systemName: "checkmark")
                    Image(systemName: "checkmark").offset(x: 5)
                }
                .padding(.trailing, 5)
            }
        }
        .font(.caption2.weight(.bold))
        .foregroundStyle(ticks == .read ? LinkColor.waText : LinkColor.onSurfaceVariant)
        .accessibilityLabel(ticks == .read ? "Read" : ticks == .delivered ? "Delivered" : "Sent")
    }
}

enum WhatsAppIcons {
    static func media(_ kind: WhatsAppMessageKind) -> String {
        switch kind {
        case .voice, .audio: "mic.fill"
        case .photo: "photo"
        case .video: "video.fill"
        case .document: "doc.fill"
        case .sticker: "face.smiling"
        case .location: "mappin.and.ellipse"
        case .contact: "person.crop.circle"
        case .poll: "chart.bar.fill"
        case .text, .other: "questionmark.square"
        }
    }
}

/// A chat's face: the contact's, the WhatsApp name's initials, a group's, or a number's.
struct WhatsAppAvatar: View {
    var title: String
    var group: Bool
    var person: String?
    var size: CGFloat = 44
    var dot: Color?

    var body: some View {
        if group {
            Circle()
                .fill(LinearGradient(colors: [Color(rgb: 0x86E6E1), Color(rgb: 0x1C9DB5)], startPoint: .top, endPoint: .bottom))
                .frame(width: size, height: size)
                .overlay {
                    Image(systemName: "person.2.fill")
                        .font(.system(size: size * 0.38, weight: .semibold))
                        .foregroundStyle(.white)
                }
                .overlay(alignment: .topTrailing) { dotView }
                .accessibilityHidden(true)
        } else if let person {
            PersonAvatar(look: .person(person), size: size, dot: dot)
        } else if title.first.map({ $0 == "+" || $0.isNumber }) == true {
            PersonAvatar(look: .number, size: size, dot: dot)
        } else {
            PersonAvatar(look: .person(title), size: size, dot: dot)
        }
    }

    @ViewBuilder private var dotView: some View {
        if let dot {
            Circle().fill(dot).frame(width: 10, height: 10).overlay(Circle().stroke(LinkColor.surfaceContainerLowest, lineWidth: 2))
        }
    }
}

/// One WhatsApp chat in Messages.
struct WhatsAppRowView: View {
    var row: WhatsAppChatRow
    var onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            HStack(spacing: 14) {
                WhatsAppAvatar(title: row.title, group: row.group, person: row.person)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Text(row.title)
                            .font(row.unread > 0 ? .body.weight(.semibold) : .body)
                            .foregroundStyle(LinkColor.onSurface)
                            .lineLimit(1)
                        Spacer(minLength: 0)
                        if row.muted {
                            Image(systemName: "speaker.slash.fill")
                                .font(.caption)
                                .foregroundStyle(LinkColor.outline)
                                .accessibilityLabel("Muted")
                        }
                        Text(row.time)
                            .font(.subheadline)
                            .foregroundStyle(row.unread > 0 && !row.muted ? LinkColor.primary : LinkColor.onSurfaceVariant)
                    }
                    HStack(alignment: .firstTextBaseline, spacing: 4) {
                        if let ticks = row.ticks { WhatsAppTicksView(ticks: ticks) }
                        if let kind = row.mediaKind, !row.typing {
                            Image(systemName: WhatsAppIcons.media(kind))
                                .font(.caption)
                                .foregroundStyle(LinkColor.onSurfaceVariant)
                                .accessibilityHidden(true)
                        }
                        Text(row.preview)
                            .font(row.unread > 0 ? .subheadline.weight(.medium) : .subheadline)
                            .foregroundStyle(previewColour)
                            .lineLimit(1)
                        Spacer(minLength: 0)
                        if row.unread > 0 {
                            Text("\(row.unread)")
                                .font(.caption.weight(.bold))
                                .monospacedDigit()
                                .foregroundStyle(LinkColor.onPrimary)
                                .padding(.horizontal, 6)
                                .frame(minWidth: 20, minHeight: 20)
                                .background(row.muted ? LinkColor.outline : LinkColor.primary, in: Capsule())
                        }
                    }
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .padding(.vertical, 2)
        .alignmentGuide(.listRowSeparatorLeading) { _ in 58 }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(accessibilityText)
        .accessibilityAddTraits(.isButton)
    }

    private var previewColour: Color {
        if row.typing { return LinkColor.waText }
        if row.warn { return LinkColor.onWarnContainer }
        return row.unread > 0 ? LinkColor.onSurface : LinkColor.onSurfaceVariant
    }

    private var accessibilityText: String {
        var parts = [row.title, "WhatsApp" + (row.group ? " group" : "")]
        if row.unread > 0 { parts.append(row.unread == 1 ? "1 unread" : "\(row.unread) unread") }
        if row.muted { parts.append("muted") }
        parts.append(row.preview)
        parts.append(row.time)
        return parts.joined(separator: ", ")
    }
}

/// In a chat's header: WhatsApp | Texts with the same person, a dot on the other when it has
/// something unread.
struct LaneSwitch: View {
    var lane: MessagesLane
    var otherUnread: Bool
    var name: String
    var onPick: (MessagesLane) -> Void

    var body: some View {
        HStack(spacing: 2) {
            item(.whatsapp, WhatsAppText.lane, "bubble.left.fill", LinkColor.laneMiniWhatsApp)
            item(.texts, WhatsAppText.textsLane, "message.fill", LinkColor.laneMiniTexts)
        }
        .padding(2)
        .background(Capsule().fill(LinkColor.laneTrack))
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Lane with \(name)")
    }

    /// As design B's chat header: the picked lane's symbol and name in its colour (white on
    /// the darker pill in dark mode), the other's grey.
    private func item(_ value: MessagesLane, _ title: String, _ symbol: String, _ tint: Color) -> some View {
        let on = lane == value
        return Button { if !on { onPick(value) } } label: {
            HStack(spacing: 4) {
                Image(systemName: on ? symbol : symbol.replacingOccurrences(of: ".fill", with: ""))
                Text(title)
                if !on && otherUnread {
                    Circle().fill(LinkColor.primary).frame(width: 6, height: 6).accessibilityLabel("unread")
                }
            }
            .foregroundStyle(on ? tint : LinkColor.laneMiniOff)
            .font(.caption.weight(.semibold))
            .padding(.horizontal, 10)
            .frame(minHeight: 28)
            .background {
                if on { Capsule().fill(LinkColor.laneMiniPill).shadow(color: .black.opacity(0.1), radius: 2, y: 1) }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
        .accessibilityAddTraits(on ? [.isSelected, .isButton] : .isButton)
    }
}

/// A teal or blue tag where a chat has no other lane: "WhatsApp group · 3", "Texts".
struct LaneTag: View {
    var text: String
    var whatsapp: Bool

    var body: some View {
        Label(text, systemImage: whatsapp ? "bubble.left.fill" : "message")
            .font(.caption.weight(.semibold))
            .foregroundStyle(whatsapp ? LinkColor.waText : LinkColor.primary)
            .padding(.horizontal, 10)
            .frame(minHeight: 26)
            .background(Capsule().fill(whatsapp ? LinkColor.waContainer : LinkColor.primaryContainer))
    }
}

/// The card at the top of a chat: which lane this is, and how it travels.
struct LaneIntro: View {
    var whatsapp: Bool
    var text: String

    var body: some View {
        VStack(spacing: 4) {
            Image(systemName: whatsapp ? "bubble.left.fill" : "message.fill")
                .font(.title3)
                .foregroundStyle(whatsapp ? LinkColor.wa : LinkColor.primary)
                .accessibilityHidden(true)
            Text(whatsapp ? WhatsAppText.lane : WhatsAppText.textsLane)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(LinkColor.onSurface)
            Text(text)
                .font(.caption)
                .multilineTextAlignment(.center)
                .foregroundStyle(LinkColor.onSurfaceVariant)
        }
        .frame(maxWidth: 300)
        .padding(.vertical, 10)
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .combine)
    }
}

// MARK: - A WhatsApp chat

public struct WhatsAppChatUiState: Sendable, Equatable {
    public var chatId: String
    public var title: String
    public var firstName: String
    public var group: Bool
    public var members: Int?
    /// The contact's name, for the face.
    public var person: String?
    public var items: [WhatsAppThreadItem]
    /// "typing…", "Noor is typing…"; nil when no one types.
    public var typing: String?
    public var draft: String
    public var connection: WhatsAppConnection
    /// Link may send to this chat (`can_send`).
    public var canSendHere: Bool
    /// Link's reply suggestions for the newest message (zero to three): they only fill the draft.
    public var quickReplies: [String]
    /// Photos can be picked and sent here now.
    public var canSendPhotos: Bool
    /// The direct chat's number as Texts has it: the lane switch, Text … instead and Call.
    public var smsPeer: String?
    /// Texts with this person has unread messages: a dot on the switch.
    public var textsUnread: Bool
    /// "06 1234 5678" on the call confirmation; nil: no call button.
    public var callNumber: String?
    public var loading: Bool
    /// The last read failed: what was loaded stays.
    public var error: String?
    /// Why the last tap on Send didn't send.
    public var problem: String?
    /// Link WhatsApp may be offered (Link reports a state it links from).
    public var canLink: Bool
    /// Resume is on its way: its check or the change.
    public var resuming: Bool
    /// Why the last Resume here didn't resume.
    public var resumeNote: String?

    public init(
        chatId: String, title: String, firstName: String, group: Bool = false, members: Int? = nil, person: String? = nil,
        items: [WhatsAppThreadItem] = [], typing: String? = nil, draft: String = "", connection: WhatsAppConnection = .connected(syncing: false),
        canSendHere: Bool = true, quickReplies: [String] = [], smsPeer: String? = nil, textsUnread: Bool = false, callNumber: String? = nil,
        loading: Bool = false, error: String? = nil, problem: String? = nil, canLink: Bool = false, resuming: Bool = false,
        resumeNote: String? = nil, canSendPhotos: Bool = false
    ) {
        self.canSendPhotos = canSendPhotos
        self.canLink = canLink
        self.resuming = resuming
        self.resumeNote = resumeNote
        self.chatId = chatId
        self.title = title
        self.firstName = firstName
        self.group = group
        self.members = members
        self.person = person
        self.items = items
        self.typing = typing
        self.draft = draft
        self.connection = connection
        self.canSendHere = canSendHere
        self.quickReplies = quickReplies
        self.smsPeer = smsPeer
        self.textsUnread = textsUnread
        self.callNumber = callNumber
        self.loading = loading
        self.error = error
        self.problem = problem
    }

    var check: WhatsAppRules.TextCheck { WhatsAppRules.checkText(draft) }
    var canSend: Bool { connection.canSend && canSendHere && check.text != nil }
    /// A typed text Link can't send, said under the field (an empty one isn't a problem yet).
    var textProblem: String? {
        guard !draft.isEmpty, let p = check.problem, p != .empty else { return nil }
        return WhatsAppText.textProblem(p)
    }

    var hasMessages: Bool { items.contains { if case .bubble = $0 { true } else { false } } }

    /// The bubble holding a photo, as it is now (nil once it went).
    func photoBubble(_ id: String) -> WhatsAppBubble? {
        for item in items {
            if case .bubble(let b) = item, b.photo?.id == id { return b }
        }
        return nil
    }
}

/// The photos picked to send, before the sheet shows them.
struct PickedPhotos: Identifiable, Equatable {
    var id = UUID()
    var drafts: [WhatsAppPhotoDraft]
}

/// The photo open full screen.
struct ViewedPhoto: Identifiable, Equatable {
    var id: String
}

/// One WhatsApp chat: the person (and the lane switch when they're in Texts too), the bubbles
/// in teal and grey with their delivery line, the composer that only sends while WhatsApp is
/// connected, and the route under it. Calls go through the Gateway, after a confirmation.
public struct WhatsAppChatScreen: View {
    var state: WhatsAppChatUiState
    var onDraft: (String) -> Void
    var onSend: () -> Void
    var onAction: (WhatsAppBubbleAction, String) -> Void
    var onLane: () -> Void
    var onTextInstead: () -> Void
    var onResume: () -> Void
    var onSettings: () -> Void
    var onCall: () -> Void
    var onOlder: () -> Void
    var onLoadPhoto: (String) -> Void
    var onSendPhotos: ([WhatsAppPhotoDraft]) -> Void

    @Environment(\.foldSplit) private var split
    @State private var confirmingCall = false
    @State private var viewing: ViewedPhoto?
    @State private var picked: PickedPhotos?
    @State private var libraryItems: [PhotosPickerItem] = []
    @State private var showLibrary = false
    @State private var showCamera = false
    @State private var preparing = false
    @State private var pickNote: String?

    public init(
        state: WhatsAppChatUiState,
        onDraft: @escaping (String) -> Void = { _ in },
        onSend: @escaping () -> Void = {},
        onAction: @escaping (WhatsAppBubbleAction, String) -> Void = { _, _ in },
        onLane: @escaping () -> Void = {},
        onTextInstead: @escaping () -> Void = {},
        onResume: @escaping () -> Void = {},
        onSettings: @escaping () -> Void = {},
        onCall: @escaping () -> Void = {},
        onOlder: @escaping () -> Void = {},
        onLoadPhoto: @escaping (String) -> Void = { _ in },
        onSendPhotos: @escaping ([WhatsAppPhotoDraft]) -> Void = { _ in },
        confirmingCall: Bool = false,
        viewing: String? = nil,
        picked: [WhatsAppPhotoDraft]? = nil
    ) {
        self.state = state
        _confirmingCall = State(initialValue: confirmingCall)
        _viewing = State(initialValue: viewing.map { ViewedPhoto(id: $0) })
        _picked = State(initialValue: picked.map { PickedPhotos(drafts: $0) })
        self.onLoadPhoto = onLoadPhoto
        self.onSendPhotos = onSendPhotos
        self.onDraft = onDraft
        self.onSend = onSend
        self.onAction = onAction
        self.onLane = onLane
        self.onTextInstead = onTextInstead
        self.onResume = onResume
        self.onSettings = onSettings
        self.onCall = onCall
        self.onOlder = onOlder
    }

    public var body: some View {
        ScrollView {
            LazyVStack(spacing: 4) {
                ForEach(state.items) { item in
                    row(item)
                }
                if let error = state.error, !state.loading {
                    // The chat is gone from Link, or its messages couldn't be read.
                    Label(error, systemImage: "exclamationmark.circle")
                        .font(.footnote)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .padding(.vertical, 20)
                } else if !state.hasMessages && !state.loading {
                    Text(state.group ? "No WhatsApp messages in this group yet." : WhatsAppText.noMessages(state.firstName))
                        .font(.footnote)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .padding(.vertical, 20)
                }
                if state.loading && !state.hasMessages {
                    ProgressView().padding(.vertical, 20)
                }
                if let typing = state.typing {
                    TypingBubble(label: typing)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
        }
        .defaultScrollAnchor(.bottom)
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .top, spacing: 0) { header }
        .safeAreaInset(edge: .bottom, spacing: 0) { bottom }
        .background(LinkColor.surfaceContainerLowest)
        .navigationTitle("")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if !split, state.callNumber != nil {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Call \(state.title)", systemImage: "phone.fill") { confirmingCall = true }
                }
            }
        }
        .toolbar(split ? .automatic : .hidden, for: .tabBar)
        .confirmationDialog("Call \(state.title)?", isPresented: $confirmingCall, titleVisibility: .visible) {
            Button("Call \(state.callNumber ?? "")", action: onCall)
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("From your mobile number, through the Gateway. WhatsApp calls stay on your primary phone.")
        }
        .photosPicker(
            isPresented: $showLibrary, selection: $libraryItems, maxSelectionCount: WhatsAppPhotoRules.maxPicked, selectionBehavior: .ordered,
            matching: .images, preferredItemEncoding: .compatible
        )
        .onChange(of: libraryItems) { _, items in
            guard !items.isEmpty else { return }
            libraryItems = []
            preparing = true
            pickNote = nil
            Task { @MainActor in
                let r = await WhatsAppPicking.load(items)
                preparing = false
                if r.skipped { pickNote = WhatsAppText.photoCantPrepare }
                if !r.drafts.isEmpty { picked = PickedPhotos(drafts: r.drafts) }
            }
        }
        .fullScreenCover(isPresented: $showCamera) {
            CameraPicker { image in
                showCamera = false
                guard let image else { return }
                pickNote = nil
                if let jpeg = WhatsAppImages.prepare(image) {
                    picked = PickedPhotos(drafts: [WhatsAppPhotoDraft(jpeg: jpeg)])
                } else {
                    pickNote = WhatsAppText.photoCantPrepare
                }
            }
            .ignoresSafeArea()
        }
        .sheet(item: $picked) { p in
            WhatsAppSendPhotosSheet(
                to: state.title, drafts: p.drafts,
                onSend: { drafts in
                    picked = nil
                    onSendPhotos(drafts)
                },
                onCancel: { picked = nil }
            )
        }
        .fullScreenCover(item: $viewing) { v in
            let bubble = state.photoBubble(v.id)
            WhatsAppPhotoViewer(photo: bubble?.photo, caption: bubble?.text) { viewing = nil }
        }
        .tint(LinkColor.primary)
    }

    @ViewBuilder private func row(_ item: WhatsAppThreadItem) -> some View {
        switch item {
        case .retryOlder:
            Button("Check for older messages", action: onOlder)
                .font(.footnote.weight(.medium))
                .frame(minHeight: 44)
        case .more, .loadingOlder:
            ProgressView()
                .padding(.vertical, 8)
                .accessibilityLabel(WhatsAppText.loadingOlder)
                .onAppear(perform: onOlder)
        case .historyStart(let line):
            VStack(spacing: 4) {
                LaneIntro(whatsapp: true, text: WhatsAppText.intro(state.title, group: state.group))
                Text(line)
                    .font(.caption)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .multilineTextAlignment(.center)
            }
            .padding(.bottom, 4)
        case .day(let label):
            Text(label)
                .font(.caption.weight(.semibold))
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(.top, 12)
                .padding(.bottom, 4)
                .accessibilityAddTraits(.isHeader)
        case .bubble(let bubble):
            WhatsAppBubbleView(
                bubble: bubble, onAction: { onAction($0, bubble.id) },
                onLoadPhoto: { if let id = bubble.photo?.id, !id.hasPrefix(WhatsAppText.pendingPrefix) { onLoadPhoto(id) } },
                onOpenPhoto: { if let id = bubble.photo?.id { viewing = ViewedPhoto(id: id) } }
            )
        }
    }

    private var header: some View {
        ZStack(alignment: .top) {
            VStack(spacing: 6) {
                WhatsAppAvatar(title: state.title, group: state.group, person: state.person, size: 42)
                Text(state.title)
                    .font(.headline)
                    .foregroundStyle(LinkColor.onSurface)
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)
                if state.smsPeer != nil {
                    LaneSwitch(lane: .whatsapp, otherUnread: state.textsUnread, name: state.firstName) { _ in onLane() }
                } else {
                    LaneTag(text: state.group ? WhatsAppText.groupTag(state.members) : WhatsAppText.lane, whatsapp: true)
                }
            }
            .frame(maxWidth: .infinity)
            if split, state.callNumber != nil {
                HStack {
                    Spacer()
                    Button { confirmingCall = true } label: {
                        Image(systemName: "phone.fill").frame(width: 22, height: 22)
                    }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.circle)
                    .accessibilityLabel("Call \(state.title)")
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, split ? 10 : 0)
        .padding(.bottom, 10)
        .background(LinkColor.surfaceContainerLowest)
        .overlay(alignment: .bottom) { Divider() }
    }

    @ViewBuilder private var bottom: some View {
        if !state.canSendHere {
            ComposerNote(symbol: "nosign", text: WhatsAppText.cantSendHere)
        } else {
            WhatsAppComposer(
                state: state, preparing: preparing, pickNote: pickNote, onDraft: onDraft, onSend: onSend, onTextInstead: onTextInstead,
                onResume: onResume, onSettings: onSettings, onLibrary: { showLibrary = true }, onCamera: CameraPicker.available ? { showCamera = true } : nil
            )
        }
    }
}

/// "…" while someone types.
struct TypingBubble: View {
    var label: String

    var body: some View {
        HStack(spacing: 4) {
            // Still dots, lighter to darker: no animation that runs while the chat is open.
            ForEach(0..<3, id: \.self) { i in
                Circle()
                    .fill(LinkColor.onSurfaceVariant.opacity(0.4 + 0.3 * Double(i)))
                    .frame(width: 7, height: 7)
            }
        }
        .padding(.horizontal, 15)
        .padding(.vertical, 13)
        .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.top, 4)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(label)
    }
}

/// A WhatsApp bubble: teal from this side, grey from theirs; a photo or a voice message as a
/// note that it plays on your primary phone; its delivery line and buttons.
struct WhatsAppBubbleView: View {
    var bubble: WhatsAppBubble
    var onAction: (WhatsAppBubbleAction) -> Void
    var onLoadPhoto: () -> Void = {}
    var onOpenPhoto: () -> Void = {}

    var body: some View {
        VStack(alignment: bubble.outgoing ? .trailing : .leading, spacing: 3) {
            if let sender = bubble.sender {
                Text(sender)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(LinkColor.waText)
                    .padding(.horizontal, 12)
                    .padding(.top, 4)
            }
            content
                .contextMenu {
                    if let text = bubble.text, !text.isEmpty {
                        Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = text }
                    }
                    if bubble.photo?.data != nil {
                        Button("Open", systemImage: "arrow.up.left.and.arrow.down.right", action: onOpenPhoto)
                    }
                }
            if let meta = bubble.meta {
                MetaLine(meta: meta, edited: bubble.edited)
                    .padding(.horizontal, 6)
            }
            if !bubble.actions.isEmpty {
                HStack(spacing: 8) {
                    ForEach(bubble.actions, id: \.self) { action in
                        Button(label(action), role: action == .discard ? .destructive : nil) { onAction(action) }
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                            .controlSize(.small)
                    }
                }
            }
            if bubble.meta == .unsure {
                Text(WhatsAppText.wontResend)
                    .font(.caption)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 6)
            }
            if let note = bubble.note {
                Text(note)
                    .font(.caption)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .multilineTextAlignment(bubble.outgoing ? .trailing : .leading)
                    .padding(.horizontal, 6)
            }
        }
        .frame(maxWidth: .infinity, alignment: bubble.outgoing ? .trailing : .leading)
        .padding(bubble.outgoing ? .leading : .trailing, 48)
        .padding(.top, bubble.first ? 6 : 0)
        .accessibilityElement(children: .contain)
    }

    private func label(_ action: WhatsAppBubbleAction) -> String {
        switch action {
        case .checkNow: WhatsAppText.checkNow
        case .sendAgain: WhatsAppText.sendAgain
        case .discard: WhatsAppText.discard
        }
    }

    private var fill: Color { bubble.outgoing ? LinkColor.waBubble : LinkColor.surfaceContainerHigh }
    private var ink: Color { bubble.outgoing ? .white : LinkColor.onSurface }

    @ViewBuilder private var content: some View {
        let shape = RoundedRectangle(cornerRadius: 18, style: .continuous)
        VStack(alignment: .leading, spacing: 6) {
            if let photo = bubble.photo {
                WhatsAppPhotoView(photo: photo, outgoing: bubble.outgoing, onLoad: onLoadPhoto, onOpen: onOpenPhoto)
                    .padding(.horizontal, -10)
                    .padding(.top, -5)
                    .padding(.bottom, bubble.text?.isEmpty == false ? 0 : -5)
            }
            if bubble.revoked {
                Text(WhatsAppText.deleted).italic()
            }
            if let media = bubble.media {
                HStack(spacing: 10) {
                    Image(systemName: WhatsAppIcons.media(media.kind))
                        .font(.body.weight(.semibold))
                        .frame(width: 34, height: 34)
                        .background(Circle().fill(ink.opacity(0.14)))
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(media.title).font(.subheadline.weight(.semibold))
                        Text(media.note).font(.caption).opacity(0.8)
                    }
                }
            }
            if let text = bubble.text, !text.isEmpty {
                MessageText(text, linkColor: bubble.outgoing ? ink : LinkColor.primary)
            }
            if bubble.truncated {
                Text(WhatsAppText.truncatedNote).font(.caption).opacity(0.8)
            }
        }
        .font(.body)
        .foregroundStyle(ink)
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
        .background(fill, in: shape)
        .contentShape(.contextMenuPreview, shape)
    }
}

/// Under a bubble: its time, where it came from and how far it got.
struct MetaLine: View {
    var meta: WhatsAppMeta
    var edited = false

    var body: some View {
        HStack(spacing: 4) {
            switch meta {
            case .time(let t), .plain(let t):
                Text(edited ? "\(t) · \(WhatsAppText.edited)" : t)
            case .sending:
                ProgressView().controlSize(.mini)
                Text(WhatsAppText.sending)
            case .checking:
                ProgressView().controlSize(.mini)
                Text(WhatsAppText.checking)
            case .sent(let t, let fold):
                Text(prefix(t, fold))
                WhatsAppTicksView(ticks: .sent)
                Text(WhatsAppText.sentNotDelivered)
            case .delivered(let t, let fold):
                Text(prefix(t, fold))
                WhatsAppTicksView(ticks: .delivered)
                Text(WhatsAppText.delivered)
            case .read(let t, let fold):
                Text(prefix(t, fold))
                WhatsAppTicksView(ticks: .read)
                Text(WhatsAppText.read)
            case .unsure:
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(LinkColor.warn)
                Text(WhatsAppText.notSure).fontWeight(.semibold).foregroundStyle(LinkColor.onWarnContainer)
            case .notSent(let why):
                Image(systemName: "exclamationmark.circle.fill").foregroundStyle(LinkColor.error)
                Text(why).fontWeight(.semibold).foregroundStyle(LinkColor.error)
            }
        }
        .font(.caption)
        .foregroundStyle(LinkColor.onSurfaceVariant)
        .accessibilityElement(children: .combine)
    }

    private func prefix(_ time: String, _ fold: Bool) -> String {
        var parts = [time]
        if edited { parts.append(WhatsAppText.edited) }
        if fold { parts.append(WhatsAppText.fromPrimaryPhone) }
        return parts.joined(separator: " · ") + " ·"
    }
}

/// WhatsApp's composer: why it can't send now (with Resume, Link WhatsApp or Text … instead),
/// the quick replies (they only fill the field), "WhatsApp message" and Send, and the route.
struct WhatsAppComposer: View {
    var state: WhatsAppChatUiState
    var preparing = false
    var pickNote: String?
    var onDraft: (String) -> Void
    var onSend: () -> Void
    var onTextInstead: () -> Void
    var onResume: () -> Void
    var onSettings: () -> Void
    var onLibrary: () -> Void = {}
    /// Nil without a camera (the simulator).
    var onCamera: (() -> Void)? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let banner = WhatsAppText.banner(state.connection) {
                offline(banner)
            }
            if !state.quickReplies.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        Image(systemName: "sparkles")
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(LinkColor.waText)
                            .accessibilityLabel(WhatsAppText.suggestedLabel)
                        ForEach(state.quickReplies, id: \.self) { reply in
                            Button(reply) { onDraft(reply) }
                                .font(.subheadline)
                                .foregroundStyle(LinkColor.waText)
                                .lineLimit(1)
                                .padding(.horizontal, 14)
                                .frame(minHeight: 34)
                                .overlay(Capsule().stroke(LinkColor.wa.opacity(0.55)))
                                .buttonStyle(.plain)
                                .accessibilityHint(WhatsAppText.suggestionHint)
                        }
                    }
                    .padding(.horizontal, 2)
                }
                .accessibilityElement(children: .contain)
                .accessibilityLabel(WhatsAppText.suggestedLabel)
            }
            if let pickNote {
                Text(pickNote).font(.caption).foregroundStyle(LinkColor.error).padding(.horizontal, 6)
            }
            HStack(alignment: .bottom, spacing: 8) {
                if state.canSendHere {
                    attach
                }
                TextField(WhatsAppText.placeholder, text: Binding(get: { state.draft }, set: onDraft), axis: .vertical)
                    .lineLimit(1...5)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                    .accessibilityLabel(WhatsAppText.placeholder)
                Button(action: onSend) {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 34))
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(.white, state.canSend ? LinkColor.wa : LinkColor.outlineVariant)
                }
                .buttonStyle(.plain)
                .disabled(!state.canSend)
                .accessibilityLabel(WhatsAppText.sendLabel)
            }
            if let problem = state.textProblem ?? state.problem {
                Text(problem).font(.caption).foregroundStyle(LinkColor.error).padding(.horizontal, 6)
            }
            Button(action: onSettings) {
                let cap = WhatsAppText.cap(state.connection)
                HStack(spacing: 4) {
                    Image(systemName: state.connection == .paused ? "pause.circle" : cap.off ? "exclamationmark.circle" : "bubble.left.fill")
                    Text(cap.text)
                    Image(systemName: "chevron.right").font(.caption2.weight(.semibold))
                }
                .font(.caption.weight(.medium))
                .foregroundStyle(cap.off ? LinkColor.onSurfaceVariant : LinkColor.waText)
            }
            .buttonStyle(.plain)
            .padding(.horizontal, 6)
            .accessibilityHint("Opens WhatsApp settings")
        }
        .padding(.horizontal, 12)
        .padding(.top, 8)
        .padding(.bottom, 6)
        .background(LinkColor.surfaceContainerLowest)
        .overlay(alignment: .top) { Divider() }
    }

    /// Add photo: the library (several at once) or the camera. Off while photos can't go.
    @ViewBuilder private var attach: some View {
        let enabled = state.canSendPhotos && !preparing
        Menu {
            Button(WhatsAppText.photoLibrary, systemImage: "photo.on.rectangle", action: onLibrary)
            if let onCamera {
                Button(WhatsAppText.camera, systemImage: "camera", action: onCamera)
            }
        } label: {
            Group {
                if preparing {
                    ProgressView().frame(width: 34, height: 34)
                } else {
                    Image(systemName: "plus.circle.fill")
                        .font(.system(size: 30))
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(enabled ? LinkColor.waText : LinkColor.outlineVariant, LinkColor.surfaceContainerHigh)
                        .frame(width: 34, height: 34)
                }
            }
            .padding(.bottom, 2)
        }
        .disabled(!enabled)
        .accessibilityLabel(WhatsAppText.addPhoto)
    }

    private func offline(_ text: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Label {
                Text(text).font(.subheadline)
            } icon: {
                Image(systemName: state.connection == .paused ? "pause.circle.fill" : "exclamationmark.triangle.fill")
            }
            .foregroundStyle(LinkColor.onWarnContainer)
            if let note = state.resumeNote, state.connection == .paused {
                Label(note, systemImage: "exclamationmark.circle.fill")
                    .font(.footnote.weight(.medium))
                    .foregroundStyle(LinkColor.onWarnContainer)
            }
            HStack(spacing: 8) {
                // Blue as design B's solid pill: white on orange is too faint to read.
                if state.connection == .paused {
                    Button(action: onResume) {
                        BusyLabel(busy: state.resuming, text: WhatsAppText.resume)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(LinkColor.primary)
                    .disabled(state.resuming)
                } else if state.canLink {
                    Button(WhatsAppText.linkWhatsApp, action: onSettings).buttonStyle(.borderedProminent).tint(LinkColor.primary)
                }
                if state.smsPeer != nil {
                    Button(action: onTextInstead) {
                        Label(WhatsAppText.textInstead(state.firstName), systemImage: "message")
                    }
                    .buttonStyle(.bordered)
                    .accessibilityHint("Moves what you typed to Texts. It goes as an SMS only when you tap Send.")
                }
            }
            .buttonBorderShape(.capsule)
            .controlSize(.small)
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(LinkColor.warnContainer, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }
}

// MARK: - New message by WhatsApp

public struct WhatsAppNewUiState: Sendable, Equatable {
    public var to: String
    public var toContact: ContactMatch?
    /// What Link said about the number; nil before it was asked.
    public var lookup: WhatsAppLookup?
    /// "To" holds a number Link can ask about.
    public var numberValid: Bool
    public var draft: String
    public var connection: WhatsAppConnection
    public var suggestions: [ContactResult]
    public var problem: String?
    /// This number's sends Link hasn't answered yet (no chat to show them in).
    public var sends: [WhatsAppBubble]
    /// Link WhatsApp may be offered (Link reports a state it links from).
    public var canLink: Bool

    public init(
        to: String = "", toContact: ContactMatch? = nil, lookup: WhatsAppLookup? = nil, numberValid: Bool = false, draft: String = "",
        connection: WhatsAppConnection = .connected(syncing: false), suggestions: [ContactResult] = [], problem: String? = nil,
        sends: [WhatsAppBubble] = [], canLink: Bool = false
    ) {
        self.canLink = canLink
        self.sends = sends
        self.to = to
        self.toContact = toContact
        self.lookup = lookup
        self.numberValid = numberValid
        self.draft = draft
        self.connection = connection
        self.suggestions = suggestions
        self.problem = problem
    }

    var canSend: Bool {
        guard connection.canSend, case .onWhatsApp = lookup else { return false }
        return WhatsAppRules.checkText(draft).text != nil
    }
}

/// New message › WhatsApp | Text: the WhatsApp side. A number is asked about once it's picked
/// or typed out; nothing is sent until Send.
public struct WhatsAppNewScreen: View {
    var state: WhatsAppNewUiState
    var onLane: () -> Void
    var onTo: (String) -> Void
    var onDraft: (String) -> Void
    var onSend: () -> Void
    var onContacts: () -> Void
    var onPick: (ContactResult) -> Void
    var onLookup: () -> Void
    var onTextInstead: () -> Void
    var onAction: (WhatsAppBubbleAction, String) -> Void
    /// Settings › WhatsApp (Link WhatsApp).
    var onSettings: () -> Void

    @Environment(\.foldSplit) private var split

    public init(
        state: WhatsAppNewUiState, onLane: @escaping () -> Void = {}, onTo: @escaping (String) -> Void = { _ in },
        onDraft: @escaping (String) -> Void = { _ in }, onSend: @escaping () -> Void = {}, onContacts: @escaping () -> Void = {},
        onPick: @escaping (ContactResult) -> Void = { _ in }, onLookup: @escaping () -> Void = {}, onTextInstead: @escaping () -> Void = {},
        onAction: @escaping (WhatsAppBubbleAction, String) -> Void = { _, _ in }, onSettings: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onAction = onAction
        self.onSettings = onSettings
        self.onLane = onLane
        self.onTo = onTo
        self.onDraft = onDraft
        self.onSend = onSend
        self.onContacts = onContacts
        self.onPick = onPick
        self.onLookup = onLookup
        self.onTextInstead = onTextInstead
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            NewLanePicker(lane: .whatsapp) { if $0 == .texts { onLane() } }
                .padding(.horizontal, 16)
                .padding(.top, 10)
            if let why = WhatsAppText.banner(state.connection) {
                // WhatsApp can't send now: said here, with the way to link it; Text is above.
                cantSend(why)
                    .padding(.horizontal, 16)
                    .padding(.top, 10)
            }
            HStack(spacing: 12) {
                Text("To").foregroundStyle(LinkColor.onSurfaceVariant)
                TextField("Name or number", text: Binding(get: { state.to }, set: onTo))
                    .keyboardType(.namePhonePad)
                    .autocorrectionDisabled()
                    .textContentType(.telephoneNumber)
                    .foregroundStyle(LinkColor.onSurface)
                    .onSubmit(onLookup)
                    .accessibilityLabel("To")
                Button(action: onContacts) {
                    Image(systemName: "person.crop.circle")
                        .font(.title3)
                        .foregroundStyle(LinkColor.primary)
                        .frame(width: 32, height: 32)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Choose from contacts")
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            lookupLine
            Divider()
            if !state.sends.isEmpty {
                VStack(spacing: 4) {
                    ForEach(state.sends) { bubble in
                        WhatsAppBubbleView(bubble: bubble) { onAction($0, bubble.id) }
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
            }
            if !state.suggestions.isEmpty {
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(state.suggestions) { result in
                            Button { onPick(result) } label: {
                                HStack(spacing: 12) {
                                    PersonAvatar(name: result.name, contactId: result.contactId, size: 36)
                                    VStack(alignment: .leading, spacing: 1) {
                                        Text(result.title).foregroundStyle(LinkColor.onSurface).lineLimit(1)
                                        if let subtitle = result.subtitle {
                                            Text(subtitle).font(.footnote).foregroundStyle(LinkColor.onSurfaceVariant).lineLimit(1)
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
            }
            Spacer(minLength: 0)
            Text(WhatsAppText.newFooter)
                .font(.footnote)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(16)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .safeAreaInset(edge: .bottom, spacing: 0) { composer }
        .background(LinkColor.surface)
        .navigationTitle(split ? "" : WhatsAppText.newTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(split ? .automatic : .hidden, for: .tabBar)
        .tint(LinkColor.primary)
        .task(id: state.numberValid ? state.to : "") {
            guard state.numberValid, state.lookup == nil else { return }
            try? await Task.sleep(nanoseconds: 800_000_000)
            guard !Task.isCancelled else { return }
            onLookup()
        }
    }

    private func cantSend(_ text: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Label {
                Text(text).font(.subheadline)
            } icon: {
                Image(systemName: state.connection == .paused ? "pause.circle.fill" : "exclamationmark.triangle.fill")
            }
            .foregroundStyle(LinkColor.onWarnContainer)
            // Only where Link links from the state it reports: never while its WhatsApp is
            // unavailable or holds another account.
            if state.canLink {
                Button(action: onSettings) {
                    Label(WhatsAppText.linkWhatsApp, systemImage: "link")
                }
                .buttonStyle(.borderedProminent)
                .tint(LinkColor.primary)
                .buttonBorderShape(.capsule)
                .controlSize(.small)
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(LinkColor.warnContainer, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .accessibilityElement(children: .contain)
    }

    @ViewBuilder private var lookupLine: some View {
        Group {
            switch state.lookup {
            case .checking?:
                HStack(spacing: 6) {
                    ProgressView().controlSize(.mini)
                    Text(WhatsAppText.lookingUp)
                }
                .foregroundStyle(LinkColor.onSurfaceVariant)
            case .onWhatsApp?:
                Label("On WhatsApp", systemImage: "checkmark.circle.fill").foregroundStyle(LinkColor.waText)
            case .notOnWhatsApp?:
                HStack(spacing: 8) {
                    Text(WhatsAppText.notOnWhatsApp).foregroundStyle(LinkColor.onWarnContainer)
                    Button(WhatsAppText.textInstead, action: onTextInstead).buttonStyle(.bordered).buttonBorderShape(.capsule).controlSize(.mini)
                }
            case .failed(let why)?:
                HStack(spacing: 8) {
                    Text(why).foregroundStyle(LinkColor.error)
                    // A lookup needs WhatsApp connected: no Try again that can't work.
                    if state.connection.canSend {
                        Button("Try again", action: onLookup).buttonStyle(.bordered).buttonBorderShape(.capsule).controlSize(.mini)
                    }
                }
            case nil:
                if let contact = state.toContact {
                    Text(contact.name).foregroundStyle(LinkColor.onSurfaceVariant)
                }
            }
        }
        .font(.footnote)
        .padding(.horizontal, 16)
        .padding(.bottom, 10)
    }

    private var composer: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .bottom, spacing: 8) {
                TextField(WhatsAppText.placeholder, text: Binding(get: { state.draft }, set: onDraft), axis: .vertical)
                    .lineLimit(1...5)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                Button(action: onSend) {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 34))
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(.white, state.canSend ? LinkColor.wa : LinkColor.outlineVariant)
                }
                .buttonStyle(.plain)
                .disabled(!state.canSend)
                .accessibilityLabel(WhatsAppText.sendLabel)
            }
            if let problem = state.problem {
                Text(problem).font(.caption).foregroundStyle(LinkColor.error).padding(.horizontal, 6)
            }
            Label(state.connection.canSend ? WhatsAppText.goesWithWhatsApp : WhatsAppText.notAvailableNow, systemImage: "bubble.left.fill")
                .font(.caption.weight(.medium))
                .foregroundStyle(state.connection.canSend ? LinkColor.waText : LinkColor.onWarnContainer)
                .padding(.horizontal, 6)
        }
        .padding(.horizontal, 12)
        .padding(.top, 8)
        .padding(.bottom, 6)
        .background(LinkColor.surfaceContainerLowest)
        .overlay(alignment: .top) { Divider() }
    }
}

/// WhatsApp | Text on New message.
struct NewLanePicker: View {
    var lane: MessagesLane
    var onPick: (MessagesLane) -> Void

    var body: some View {
        Picker("Send with", selection: Binding(get: { lane }, set: onPick)) {
            Label(WhatsAppText.lane, systemImage: "bubble.left.fill").tag(MessagesLane.whatsapp)
            Label("Text", systemImage: "message").tag(MessagesLane.texts)
        }
        .pickerStyle(.segmented)
    }
}

// MARK: - Settings › WhatsApp

public struct WhatsAppSettingsUiState: Sendable, Equatable {
    public var connection: WhatsAppConnection
    public var status: WhatsAppStatus?
    /// The QR code to draw while linking: memory only.
    public var linkCode: String?
    public var linking: Bool
    public var busy: Bool
    public var checking: Bool
    public var error: String?
    public var lockMessage: String?
    public var unlinkAsked: Bool
    public var toast: String?
    /// Link refused a code because it holds another account (`WhatsAppModel.mismatchHeld`).
    public var mismatchHeld: Bool
    /// The phone's time zone for the dates.
    public var timeZone: TimeZone

    public init(
        connection: WhatsAppConnection, status: WhatsAppStatus? = nil, linkCode: String? = nil, linking: Bool = false, busy: Bool = false,
        checking: Bool = false, error: String? = nil, lockMessage: String? = nil, unlinkAsked: Bool = false, toast: String? = nil,
        mismatchHeld: Bool = false, timeZone: TimeZone = .current
    ) {
        self.mismatchHeld = mismatchHeld
        self.connection = connection
        self.status = status
        self.linkCode = linkCode
        self.linking = linking
        self.busy = busy
        self.checking = checking
        self.error = error
        self.lockMessage = lockMessage
        self.unlinkAsked = unlinkAsked
        self.toast = toast
        self.timeZone = timeZone
    }

    var paused: Bool { connection == .paused }
    var linked: Bool { connection.linked || (connection == .unreachable && status?.stateValue.linked == true) }
    /// Why WhatsApp can't be used here, from Link's own state.
    var unusable: WhatsAppUnusable? { WhatsAppText.unusable(status, connection: connection, mismatchHeld: mismatchHeld) }
}

/// Settings › WhatsApp: how Link's linked device is, from Link's own status; pause, read
/// receipts and unlink after the phone's own check, at home; and Link WhatsApp with a QR code
/// that is hidden whenever Link isn't in front.
public struct WhatsAppSettingsScreen: View {
    var state: WhatsAppSettingsUiState
    /// Link isn't in front (the app switcher, a call): the QR code is covered.
    var hidden: Bool
    var onReadReceipts: (Bool) -> Void
    var onPause: (Bool) -> Void
    var onLink: () -> Void
    var onCancelLink: () -> Void
    var onUnlink: () -> Void
    var onConfirmUnlink: () -> Void
    var onDismissUnlink: () -> Void
    var onToastShown: () -> Void

    public init(
        state: WhatsAppSettingsUiState, hidden: Bool = false, onReadReceipts: @escaping (Bool) -> Void = { _ in },
        onPause: @escaping (Bool) -> Void = { _ in }, onLink: @escaping () -> Void = {}, onCancelLink: @escaping () -> Void = {},
        onUnlink: @escaping () -> Void = {}, onConfirmUnlink: @escaping () -> Void = {}, onDismissUnlink: @escaping () -> Void = {},
        onToastShown: @escaping () -> Void = {}
    ) {
        self.state = state
        self.hidden = hidden
        self.onReadReceipts = onReadReceipts
        self.onPause = onPause
        self.onLink = onLink
        self.onCancelLink = onCancelLink
        self.onUnlink = onUnlink
        self.onConfirmUnlink = onConfirmUnlink
        self.onDismissUnlink = onDismissUnlink
        self.onToastShown = onToastShown
    }

    public var body: some View {
        List {
            Section {
                VStack(alignment: .leading, spacing: 2) {
                    Text(WhatsAppText.settingsSubtitle)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
                // In line with the title and the cards below.
                .listRowInsets(EdgeInsets(top: 0, leading: 2, bottom: 4, trailing: 2))
                hero
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
                    .listRowInsets(EdgeInsets(top: 4, leading: 0, bottom: 4, trailing: 0))
                if let message = state.error ?? state.lockMessage {
                    Banner(symbol: "exclamationmark.triangle.fill", text: message)
                        .foregroundStyle(LinkColor.onWarnContainer)
                        .listRowBackground(LinkColor.warnContainer)
                }
                if let toast = state.toast {
                    Banner(symbol: "checkmark.circle.fill", text: toast)
                        .foregroundStyle(LinkColor.onOkContainer)
                        .listRowBackground(LinkColor.okContainer)
                        .task {
                            try? await Task.sleep(nanoseconds: 4_000_000_000)
                            onToastShown()
                        }
                }
            }
            if state.linked, let status = state.status {
                linkSection(status)
                sendingSection(status)
                Section {
                    SettingsRow(symbol: "pause.circle.fill", title: WhatsAppText.pauseTitle, subtitle: state.paused ? WhatsAppText.pauseOn : WhatsAppText.pauseOff) {
                        Toggle(WhatsAppText.pauseTitle, isOn: Binding(get: { state.paused }, set: onPause))
                            .labelsHidden()
                            .disabled(state.busy || state.checking)
                    }
                }
                .listRowBackground(LinkColor.groupedRow)
                Section {
                    Button(WhatsAppText.unlink, role: .destructive, action: onUnlink)
                        .frame(maxWidth: .infinity)
                        .disabled(state.busy || state.checking)
                } footer: {
                    Text(WhatsAppText.settingsFooter)
                }
                .listRowBackground(LinkColor.groupedRow)
            } else if !state.linking, state.unusable?.canLink == true {
                Section {
                    EmptyView()
                } footer: {
                    Text(WhatsAppText.linkFooter)
                }
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .navigationTitle(WhatsAppText.settingsTitle)
        .toolbarTitleDisplayMode(.large)
        .toolbar(.hidden, for: .tabBar)
        .confirmationDialog(
            WhatsAppText.unlinkTitle,
            isPresented: Binding(get: { state.unlinkAsked }, set: { if !$0 { onDismissUnlink() } }),
            titleVisibility: .visible
        ) {
            Button(WhatsAppText.unlink, role: .destructive, action: onConfirmUnlink)
            Button("Cancel", role: .cancel, action: onDismissUnlink)
        } message: {
            Text(WhatsAppText.unlinkBody)
        }
        .tint(LinkColor.primary)
    }

    // MARK: Hero

    @ViewBuilder private var hero: some View {
        if state.linking {
            linkingCard
        } else if state.linked {
            linkedCard
        } else {
            notLinkedCard
        }
    }

    private var heroShape: RoundedRectangle { RoundedRectangle(cornerRadius: 22, style: .continuous) }

    private var linkedCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .top, spacing: 12) {
                Image(systemName: state.paused ? "pause.fill" : "checkmark")
                    .font(.title3.weight(.bold))
                    .foregroundStyle(.white)
                    .frame(width: 44, height: 44)
                    .background(Circle().fill(state.paused ? LinkColor.warn : LinkColor.primary))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(state.paused ? WhatsAppText.pausedTitle : heroTitle)
                        .font(.title2.weight(.bold))
                        .foregroundStyle(LinkColor.onSurface)
                    Text(state.paused ? WhatsAppText.pausedBody : heroBody)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
            }
            RouteView(connection: state.connection)
            if state.paused {
                Button(action: { onPause(false) }) {
                    BusyLabel(busy: state.busy || state.checking, text: WhatsAppText.resume)
                }
                .buttonStyle(WideButtonStyle())
                .disabled(state.busy || state.checking)
            }
        }
        .padding(16)
        .background(heroShape.fill(state.paused ? LinkColor.warnContainer : LinkColor.primaryContainer.opacity(0.6)))
        .overlay(heroShape.stroke(LinkColor.outlineVariant.opacity(0.5)))
        .accessibilityElement(children: .contain)
    }

    private var heroTitle: String {
        switch state.connection {
        case .connected: WhatsAppText.linkedTitle
        case .connecting: "Connecting"
        case .offline: "Offline on Link"
        case .unreachable: "Link not reachable"
        default: WhatsAppText.linkedTitle
        }
    }

    private var heroBody: String {
        switch state.connection {
        case .connected(let syncing): syncing ? "Catching up with WhatsApp…" : WhatsAppText.linkedBody
        case .connecting: "Link is connecting to WhatsApp. Nothing is sent until it’s back."
        case .offline: "WhatsApp isn’t connected on Link. Link reconnects by itself and never sends a text instead."
        case .unreachable: WhatsAppText.unreachable
        default: WhatsAppText.linkedBody
        }
    }

    private var notLinkedCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .top, spacing: 12) {
                Image(systemName: "bubble.left")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .frame(width: 44, height: 44)
                    .background(Circle().fill(LinkColor.surfaceContainerHigh))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(state.unusable?.hero ?? WhatsAppText.notLinkedHero).font(.title2.weight(.bold)).foregroundStyle(LinkColor.onSurface)
                    Text(state.unusable?.body ?? WhatsAppText.unreachable).font(.subheadline).foregroundStyle(LinkColor.onSurfaceVariant)
                }
            }
            // Only in a state Link links from: never while its WhatsApp is unavailable, holds
            // another account, or can't be reached.
            if state.unusable?.canLink == true {
                Button(action: onLink) {
                    BusyLabel(busy: state.checking || state.busy, text: WhatsAppText.linkWhatsApp, symbol: "link")
                }
                .buttonStyle(WideButtonStyle())
                .disabled(state.checking || state.busy)
            }
        }
        .padding(16)
        .background(heroShape.fill(LinkColor.surfaceContainerLow))
        .overlay(heroShape.stroke(LinkColor.outlineVariant.opacity(0.5)))
    }

    private var linkingCard: some View {
        VStack(spacing: 14) {
            VStack(spacing: 2) {
                Text(WhatsAppText.scanTitle).font(.title3.weight(.bold)).foregroundStyle(LinkColor.onSurface)
                Text(WhatsAppText.scanBody).font(.subheadline).foregroundStyle(LinkColor.onSurfaceVariant)
            }
            ZStack {
                RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white)
                if let code = state.linkCode, !hidden {
                    QRCodeImage(text: code)
                        .padding(14)
                        .accessibilityLabel("QR code for WhatsApp on your primary phone")
                } else if hidden {
                    Label("Hidden while Link isn’t in front", systemImage: "eye.slash")
                        .font(.footnote)
                        .foregroundStyle(Color(rgb: 0x3C3C43))
                } else {
                    ProgressView()
                }
            }
            .frame(width: 220, height: 220)
            VStack(alignment: .leading, spacing: 8) {
                ForEach(Array(WhatsAppText.scanSteps.enumerated()), id: \.offset) { i, step in
                    HStack(alignment: .firstTextBaseline, spacing: 10) {
                        Text("\(i + 1)")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(.white)
                            .frame(width: 20, height: 20)
                            .background(Circle().fill(LinkColor.wa))
                        Text(step).font(.subheadline).foregroundStyle(LinkColor.onSurface)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            HStack {
                ProgressView().controlSize(.small)
                Text(WhatsAppText.waitingForScan).font(.subheadline).foregroundStyle(LinkColor.onSurfaceVariant)
                Spacer()
                Button("Cancel", action: onCancelLink).buttonStyle(.bordered).buttonBorderShape(.capsule)
            }
        }
        .padding(16)
        .background(heroShape.fill(LinkColor.surfaceContainerLow))
        .overlay(heroShape.stroke(LinkColor.outlineVariant.opacity(0.5)))
    }

    // MARK: Sections

    private func linkSection(_ status: WhatsAppStatus) -> some View {
        Section {
            if let account = status.account {
                SettingsRow(symbol: "phone.bubble.fill", title: "WhatsApp number", subtitle: account.numberRedacted)
                if let shownAs = account.shownAs, !shownAs.isEmpty {
                    SettingsRow(symbol: "desktopcomputer", title: "Name in Linked devices", subtitle: shownAs)
                }
                if let since = day(account.linkedAt) {
                    SettingsRow(symbol: "link", title: "Linked since", subtitle: since)
                }
            }
            if state.connection != .connected(syncing: false), state.connection != .connected(syncing: true),
               let last = moment(status.lastConnectedAt) {
                SettingsRow(symbol: "clock", title: "Last connected", subtitle: last)
            }
            if let since = day(status.historySince) {
                SettingsRow(symbol: "clock.arrow.circlepath", title: "Oldest message on Link", subtitle: since + ". Scroll up in a chat to load older messages.")
            }
        } header: {
            Text("This link")
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func sendingSection(_ status: WhatsAppStatus) -> some View {
        Section {
            SettingsRow(symbol: "checkmark.message.fill", title: WhatsAppText.readReceipts, subtitle: WhatsAppText.readReceiptsBody) {
                Toggle(WhatsAppText.readReceipts, isOn: Binding(get: { status.readReceipts }, set: onReadReceipts))
                    .labelsHidden()
                    .disabled(state.busy || state.checking)
            }
            SettingsRow(symbol: "lock.fill", title: WhatsAppText.ifOffline, subtitle: WhatsAppText.ifOfflineBody)
        } header: {
            Text("Sending")
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func day(_ iso: String?) -> String? {
        guard let date = Timestamp.parse(iso) else { return nil }
        return SettingsText.format(date, "d MMM yyyy", state.timeZone)
    }

    private func moment(_ iso: String?) -> String? {
        guard let date = Timestamp.parse(iso) else { return nil }
        return SettingsText.format(date, "d MMM, HH:mm", state.timeZone)
    }
}

/// Primary phone → WhatsApp → Link → this phone: where a message travels, as far as Link knows it.
struct RouteView: View {
    var connection: WhatsAppConnection

    var body: some View {
        HStack(alignment: .top, spacing: 0) {
            node("iphone.gen3", "Phone", "Primary", tint: LinkColor.onSurfaceVariant)
            link(cut: false)
            node("bubble.left.fill", WhatsAppText.lane, WhatsAppText.stateWord(connection), tint: LinkColor.wa)
            link(cut: connection == .paused || connection == .offline)
            node(connection == .paused ? "pause.fill" : "server.rack", "Link", linkWord,
                 tint: connection == .paused ? LinkColor.warn : LinkColor.onSurfaceVariant)
            link(cut: connection == .unreachable)
            node("iphone", "iPhone", "This phone", tint: LinkColor.onSurfaceVariant)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Route: your primary phone, WhatsApp \(WhatsAppText.stateWord(connection).lowercased()), Link \(linkWord.lowercased()), this phone")
    }

    private var linkWord: String {
        switch connection {
        case .paused: "Paused"
        case .unavailable: "Not available"
        case .notLinked, .absent: "Not linked"
        default: "Linked"
        }
    }

    private func node(_ symbol: String, _ title: String, _ subtitle: String, tint: Color) -> some View {
        VStack(spacing: 3) {
            Image(systemName: symbol)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(tint)
                .frame(width: 40, height: 40)
                .background(Circle().fill(LinkColor.surfaceContainerLowest))
                .overlay(Circle().stroke(LinkColor.outlineVariant.opacity(0.6)))
            Text(title).font(.caption.weight(.semibold)).foregroundStyle(LinkColor.onSurface).lineLimit(1).minimumScaleFactor(0.75)
            Text(subtitle).font(.caption2).foregroundStyle(LinkColor.onSurfaceVariant).lineLimit(1).minimumScaleFactor(0.8)
        }
        .frame(maxWidth: .infinity)
    }

    private func link(cut: Bool) -> some View {
        Rectangle()
            .fill(cut ? LinkColor.warn : LinkColor.outlineVariant)
            .frame(height: 2)
            .frame(maxWidth: 16)
            .padding(.top, 19)
            .opacity(cut ? 0.8 : 1)
    }
}

/// Unfolded, before a WhatsApp chat is picked.
public struct WhatsAppPlaceholder: View {
    public init() {}

    public var body: some View {
        ContentUnavailableView {
            Label(WhatsAppText.lane, systemImage: "bubble.left.and.bubble.right")
        } description: {
            Text("Pick a chat, or start a new message.")
        }
        .foregroundStyle(LinkColor.onSurfaceVariant)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinkColor.surface)
    }
}
