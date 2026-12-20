import LinkKit
import SwiftUI

/// The outer screen's tabs.
public enum HomeTab: String, Hashable, Sendable, CaseIterable {
    case contacts, recents, keypad, messages
}

/// Unfolded: the list in the left pane.
public enum HomeList: String, Hashable, Sendable, CaseIterable {
    case contacts, recents, messages

    var tab: HomeTab {
        switch self {
        case .contacts: .contacts
        case .recents: .recents
        case .messages: .messages
        }
    }

    var title: String {
        switch self {
        case .contacts: "Contacts"
        case .recents: "Recents"
        case .messages: "Messages"
        }
    }

    /// The tab's symbol, as on the outer screen's tab bar.
    var symbol: String {
        switch self {
        case .contacts: "person.crop.circle.fill"
        case .recents: "clock.fill"
        case .messages: "message.fill"
        }
    }

    /// VoiceOver's word for the tab's count.
    func badgeDescription(_ count: Int) -> String {
        switch self {
        case .contacts: ""
        case .recents: count == 1 ? "1 missed call" : "\(count) missed calls"
        case .messages: count == 1 ? "1 unread" : "\(count) unread"
        }
    }
}

/// A screen opened from a list: pushed on the tab's stack folded, on the right unfolded.
public enum HomeRoute: Hashable, Sendable {
    /// A contact's page, or a number's that isn't a contact.
    case person(PersonRef)
    /// "Show all" on a person page: every call and text.
    case history(PersonRef)
    case conversation(String)
    case newMessage
    case settings
    /// Link's health: from the signal bars, or Settings › Status.
    case status
    /// Settings › Quiet hours, or the keypad's Quiet hours chip.
    case quietHours
    /// Settings › Phones, after the phone's own check.
    case phones
    /// Settings › Transcripts › Vocabulary: the owner's spellings for transcripts.
    case vocabulary
    /// Settings › Gateway › This Pixel: the paired Pixel's managed settings and health.
    case thisPixel
    /// Settings › Link AI: who reaches the assistant, transcripts' retention, OpenAI's cost.
    case linkAI
    /// A call's transcript and summary, by its call id: from Recents or a person page.
    case transcript(String)
    /// The call the assistant has, by its call id: what is said, and Pick up (Recents' bar, the
    /// `assistant.answered` notification).
    case assistantCall(String)
    /// A WhatsApp chat, by its chat id (design B's WhatsApp lane).
    case whatsappChat(String)
    /// New message by WhatsApp.
    case whatsappNew
    /// Settings › WhatsApp: the link, pause, read receipts, unlink.
    case whatsappSettings
    /// One of Settings' own pages (Connection, Ringing & alerts, App preferences, Assistant,
    /// Transcripts, Pixel Gateway); the directory's other links open the screens above.
    case settingsPage(SettingsPage)

    /// Who a change on this screen reaches, said at its top; nil outside Settings.
    public var settingsScope: SettingsScope? {
        switch self {
        case .settingsPage(let page): page.scope
        case .quietHours, .linkAI, .whatsappSettings, .phones, .vocabulary: .allPhones
        case .thisPixel: .pixel
        case .status: .server
        default: nil
        }
    }
}

extension HomeRoute {
    /// Where a link in Settings' directory goes.
    public init(_ page: SettingsPage) {
        switch page {
        case .quietHours: self = .quietHours
        case .linkAI: self = .linkAI
        case .whatsapp: self = .whatsappSettings
        case .phones: self = .phones
        case .server: self = .status
        case .connection, .ringing, .app, .assistant, .transcripts, .pixel: self = .settingsPage(page)
        }
    }
}

extension SettingsPage {
    /// The directory's link for a screen open beside it unfolded; nil for one it doesn't list.
    public init?(route: HomeRoute) {
        switch route {
        case .settingsPage(let page): self = page
        case .quietHours: self = .quietHours
        case .linkAI: self = .linkAI
        case .whatsappSettings: self = .whatsapp
        case .phones: self = .phones
        case .status: self = .server
        default: return nil
        }
    }
}

/// Where the home is: the tab and each tab's stack on the outer screen; unfolded, the list
/// on the left and what's open on the right (empty: the keypad). Folding and unfolding
/// carry what's open across.
public struct HomeNavigation: Equatable, Sendable {
    public var tab: HomeTab
    public var contacts: [HomeRoute]
    public var recents: [HomeRoute]
    public var messages: [HomeRoute]
    /// Unfolded: the list on the left.
    public var list: HomeList
    /// Unfolded: what's open on the right, then what was pushed over it. Empty: the keypad.
    public var detail: [HomeRoute]

    /// Link opens on Contacts.
    public init(
        tab: HomeTab = .contacts, contacts: [HomeRoute] = [], recents: [HomeRoute] = [], messages: [HomeRoute] = [],
        list: HomeList = .contacts, detail: [HomeRoute] = []
    ) {
        self.tab = tab
        self.contacts = contacts
        self.recents = recents
        self.messages = messages
        self.list = list
        self.detail = detail
    }

    /// Folded: the stack of a tab (the keypad has none).
    public func path(_ tab: HomeTab) -> [HomeRoute] {
        switch tab {
        case .contacts: contacts
        case .recents: recents
        case .messages: messages
        case .keypad: []
        }
    }

    public mutating func setPath(_ path: [HomeRoute], for tab: HomeTab) {
        switch tab {
        case .contacts: contacts = path
        case .recents: recents = path
        case .messages: messages = path
        case .keypad: break
        }
    }

    /// The screen in front: the top of the tab's stack folded, of the right pane unfolded.
    public func top(split: Bool) -> HomeRoute? {
        split ? detail.last : path(tab).last
    }

    /// Opens a screen from a list or a tile: folded on top of the tab's list (the keypad
    /// opens it on Contacts), unfolded in place of what's on the right.
    public mutating func show(_ route: HomeRoute, split: Bool) {
        if split {
            detail = [route]
        } else {
            if tab == .keypad { tab = .contacts }
            setPath([route], for: tab)
        }
    }

    /// Opens a screen over the one in front (a person page's Message, "Show all", Settings
    /// from a toolbar): folded on the tab's stack, unfolded over what's on the right.
    public mutating func push(_ route: HomeRoute, split: Bool) {
        if split {
            if detail.last != route { detail.append(route) }
        } else {
            if tab == .keypad { tab = .contacts }
            var path = path(tab)
            if path.last != route { path.append(route) }
            setPath(path, for: tab)
        }
    }

    /// A conversation from outside Messages' list (the keypad's Message, a notification):
    /// folded on the Messages tab, unfolded on the right.
    public mutating func openConversation(_ peer: String, split: Bool) {
        if split {
            detail = [.conversation(peer)]
        } else {
            tab = .messages
            messages = [.conversation(peer)]
        }
    }

    /// A WhatsApp chat from outside Messages' list (its notification): folded on the Messages
    /// tab, unfolded on the right with Messages on the left.
    public mutating func openWhatsApp(_ chatId: String, split: Bool) {
        if split {
            pick(.messages)
            detail = [.whatsappChat(chatId)]
        } else {
            tab = .messages
            messages = [.whatsappChat(chatId)]
        }
    }

    /// A call's detail from a notification (the assistant took a message): folded on the
    /// Recents tab, unfolded on the right with Recents on the left.
    public mutating func openCall(_ callId: String, split: Bool) {
        if split {
            pick(.recents)
            detail = [.transcript(callId)]
        } else {
            tab = .recents
            recents = [.transcript(callId)]
        }
    }

    /// The call the assistant has, from its notification: folded on the Recents tab, unfolded on
    /// the right with Recents on the left.
    public mutating func openAssistantCall(_ callId: String, split: Bool) {
        if split {
            pick(.recents)
            detail = [.assistantCall(callId)]
        } else {
            tab = .recents
            recents = [.assistantCall(callId)]
        }
    }

    /// `route` gives way to `next` wherever it is open (the call the assistant had, once it is
    /// over, to its detail).
    public mutating func replace(_ route: HomeRoute, with next: HomeRoute) {
        func swap(_ path: [HomeRoute]) -> [HomeRoute] { path.map { $0 == route ? next : $0 } }
        contacts = swap(contacts)
        recents = swap(recents)
        messages = swap(messages)
        detail = swap(detail)
    }

    /// The front screen gives way to another (New message to the conversation it sent to).
    public mutating func replaceTop(with route: HomeRoute, split: Bool) {
        if split {
            if detail.isEmpty { detail = [route] } else { detail[detail.count - 1] = route }
        } else {
            var path = path(tab)
            if path.isEmpty { path = [route] } else { path[path.count - 1] = route }
            setPath(path, for: tab)
        }
    }

    /// Settings is open unfolded: its directory takes the left pane and the page picked in it
    /// the right (`detail` is `[.settings, page, …]`).
    public func settingsOpen(split: Bool) -> Bool {
        split && detail.first == .settings
    }

    /// Settings' directory is on screen: unfolded beside its page, folded in front.
    public func settingsDirectoryVisible(split: Bool) -> Bool {
        split ? settingsOpen(split: true) : top(split: false) == .settings
    }

    /// Only the directory that requested the unlock can use its result.
    public mutating func openUnlockedPhones(from origin: HomeNavigation, split: Bool) -> Bool {
        guard self == origin, settingsDirectoryVisible(split: split) else { return false }
        openSetting(.phones, split: split)
        return true
    }

    /// Unfolded, the page picked in Settings' directory.
    public var selectedSetting: HomeRoute? {
        detail.first == .settings ? detail.dropFirst().first : nil
    }

    /// A link in Settings' directory: unfolded its page takes the right pane, folded it goes
    /// over the directory (in place of a page opened from it before).
    public mutating func openSetting(_ route: HomeRoute, split: Bool) {
        if split {
            detail = [.settings, route]
            return
        }
        if tab == .keypad { tab = .contacts }
        var path = path(tab)
        if let i = path.lastIndex(of: .settings) {
            path = Array(path[...i]) + [route]
        } else if path.last != route {
            path.append(route)
        }
        setPath(path, for: tab)
    }

    /// Unfolded: the list on the left; its tab is the one folding goes back to.
    public mutating func pick(_ list: HomeList) {
        self.list = list
        tab = list.tab
    }

    /// The right pane shows the keypad.
    public mutating func showKeypad(split: Bool) {
        if split { detail = [] } else { tab = .keypad }
    }

    /// The fold changed: what was open stays open, and what was closed stays closed.
    /// Unfolding shows the tab's list on the left and moves its stack to the right (the
    /// keypad tab: the keypad, and the list as it was); folding goes back to the list's tab
    /// with what was on the right as its stack, and to the keypad tab when it was never left.
    public mutating func fold(split nowSplit: Bool) {
        if nowSplit {
            switch tab {
            case .keypad:
                detail = []
            case .contacts, .recents, .messages:
                list = HomeList(rawValue: tab.rawValue) ?? .contacts
                detail = path(tab)
                setPath([], for: tab)
            }
        } else if tab != .keypad || !detail.isEmpty {
            tab = list.tab
            setPath(detail, for: tab)
        }
    }

    /// The conversation in front, which marks its texts read.
    public func visiblePeer(split: Bool) -> String? {
        if case .conversation(let peer)? = top(split: split) { return peer }
        return nil
    }

    /// The WhatsApp chat in front, which marks its messages read.
    public func visibleChat(split: Bool) -> String? {
        if case .whatsappChat(let chatId)? = top(split: split) { return chatId }
        return nil
    }

    /// Recents' list is on screen (its missed calls count as seen).
    public func recentsVisible(split: Bool) -> Bool {
        split ? list == .recents && !settingsOpen(split: true) : tab == .recents
    }

    /// Where a Resume from Messages or a chat may act, as the navigation says (whatever covers
    /// it for a moment, such as Face ID's sheet): the WhatsApp lane of Messages' own list, and
    /// the WhatsApp chat in front. A Resume on its way ends when this changes.
    public func whatsappResumeScope(split: Bool, lane: MessagesLane) -> String {
        let list = split ? self.list == .messages && !settingsOpen(split: true) : tab == .messages && messages.isEmpty
        return (list && lane == .whatsapp ? "lane" : "") + "|" + (visibleChat(split: split) ?? "")
    }

    /// Messages' list or one of its conversations is on screen.
    public func messagesVisible(split: Bool) -> Bool {
        split
            ? (list == .messages && !settingsOpen(split: true)) || visiblePeer(split: true) != nil || visibleChat(split: true) != nil
            : tab == .messages || visiblePeer(split: false) != nil || visibleChat(split: false) != nil
    }

    /// WhatsApp's session ended (unlink, another account, the link lost): its chats and New
    /// message by WhatsApp close wherever they are open, with what was opened over them.
    public mutating func closeWhatsApp() {
        func cut(_ path: [HomeRoute]) -> [HomeRoute] {
            guard let i = path.firstIndex(where: { route in
                if case .whatsappChat = route { return true }
                return route == .whatsappNew
            }) else { return path }
            return Array(path[..<i])
        }
        contacts = cut(contacts)
        recents = cut(recents)
        messages = cut(messages)
        detail = cut(detail)
    }

    /// Sign-out: back to Contacts with nothing open.
    public mutating func reset() {
        self = HomeNavigation()
    }
}

/// The home: on the outer screen the tabs Contacts · Recents · Keypad · Messages, each list
/// with its own stack; unfolded, a list on the left of the hinge (picked with Contacts ·
/// Recents · Messages) and on the right whatever is open, else the keypad. Settings is the
/// gear on the lists. The screens come in as views, so this stays free of the model.
///
/// Each screen is built only where it shows (`Deferred`): a tab never opened, or a list not
/// picked unfolded, isn't worked out, and what a screen reads from the model updates that
/// screen alone.
public struct HomeScreen<Contacts: View, Recents: View, Keypad: View, Messages: View, Destination: View>: View {
    @Binding var nav: HomeNavigation
    var unseenMissed: Int
    var unreadMessages: Int
    var contacts: () -> Contacts
    var recents: () -> Recents
    var keypad: () -> Keypad
    var messages: () -> Messages
    var destination: (HomeRoute) -> Destination
    /// The Pixel's signal bars beside the gear; nil without a paired Gateway.
    var signal: StatusRules.Bars?
    /// The gear; nil opens Settings' directory alone.
    var onSettings: (() -> Void)?

    @Environment(\.foldSplit) private var split

    public init(
        nav: Binding<HomeNavigation>,
        unseenMissed: Int,
        unreadMessages: Int = 0,
        signal: StatusRules.Bars? = nil,
        onSettings: (() -> Void)? = nil,
        @ViewBuilder contacts: @escaping () -> Contacts,
        @ViewBuilder recents: @escaping () -> Recents,
        @ViewBuilder keypad: @escaping () -> Keypad,
        @ViewBuilder messages: @escaping () -> Messages,
        @ViewBuilder destination: @escaping (HomeRoute) -> Destination
    ) {
        _nav = nav
        self.signal = signal
        self.onSettings = onSettings
        self.unseenMissed = unseenMissed
        self.unreadMessages = unreadMessages
        self.contacts = contacts
        self.recents = recents
        self.keypad = keypad
        self.messages = messages
        self.destination = destination
    }

    public var body: some View {
        Group {
            if split {
                twoPanes
            } else {
                tabs
            }
        }
        .tint(LinkColor.primary)
    }

    // MARK: Outer screen

    private var tabs: some View {
        TabView(selection: $nav.tab) {
            Tab("Contacts", systemImage: "person.crop.circle.fill", value: HomeTab.contacts) {
                stack(.contacts) { Deferred(build: contacts) }
            }
            Tab("Recents", systemImage: "clock.fill", value: HomeTab.recents) {
                stack(.recents) { Deferred(build: recents) }
            }
            .badge(nav.tab == .recents ? 0 : unseenMissed)
            Tab("Keypad", systemImage: "circle.grid.3x3.fill", value: HomeTab.keypad) {
                Deferred(build: keypad)
            }
            Tab("Messages", systemImage: "message.fill", value: HomeTab.messages) {
                stack(.messages) { Deferred(build: messages) }
            }
            .badge(nav.tab == .messages ? 0 : unreadMessages)
        }
    }

    private func stack<Root: View>(_ tab: HomeTab, @ViewBuilder root: () -> Root) -> some View {
        NavigationStack(path: Binding(get: { nav.path(tab) }, set: { nav.setPath($0, for: tab) })) {
            root()
                .toolbar {
                    if let signal {
                        ToolbarItem(placement: .topBarTrailing) {
                            SignalButton(bars: signal) { nav.push(.status, split: false) }
                        }
                    }
                    ToolbarItem(placement: .topBarTrailing) {
                        SettingsButton { if let onSettings { onSettings() } else { nav.push(.settings, split: false) } }
                    }
                }
                .navigationDestination(for: HomeRoute.self) { route in
                    destination(route).settingsScopeChip(route.settingsScope)
                }
        }
    }

    // MARK: Unfolded

    /// The left pane: the list with its large title, its search and the signal bars and gear
    /// at the top, and the glass tab bar (Contacts · Recents · Messages) floating at the bottom,
    /// as on the outer screen. The bar is the pane's own, so it never shares the top row with
    /// the toolbar's buttons.
    private var twoPanes: some View {
        FoldSplit {
            if nav.settingsOpen(split: true) {
                settingsPane
            } else {
                listPane
            }
        } right: {
            // The right pane draws its own bar (Back, Keypad): a navigation bar beside the
            // hinge puts its buttons in a column at the pane's edge, half behind the left pane.
            // So screens opened here keep their actions in their content when unfolded.
            // With Settings open, its first item is the directory on the left: the page picked
            // there is the right pane's root.
            NavigationStack(path: Binding(
                get: { Array(nav.detail.dropFirst(rightRoot)) },
                set: { rest in nav.detail = Array(nav.detail.prefix(rightRoot)) + rest }
            )) {
                Group {
                    if nav.settingsOpen(split: true) {
                        if let page = nav.selectedSetting {
                            paned(page, pushed: false)
                        } else {
                            SettingsPlaceholder()
                        }
                    } else if let open = nav.detail.first {
                        paned(open, pushed: false)
                    } else {
                        Deferred(build: keypad).toolbar(.hidden, for: .navigationBar)
                    }
                }
                .navigationDestination(for: HomeRoute.self) { paned($0, pushed: true) }
            }
        }
        .background(LinkColor.surface.ignoresSafeArea())
    }

    /// How many of `detail`'s screens come before the right pane's stack: the root, and with
    /// Settings open the directory too.
    private var rightRoot: Int { nav.settingsOpen(split: true) ? 2 : 1 }

    /// Unfolded with Settings open: its directory on the left, with Back to Link's lists.
    private var settingsPane: some View {
        NavigationStack {
            destination(.settings)
                .toolbar {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Back to Link", systemImage: "chevron.backward") { nav.detail = [] }
                            .labelStyle(.iconOnly)
                    }
                }
        }
    }

    private var listPane: some View {
        NavigationStack {
            Group {
                switch nav.list {
                case .contacts: Deferred(build: contacts)
                case .recents: Deferred(build: recents)
                case .messages: Deferred(build: messages)
                }
            }
            .safeAreaBar(edge: .bottom, spacing: 0) {
                PaneTabBar(
                    selected: nav.list,
                    badges: [.recents: nav.list == .recents ? 0 : unseenMissed, .messages: nav.list == .messages ? 0 : unreadMessages]
                ) { nav.pick($0) }
                .padding(.horizontal, 16)
                .padding(.bottom, 8)
            }
            .toolbar {
                if let signal {
                    ToolbarItem(placement: .topBarTrailing) {
                        SignalButton(bars: signal) { nav.detail = [.status] }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    SettingsButton { if let onSettings { onSettings() } else { nav.detail = [.settings] } }
                }
            }
        }
    }

    /// A screen on the right with the pane's bar above it.
    private func paned(_ route: HomeRoute, pushed: Bool) -> some View {
        destination(route)
            .toolbar(.hidden, for: .navigationBar)
            .safeAreaInset(edge: .top, spacing: 0) { paneBar(route, pushed: pushed) }
    }

    /// Unfolded, above what's open on the right: Back when it was opened over another
    /// screen, and Keypad, which brings the keypad back; the title centred, or after the
    /// buttons when centred it would run into them.
    private func paneBar(_ route: HomeRoute, pushed: Bool) -> some View {
        let settings = nav.settingsOpen(split: true)
        return PaneBarLayout(trailing: settings && route.settingsScope != nil) {
            HStack(spacing: 8) {
                if pushed {
                    Button("Back", systemImage: "chevron.backward") { nav.detail.removeLast() }
                        .labelStyle(.iconOnly)
                }
                // Beside Settings' directory the pane is Settings' own: Back to Link is on the left.
                if !settings {
                    Button("Keypad", systemImage: "circle.grid.3x3.fill") { nav.detail = [] }
                        .labelStyle(.titleAndIcon)
                }
            }
            Text(paneTitle(route) ?? "")
                .font(.headline)
                .foregroundStyle(LinkColor.onSurface)
                .lineLimit(1)
                .accessibilityAddTraits(.isHeader)
            if settings, let scope = route.settingsScope {
                SettingsScopeChip(scope: scope)
            }
        }
        .buttonStyle(.glass)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
        .padding(.horizontal, 16)
        .padding(.vertical, 6)
    }

    /// The bar's title, for the screens that have no header of their own unfolded.
    private func paneTitle(_ route: HomeRoute) -> String? {
        switch route {
        case .settings: "Settings"
        case .status: "Status"
        case .quietHours: QuietHoursText.title
        case .phones: PhonesText.title
        case .vocabulary: VocabularyRules.title
        case .thisPixel: PixelRules.title
        case .linkAI: AIRules.title
        case .newMessage, .whatsappNew: "New message"
        case .whatsappSettings: WhatsAppText.settingsTitle
        case .settingsPage(let page): page.title
        default: nil
        }
    }

}

/// Unfolded, at the bottom of the left pane: Contacts · Recents · Messages on frosted glass,
/// the picked one blue on a soft fill, with a red count for unseen missed calls and unread
/// texts, as the outer screen's tab bar.
struct PaneTabBar: View {
    var selected: HomeList
    var badges: [HomeList: Int] = [:]
    var onPick: (HomeList) -> Void

    var body: some View {
        HStack(spacing: 4) {
            ForEach(HomeList.allCases, id: \.self) { list in
                item(list)
            }
        }
        .padding(4)
        // Frosted, with enough of the page's colour under the glass that the rows passing
        // under it never mix with the tabs' words.
        .background(Capsule().fill(LinkColor.surfaceContainerLow.opacity(0.95)))
        .glassEffect(.regular.interactive(), in: Capsule())
        .shadow(color: .black.opacity(0.12), radius: 12, y: 4)
        .frame(maxWidth: 380)
    }

    private func item(_ list: HomeList) -> some View {
        let on = list == selected
        let count = badges[list] ?? 0
        return Button { onPick(list) } label: {
            VStack(spacing: 2) {
                Image(systemName: list.symbol)
                    .font(.system(size: 19, weight: .medium))
                    .frame(height: 24)
                    .overlay(alignment: .topTrailing) {
                        if count > 0 {
                            Text(count > 99 ? "99+" : "\(count)")
                                .font(.caption2.weight(.semibold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 5)
                                .frame(minWidth: 18, minHeight: 18)
                                .background(Capsule().fill(LinkColor.error))
                                .offset(x: 12, y: -6)
                        }
                    }
                Text(list.title)
                    .font(.caption.weight(.medium))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .foregroundStyle(on ? LinkColor.primary : LinkColor.onSurface)
            .frame(maxWidth: .infinity, minHeight: 50)
            .background {
                if on { Capsule().fill(LinkColor.onSurface.opacity(0.08)) }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(list.title)
        .accessibilityValue(count > 0 ? list.badgeDescription(count) : "")
        .accessibilityAddTraits(on ? [.isSelected, .isButton] : .isButton)
    }
}

/// The pane bar's layout: its buttons (the first view) at the leading edge, and its title
/// (the second, if any) centred on the whole bar as a navigation bar's is. When centred it
/// would run into the buttons (Back and Keypad over a pushed screen), it moves along to
/// just after them, and is cut short only when even there it doesn't fit.
struct PaneBarLayout: Layout {
    /// The least room between the buttons and the title (as between the buttons).
    var spacing: CGFloat = 8
    /// The third view (Settings' scope chip) sits at the trailing edge, and the title keeps
    /// clear of it.
    var trailing = false

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let sizes = subviews.map { $0.sizeThatFits(.unspecified) }
        let natural = sizes.map(\.width).reduce(0, +) + spacing * CGFloat(max(0, sizes.count - 1))
        return CGSize(width: proposal.width ?? natural, height: sizes.map(\.height).max() ?? 0)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let buttons = subviews.first else { return }
        let size = buttons.sizeThatFits(.unspecified)
        buttons.place(at: CGPoint(x: bounds.minX, y: bounds.midY), anchor: .leading, proposal: ProposedViewSize(size))
        guard subviews.count > 1 else { return }
        var room = bounds
        if trailing, subviews.count > 2 {
            let chip = subviews[2]
            let chipSize = chip.sizeThatFits(.unspecified)
            chip.place(at: CGPoint(x: bounds.maxX, y: bounds.midY), anchor: .trailing, proposal: ProposedViewSize(chipSize))
            room.size.width = max(0, room.width - chipSize.width - spacing)
        }
        let title = subviews[1]
        let frame = Self.title(in: room, centre: bounds.midX, buttons: size.width, title: title.sizeThatFits(.unspecified).width, spacing: spacing)
        title.place(at: CGPoint(x: frame.x, y: bounds.midY), anchor: .leading, proposal: ProposedViewSize(width: frame.width, height: nil))
    }

    /// The title's leading edge and width in `bounds`, after buttons `buttons` wide.
    static func title(in bounds: CGRect, buttons: CGFloat, title: CGFloat, spacing: CGFloat) -> (x: CGFloat, width: CGFloat) {
        Self.title(in: bounds, centre: bounds.midX, buttons: buttons, title: title, spacing: spacing)
    }

    /// As above, centred on `centre` (the whole bar's middle) while it fits in `bounds`.
    static func title(in bounds: CGRect, centre: CGFloat, buttons: CGFloat, title: CGFloat, spacing: CGFloat) -> (x: CGFloat, width: CGFloat) {
        let start = bounds.minX + (buttons > 0 ? buttons + spacing : 0)
        let width = min(title, max(0, bounds.maxX - start))
        let x = min(max(centre - width / 2, start), bounds.maxX - width)
        return (x, width)
    }
}

/// A view built in its own body: only when SwiftUI shows it, and with what the build reads
/// from an observable model tracked for this view alone (the screen around it doesn't
/// update when only this one's data changes).
struct Deferred<Content: View>: View {
    let build: () -> Content

    var body: some View { build() }
}
