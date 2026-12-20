import ContactsUI
import LinkKit
import SwiftUI
import UIKit

/// The whole app's UI, bound to the model: picks the screen for the model's state, maps the
/// screens' actions to model calls, and handles enrollment links, the scanner, permissions
/// and the app coming to the foreground. The screens themselves take plain values.
public struct LinkRootView: View {
    let model: LinkModel
    let platform: LinkPlatform

    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.openURL) private var openURL

    @State private var size: CGSize = .zero
    @State private var nav = HomeNavigation()
    @State private var missedOnly = false
    @State private var expandedId: String?
    @State private var selectedId: String?
    /// Rows keep their unseen dots while Recents is open: the marker is taken when it opens.
    @State private var shownSeen: Date?
    @State private var recentsWasVisible = false
    @State private var contactsWasVisible = false
    @State private var permissions: LinkPermissions?
    @State private var reviewPermissions = false
    @State private var scanning = false
    @State private var keypadOpen = false
    /// What's typed: typing.drafts, New message and the searches (memory only).
    @State private var typing = Typing()
    @State private var messagesWasVisible = false
    /// iOS's picker for which contacts Link may read (limited access).
    @State private var choosingContacts = false
    @State private var editingFavourites = false
    @State private var addingFavourite = false
    /// Why the keypad's Favourite or Paste didn't work, until the number changes.
    @State private var keypadNote: String?
    /// The contacts' photos, read when an avatar first shows them (memory only).
    @State private var photos: ContactPhotos
    /// "Not now" on Contacts' card: a line in its place from then on.
    @AppStorage("link.contactsNotNow") private var contactsNotNow = false

    public init(model: LinkModel, platform: LinkPlatform) {
        self.model = model
        self.platform = platform
        _photos = State(initialValue: ContactPhotos { [model] id in await model.contactPhoto(id) })
    }

    private var split: Bool { Fold.isSplit(size: size, horizontalSizeClass: sizeClass) }

    public var body: some View {
        whatsappWatched(root)
    }

    private var root: some View {
        ZStack {
            screen
                .accessibilityHidden(model.engine.call != nil)
            if let call = model.engine.call {
                callScreen(call)
                    .accessibilityAddTraits(.isModal)
                    .transition(.move(edge: .bottom))
                    .zIndex(1)
            }
        }
        .animation(.smooth, value: model.engine.call == nil)
        // The call screens are dark in either appearance: a light status bar over them.
        .preferredColorScheme(model.engine.call != nil ? .dark : nil)
        .environment(\.foldSplit, split)
        .environment(\.contactPhotos, photos)
        .tint(LinkColor.primary)
        .onGeometryChange(for: CGSize.self) { $0.size } action: { size = $0 }
        .fullScreenCover(isPresented: $scanning) {
            ScannerScreen(
                onCode: { code in
                    scanning = false
                    model.enrollFromLink(code)
                },
                onFail: {
                    scanning = false
                    model.scanFailed()
                },
                onCancel: { scanning = false }
            )
        }
        .sheet(item: dialogItem) { item in
            dialog(item.dialog)
        }
        .sheet(item: addressItem) { item in
            ServerAddressSheet(
                state: item.state,
                onInput: { model.setAddressInput($0) },
                onUsePrevious: { model.useAddressAgain() },
                onCheck: { model.checkAddress() },
                onSwitch: { model.confirmAddress() },
                onCancel: { model.cancelAddressChange() }
            )
        }
        .sheet(item: pendingEnrollItem) { item in
            ConfirmEnrollLinkSheet(
                host: item.pending.host,
                pinPrefix: item.pending.pinPrefix,
                onCancel: { model.dismissExternalEnroll() },
                onEnroll: { model.confirmExternalEnroll() }
            )
        }
        .onOpenURL { url in openEnrollLink(url) }
        .onChange(of: scenePhase, initial: true) { _, phase in sceneChanged(phase) }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
            if model.credentialsLocked { model.loadCredentials() }
        }
        // The phone locks: Phones' and WhatsApp's access ends (with any QR code), as in the background.
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
            model.phones.lock()
            model.whatsapp.lock()
        }
        .onChange(of: recentsVisible, initial: true) { _, visible in recentsShown(visible) }
        .onChange(of: model.recents.entries) {
            if recentsVisible { model.markRecentsSeen() }
        }
        .onChange(of: model.engine.call?.callId) { keypadOpen = false }
        .onChange(of: model.engine.call != nil) { _, hasCall in
            if hasCall {
                model.dismissDialog()
                model.dismissExternalEnroll()
                model.cancelAddressChange()
            }
        }
        .onChange(of: messagesVisible, initial: true) { _, visible in messagesShown(visible) }
        .onChange(of: contactsVisible, initial: true) { _, visible in contactsShown(visible) }
        // Status reads every 5 s while it shows; the bars in the lists' toolbars every 30 s.
        .onChange(of: statusVisible, initial: true) { _, visible in model.status.setScreenVisible(visible) }
        // Quiet hours read the settings again each time they open.
        .onChange(of: quietHoursVisible, initial: true) { _, visible in
            if visible { model.settings.screenOpened() }
        }
        .onChange(of: barsVisible, initial: true) { _, visible in model.status.setBarsVisible(visible) }
        // Settings reads the Gateway once for its This Pixel row; This Pixel every 5 s.
        .onChange(of: settingsVisible, initial: true) { _, visible in
            if visible { model.pixel.settingsShown() }
        }
        .onChange(of: thisPixelVisible, initial: true) { _, visible in model.pixel.setScreenVisible(visible) }
        .onChange(of: visiblePeer, initial: true) { _, peer in
            model.sms.openPeer = peer
            if let peer { model.sms.markRead(peer: peer) }
        }
        .onChange(of: model.sms.unreadCount) {
            if let peer = visiblePeer { model.sms.markRead(peer: peer) }
        }
        .onChange(of: model.keypadNumber) { keypadNote = nil }
        // A changed address book (or access, or sign-out) may have changed the photos too:
        // every index read after a change is a new revision.
        .onChange(of: model.contactNames.revision) { photos.clear() }
        .onChange(of: split) { _, nowSplit in nav.fold(split: nowSplit) }
        .onChange(of: model.credentials == nil) { _, signedOut in
            if signedOut { forget() }
        }
        .onChange(of: nav.top(split: split)) { previous, current in
            if previous == .phones && current != .phones { model.phones.lock() }
        }
        .onChange(of: model.route, initial: true) { _, route in follow(route) }
        .contactAccessPicker(isPresented: $choosingContacts) { _ in
            model.contactsChanged()
            Task { permissions = await platform.permissions() }
        }
        .sheet(isPresented: $editingFavourites, onDismiss: {
            addingFavourite = false
            typing.addQuery = ""
            model.favourites.dismissError()
        }) {
            favouritesEditor
        }
    }

    /// WhatsApp's watchers, apart from `root` so its chain type-checks in time.
    private func whatsappWatched(_ content: some View) -> some View {
        content
            .onChange(of: visibleChat, initial: true) { old, chatId in
                if let old, old != chatId { model.whatsapp.close(old) }
                if let chatId { model.whatsapp.open(chatId) }
            }
            // Settings › WhatsApp: a QR code never outlives the screen, and leaving the screen
            // ends the phone's check, with a confirmation still asked.
            .onChange(of: whatsappSettingsVisible) { _, visible in
                if !visible { model.whatsapp.cancelLinking() }
            }
            .onChange(of: whatsappSettingsOnTop) { _, onTop in
                if !onTop { model.whatsapp.lock() }
            }
            // A Resume from Messages or a chat belongs to where it was tapped: moving elsewhere
            // ends it, with its check if that is still up.
            .onChange(of: whatsappResumeScope) { model.whatsapp.endResume() }
            // WhatsApp's session ended (unlink, another account, the link lost, this phone
            // disabled): what was typed, searched or opened for it goes too.
            .onChange(of: model.whatsapp.session) { forgetWhatsApp() }
    }

    // MARK: - Which screen

    @ViewBuilder private var screen: some View {
        if model.credentialsLocked {
            LockedScreen()
        } else if let credentials = model.credentials {
            if !model.onboarded || reviewPermissions {
                permissionsScreen(credentials)
            } else {
                home(credentials)
            }
        } else if model.signedOutByServer {
            SignedOutScreen {
                model.acknowledgeServerSignOut()
                model.connectAtHome()
            }
        } else {
            // Attach to the stack, so Back to the code choices doesn't start another search.
            enroll.task { model.discoverIfNew() }
        }
    }

    // MARK: - Enrollment

    private var enroll: some View {
        NavigationStack(path: Binding(
            get: { model.enrollPath },
            set: { path in if path.isEmpty { model.enrollPathCleared() } }
        )) {
            WelcomeScreen(
                deviceName: model.phoneName,
                busy: model.welcomeBusy,
                error: model.welcomeError,
                onConnectAtHome: { model.connectAtHome() },
                onScan: { startScan() },
                onEnterCode: { model.openEnterCode() }
            )
            .toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: EnrollPage.self) { page in
                switch page {
                case .pair:
                    let p = model.pairing
                    PairScreen(
                        state: PairUiState(p),
                        onSearch: { p.search() },
                        onManual: { p.manual($0) },
                        onCheckAgain: { p.checkAgain() },
                        onConnect: { p.connect() },
                        onKeyDiffers: { p.keyDiffers() },
                        onUseCode: { model.useCodeInstead() },
                        onDigit: { p.type($0) },
                        onDelete: { p.deleteDigit() }
                    )
                default:
                    EnterCodeScreen(
                        state: model.enterCode,
                        onAddressChange: { model.setAddress($0) },
                        onCodeChange: { model.setCode($0) },
                        onConnect: { model.connect() },
                        onPinMatches: { model.pinMatches() },
                        onPinDifferent: { model.pinDifferent() }
                    )
                }
            }
        }
    }

    private func startScan() {
        Task {
            switch await Scanner.prepare() {
            case .open: scanning = true
            case .failed(let message?): model.scanFailed(message)
            case .failed(nil): model.scanFailed()
            }
        }
    }

    private func openEnrollLink(_ url: URL) {
        guard url.scheme?.lowercased() == "link", url.host()?.lowercased() == "enroll" else { return }
        // As on Android: a link only enrolls a phone that isn't enrolled, and confirms first.
        guard model.credentials == nil, !model.credentialsLocked else { return }
        scanning = false
        model.acknowledgeServerSignOut()
        model.requestEnrollFromExternalLink(url.absoluteString)
    }

    // MARK: - Permissions

    private func permissionsScreen(_ credentials: Credentials) -> some View {
        PermissionsScreen(
            state: PermissionsUiState(
                permissions: permissions ?? LinkPermissions(microphone: .undetermined, notifications: .undetermined),
                enrolledAs: model.line.device?.name ?? credentials.deviceName,
                pushReady: model.line.device?.push.registered,
                sipChecked: model.line.sipOk
            ),
            onAllow: { item in allow(item) },
            onLater: { finishPermissions() },
            onDone: { finishPermissions() }
        )
    }

    private var permissionsMissing: Bool {
        guard let permissions else { return false }
        return permissions.microphone != .granted || permissions.notifications != .granted
    }

    private func allow(_ item: PermissionItem) {
        Task {
            let current = await platform.permissions()
            switch item {
            case .microphone, .notifications:
                switch item == .microphone ? current.microphone : current.notifications {
                case .denied:
                    platform.openSettings()
                case .undetermined:
                    _ = item == .microphone ? await platform.requestMicrophone() : await platform.requestNotifications()
                case .granted, .limited:
                    break
                }
            case .contacts:
                await changeContacts(current.contacts)
            }
            permissions = await platform.permissions()
        }
    }

    /// Contacts: ask, change the picked contacts (limited access), or open Settings.
    private func changeContacts(_ state: PermissionState) async {
        switch state {
        case .undetermined:
            _ = await platform.requestContacts()
            model.contactsChanged()
        case .limited:
            choosingContacts = true
        case .denied:
            platform.openSettings()
        case .granted:
            break
        }
    }

    private func finishPermissions() {
        model.finishOnboarding()
        reviewPermissions = false
    }

    // MARK: - Home

    private func home(_ credentials: Credentials) -> some View {
        HomeScreen(
            nav: $nav, unseenMissed: model.recents.unseenMissed, unreadMessages: model.sms.unreadCount + model.whatsapp.unreadMessages,
            signal: model.status.bars(at: Date()),
            onSettings: { openSettings() }
        ) {
            contactsScreen
        } recents: {
            recentsScreen(credentials)
        } keypad: {
            keypadScreen
        } messages: {
            messagesScreen
        } destination: { route in
            destination(route, credentials)
        }
    }

    @ViewBuilder private func destination(_ route: HomeRoute, _ credentials: Credentials) -> some View {
        switch route {
        case .person(let ref): personScreen(ref)
        case .history(let ref): historyScreen(ref)
        case .conversation(let peer): conversationScreen(peer)
        case .newMessage: newMessageScreen
        case .settings: settingsScreen(credentials)
        case .status: statusScreen
        case .quietHours: quietHoursScreen
        case .phones: phonesScreen
        case .vocabulary: vocabularyScreen
        case .thisPixel: thisPixelScreen
        case .linkAI: linkAIScreen
        case .transcript(let callId): transcriptScreen(callId)
        case .assistantCall(let callId): assistantCallScreen(callId)
        case .whatsappChat(let chatId): whatsappChatScreen(chatId)
        case .whatsappNew: whatsappNewScreen
        case .whatsappSettings: whatsappSettingsScreen
        case .settingsPage(let page): settingsPageScreen(page, credentials)
        }
    }

    private var calendar: RecentsCalendar { RecentsCalendar(timeZone: .current, today: Date()) }

    /// A number from anywhere (a contact's `+31 (0)6…`, the keypad) as a conversation's
    /// peer: E.164; nil when it can't be texted.
    private func peer(_ raw: String) -> String? {
        if case .allowed(let e164) = NumberRules.normalizeOutbound(ContactNumber.dialable(raw)) { return e164 }
        return nil
    }

    private func copy(_ number: String) {
        UIPasteboard.general.string = PhoneFormat.toNational(ContactNumber.dialable(number))
    }

    /// The gear: Settings' directory, and unfolded its first page beside it (Quiet hours).
    private func openSettings() {
        if split {
            let pages = model.credentials.map { settingsState($0).pages(status: model.status.available) } ?? []
            if let first = SettingsDirectory.firstPage(pages) {
                nav.openSetting(HomeRoute(first), split: true)
            } else {
                nav.detail = [.settings]
            }
        } else {
            nav.push(.settings, split: false)
        }
    }

    /// The keypad's Quiet hours chip: Quiet hours over Settings, so Back leads to the rest.
    private func openQuietHours() {
        nav.show(.settings, split: split)
        nav.openSetting(.quietHours, split: split)
    }

    private func message(_ raw: String) {
        guard let peer = peer(raw) else { return }
        nav.push(.conversation(peer), split: split)
    }

    // MARK: Contacts

    private var contactsAccess: ContactsAccess {
        switch permissions?.contacts {
        case .granted?, nil: .all
        case .limited?: .limited
        case .denied?, .undetermined?: contactsNotNow ? .later : .ask
        }
    }

    private var contactsScreen: some View {
        let access = contactsAccess
        let canRead = access == .all || access == .limited
        let names = model.contactNames
        var selected: String?
        if split, case .person(.contact(let id))? = nav.detail.first { selected = id }
        return ContactsScreen(
            state: ContactsUiState(
                access: access,
                loading: canRead && (permissions == nil || !model.contactsIndexed),
                people: canRead ? names.people : [],
                index: canRead ? names.sections : [],
                favourites: model.favouriteTiles,
                favouritesEditable: model.favouritesEditable,
                favouritesOffline: model.favourites.offline,
                line: model.line.status,
                query: typing.contactsQuery,
                results: typing.contactsQuery.allSatisfy(\.isWhitespace) ? [] : model.search(typing.contactsQuery),
                selectedId: selected
            ),
            onQuery: { typing.contactsQuery = $0 },
            onPerson: { nav.show(.person($0), split: split) },
            onCall: { place($0, fromKeypad: false) },
            onMessage: { message($0) },
            onEditFavourites: { editingFavourites = true },
            onRemoveFavourite: { model.favourites.change(.remove($0)) },
            onAllow: {
                Task {
                    await changeContacts(await platform.permissions().contacts)
                    permissions = await platform.permissions()
                }
            },
            onNotNow: { contactsNotNow = true },
            onChooseMore: { choosingContacts = true },
            onSettings: { openSettings() },
            onRefresh: { [model] in
                await model.favourites.reload()
                await MainActor.run { model.contactsChanged() }
            }
        )
    }

    private var contactsVisible: Bool {
        homeVisible && (split ? nav.list == .contacts && !nav.settingsOpen(split: true) : nav.tab == .contacts)
    }

    /// Opening Contacts reads the favourites again.
    private func contactsShown(_ visible: Bool) {
        if visible && !contactsWasVisible {
            Task { await model.favourites.reload() }
        }
        contactsWasVisible = visible
    }

    // MARK: Favourites

    private var favouritesEditor: some View {
        NavigationStack {
            EditFavouritesScreen(
                state: EditFavouritesUiState(tiles: model.favouriteTiles, editable: model.favouritesEditable, error: model.favourites.error),
                onMove: { from, to in
                    if let change = FavouritesRules.move(model.favourites.numbers, fromOffsets: from, toOffset: to) {
                        model.favourites.change(change)
                    }
                },
                onDelete: { offsets in
                    let numbers = offsets.compactMap { model.favourites.numbers.indices.contains($0) ? model.favourites.numbers[$0] : nil }
                    for number in numbers { model.favourites.change(.remove(number)) }
                },
                onAdd: { addingFavourite = true },
                onDone: { editingFavourites = false },
                onDismissError: { model.favourites.dismissError() }
            )
            .navigationDestination(isPresented: $addingFavourite) {
                AddFavouriteScreen(
                    state: addFavouriteState,
                    onQuery: { typing.addQuery = $0 },
                    onToggle: { model.toggleFavourite($0) },
                    onDismissError: { model.favourites.dismissError() }
                )
            }
        }
        .tint(LinkColor.primary)
        .environment(\.foldSplit, false)
    }

    private var addFavouriteState: AddFavouriteUiState {
        let names = model.contactNames
        let query = typing.addQuery
        let q = SearchQuery(query)
        let searching = !q.isBlank
        let suggested = model.suggestedFavourites()
            .map { AddFavouriteRow.suggestion($0, names: names) }
            .filter { q.matches(name: $0.name, number: $0.number) }
        let contacts = AddFavouriteRules.contacts(query, names: names)
            .map { AddFavouriteRow.contact($0, favourite: model.favourites.contains($0.dialable)) }
        var typed: AddFavouriteRow?
        if searching, case .allowed(let e164) = NumberRules.normalizeOutbound(ContactNumber.dialable(query)),
           !contacts.contains(where: { ContactNumber.key($0.number) == ContactNumber.key(e164) }),
           !suggested.contains(where: { ContactNumber.key($0.number) == ContactNumber.key(e164) }) {
            typed = AddFavouriteRow(number: e164, detail: PhoneFormat.kindLabel(e164) ?? "Number", favourite: model.favourites.contains(e164))
        }
        return AddFavouriteUiState(
            query: query, suggested: suggested, contacts: contacts, typed: typed, editable: model.favouritesEditable,
            error: model.favourites.error
        )
    }

    // MARK: Person page

    @ViewBuilder private func personScreen(_ ref: PersonRef) -> some View {
        if let info = model.person(ref, calendar: calendar) {
            PersonScreen(
                state: PersonUiState(info: info, favouritesEditable: model.favouritesEditable, favouriteError: model.favourites.error),
                onCall: { place($0, fromKeypad: false) },
                onMessage: { message($0) },
                onFavourite: { model.toggleFavourite($0) },
                onCopy: { copy($0) },
                onEdit: { id in
                    Task {
                        await platform.editContact(id: id)
                        model.contactsChanged()
                    }
                },
                onCreate: { number in
                    Task {
                        await platform.createContact(number: PhoneFormat.format(KeypadText.input(number)))
                        model.contactsChanged()
                    }
                },
                onAddToExisting: { number in
                    Task {
                        await platform.addToContact(number: PhoneFormat.format(KeypadText.input(number)))
                        model.contactsChanged()
                    }
                },
                onUsePhoneApp: { number in
                    let digits = ContactNumber.dialable(number).filter { $0.isASCII && ($0.isNumber || $0 == "+") }
                    if let url = URL(string: "tel:\(digits)") { openURL(url) }
                },
                onShowAll: { nav.push(.history(info.ref), split: split) },
                onDismissError: { model.favourites.dismissError() },
                onTranscript: { nav.push(.transcript($0), split: split) }
            )
        } else {
            PersonGoneScreen()
        }
    }

    @ViewBuilder private func historyScreen(_ ref: PersonRef) -> some View {
        if let info = model.person(ref, calendar: calendar) {
            PersonHistoryScreen(title: info.title, items: info.timeline, onTranscript: { nav.push(.transcript($0), split: split) })
        } else {
            PersonGoneScreen()
        }
    }

    // MARK: Keypad

    private var keypadScreen: some View {
        let number = model.keypadNumber
        return KeypadScreen(
            state: KeypadState(
                input: number,
                status: model.line.status,
                refusal: model.keypadError ?? keypadNote,
                permissionsMissing: permissionsMissing,
                contact: model.contactNames.match(number),
                suggestions: model.keypadSuggestions(number),
                favourite: model.favourites.contains(number),
                favouritesEditable: model.favouritesEditable,
                quietHours: model.settings.quietHoursActive,
                transcribe: model.keypadTranscribeShown
            ),
            onKey: { key in
                model.setKeypad(String((model.keypadNumber + String(key)).prefix(KeypadText.maxInput)))
                selectedId = nil
            },
            onBackspace: {
                model.setKeypad(String(model.keypadNumber.dropLast()))
                selectedId = nil
            },
            onClear: {
                model.setKeypad("")
                selectedId = nil
            },
            onCall: { place(model.keypadNumber, fromKeypad: true) },
            onUsePhoneApp: { usePhoneApp() },
            onPaste: { paste($0) },
            onFixPermissions: { reviewPermissions = true },
            onContacts: { pickForKeypad() },
            // Only on an empty keypad (`KeypadScreen.holdOne`): nothing typed to clear. A call
            // from the keypad, so with its Transcribe choice (`LinkModel.callVoicemail`).
            onVoicemail: { placeVoicemail() },
            onSuggestion: { result in
                model.setKeypad(KeypadText.input(result.dialable))
                selectedId = nil
            },
            // A suggestion stands for what's typed: the keypad empties as after its own Call.
            onCallSuggestion: { place($0.dialable, fromKeypad: true) },
            onMessage: {
                if let peer = peer(model.keypadNumber) { nav.openConversation(peer, split: split) }
            },
            onAddContact: {
                let number = PhoneFormat.format(model.keypadNumber)
                Task {
                    await platform.createContact(number: number)
                    model.contactsChanged()
                }
            },
            onFavourite: { keypadNote = model.toggleFavourite(model.keypadNumber) },
            onStatus: { openSettings() },
            onQuietHours: { openQuietHours() },
            onTranscribe: { model.setKeypadTranscribe($0) }
        )
    }

    // MARK: Recents

    private func recentsScreen(_ credentials: Credentials) -> some View {
        RecentsScreen(
            state: recentsState(credentials),
            onFilter: { missedOnly = $0 },
            onRow: { row in rowTapped(row) },
            onCallBack: { row in
                if let number = row.callBack { place(number, fromKeypad: false) }
            },
            onCopy: { row in
                if let number = row.callBack { copy(number) }
            },
            onInfo: { row in
                if let number = row.callBack { nav.show(.person(PersonRules.ref(for: number, names: model.contactNames)), split: split) }
            },
            onMessage: { row in
                if let number = row.callBack { message(number) }
            },
            onFavourite: { row in
                if let number = row.callBack { model.toggleFavourite(number) }
            },
            onDelete: { row in deleteRow(row) },
            onTranscript: { openTranscript($0) },
            onQuery: {
                typing.recentsQuery = $0
                model.conversationSearch.setQuery($0)
            },
            onSettings: { openSettings() },
            onRefresh: { [model] in await model.refreshRecents() },
            onAssistantCall: {
                if let id = model.assistantCall?.callId { openAssistantCall(id) }
            },
            onMoreConversations: { model.conversationSearch.loadMore() },
            onRetryConversations: { model.conversationSearch.retry() }
        )
    }

    private func recentsState(_ credentials: Credentials) -> RecentsUiState {
        let recents = model.recents
        return RecentsUiState(
            sections: model.recentsSections(
                selfDeviceId: credentials.deviceId, seenUpTo: shownSeen, calendar: calendar, missedOnly: missedOnly, query: typing.recentsQuery
            ),
            missedOnly: missedOnly,
            unseenMissed: RecentsRules.unseenCount(recents.entries, seenUpTo: shownSeen),
            loading: !recents.loaded && recents.entries.isEmpty,
            offline: recents.offline,
            expandedId: split ? nil : expandedId,
            selectedId: split ? selectedId : nil,
            line: model.line.status,
            query: typing.recentsQuery,
            favouriteKeys: model.favourites.keys,
            favouritesEditable: model.favouritesEditable,
            assistantCall: model.assistantCall?.text,
            assistantCallSpam: model.assistantCall?.suspectedSpam == true,
            conversations: conversationsState(credentials)
        )
    }

    /// Recents' Conversations section: what Link found in what was said, while something is typed.
    private func conversationsState(_ credentials: Credentials) -> ConversationResultsUiState? {
        let search = model.conversationSearch
        guard search.active else { return nil }
        let rows = search.results
            .filter { !model.deletions.hides(call: $0.callId) }
            .map { RecentsRules.row($0, selfDeviceId: credentials.deviceId, seenUpTo: nil, calendar: calendar, names: model.contactNames) }
        return ConversationResultsUiState(
            query: search.query, rows: rows, searching: search.searching, loadingMore: search.loadingMore,
            canLoadMore: search.nextBefore != nil, error: search.error, tooLong: search.tooLong, answered: search.answered
        )
    }

    private func settingsState(_ credentials: Credentials) -> SettingsUiState {
        let line = model.line
        var state = SettingsUiState(
            deviceName: line.device?.name ?? credentials.deviceName,
            deviceId: credentials.deviceId,
            enrolledOn: SettingsText.enrolledOn(line.device?.createdAt ?? credentials.enrolledAt),
            serverHost: credentials.host,
            serverKind: ServerAddress.kind(of: credentials.apiBase).label,
            reachable: line.reachable,
            pushRegistered: line.device?.push.registered,
            alertsRegistered: line.device?.push.alertRegistered,
            contacts: permissions?.contacts ?? .undetermined,
            sipLine: SettingsText.sipLine(checkedAt: line.sipCheckedAt, ok: line.sipOk),
            sipOk: line.sipOk ?? (line.sipCheckedAt != nil ? true : nil),
            checking: model.checking || line.checking,
            paused: line.disabled,
            pinMismatch: line.pinMismatch,
            quietHours: model.settings.quietHours.map(SettingsRules.summary),
            batteryCare: model.settings.shownBatteryCare.map {
                BatteryCareUiState(care: $0, saving: model.settings.saving, error: model.settings.batteryCareError)
            },
            transcripts: model.settings.shownTranscripts.map {
                TranscriptsUiState(
                    transcripts: $0, saving: model.settings.saving, sending: model.settings.pendingTranscripts != nil,
                    error: model.settings.transcriptsError,
                    vocabulary: model.vocabulary.notFound
                        ? nil : VocabularyRules.summary(model.vocabulary.version == nil ? nil : model.vocabulary.terms.count)
                )
            },
            receptionist: model.settings.shownReceptionist.map {
                ReceptionistUiState(
                    receptionist: $0, saving: model.settings.saving, sending: model.settings.pendingReceptionist != nil,
                    error: model.settings.receptionistError, declineToAssistant: model.declineToAssistant
                )
            },
            phones: model.phones.notFound ? nil : PhonesRowState(checking: model.phones.checking, message: model.phones.lockMessage),
            pixel: model.pixel.shown.map {
                let summary = PixelRules.summary($0, pixelFresh: model.pixel.pixelFresh)
                return PixelRowState(summary: summary.text, attention: summary.attention)
            },
            linkAI: linkAIRow,
            whatsapp: model.whatsapp.shown ? WhatsAppRowState(model.whatsapp.connection) : nil,
            whatsappReplies: model.whatsapp.shown ? model.whatsapp.smartReplies : nil,
            version: Self.version
        )
        state.whatsappRepliesAskAgain = model.whatsapp.repliesAskAgain
        return state
    }

    private static func isSpam(_ change: SettingsChange?) -> Bool {
        if case .receptionist(.spamToAssistant)? = change { return true }
        return false
    }

    /// Settings' Link AI row: shown once Link has the `ai` group or the status; nil on an older Link.
    private var linkAIRow: LinkAIRowState? {
        let ai = model.settings.ai
        let status = model.aiStatus.status
        guard ai != nil || status != nil else { return nil }
        return LinkAIRowState(status: status, settings: ai)
    }

    /// Settings › Link AI: the status read each time it opens, the settings as Link has them.
    private var linkAIScreen: some View {
        let s = model.settings
        let status = model.aiStatus
        let state = LinkAIUiState(
            settings: s.shownAI, status: status.status, statusNotFound: status.notFound, statusFailed: status.failed,
            saving: s.saving, sending: s.pendingAI != nil || Self.isSpam(s.pendingChange),
            // The spam switch here is the Assistant's: its error shows here too.
            error: s.aiError ?? (Self.isSpam(s.lastChange) ? s.receptionistError : nil),
            favourites: Set(model.favourites.numbers),
            names: Dictionary((s.shownAI?.knownNumbers ?? []).compactMap { n in model.contactNames.match(n).map { (n, $0.name) } }, uniquingKeysWith: { a, _ in a }),
            spamToAssistant: s.shownReceptionist?.spamToAssistant
        )
        return LinkAIScreen(
            state: state,
            onChange: { s.change($0) },
            onSpam: { s.change(ReceptionistChange.spamToAssistant($0)) },
            onPickNumber: { [platform] in await platform.pickPhoneNumber() },
            onRetryStatus: { status.reloadSoon() }
        )
        .onAppear {
            status.reloadSoon()
            s.reloadSoon()
        }
    }

    /// What Settings' directory and pages do. The directory's links open in its place (folded
    /// over it, unfolded beside it); a page's own links (Vocabulary, This Pixel) over the page.
    private var settingsActions: SettingsActions {
        var a = SettingsActions()
        a.onCheckConnection = { model.checkConnection() }
        a.onLicences = { model.dialog = .licences }
        a.onSignOut = { model.askSignOut() }
        a.onContacts = {
            Task {
                await changeContacts(await platform.permissions().contacts)
                permissions = await platform.permissions()
                // Turned on here: Contacts' card and its "Not now" line are done with.
                if permissions?.contacts == .granted || permissions?.contacts == .limited { contactsNotNow = false }
            }
        }
        a.onChangeAddress = { model.openAddressChange() }
        a.onStatus = model.status.available ? { nav.openSetting(.status, split: split) } : nil
        a.onQuietHours = { nav.openSetting(.quietHours, split: split) }
        a.onBatteryCare = { model.settings.change($0) }
        a.onTranscripts = { model.settings.changeTranscripts($0) }
        a.onReceptionist = { model.settings.change($0) }
        a.onDeclineToAssistant = { model.setDeclineToAssistant($0) }
        a.onPhones = { openPhones() }
        a.onVocabulary = { nav.push(.vocabulary, split: split) }
        a.onThisPixel = { nav.push(.thisPixel, split: split) }
        a.onLinkAI = { nav.openSetting(.linkAI, split: split) }
        a.onWhatsApp = { nav.openSetting(.whatsappSettings, split: split) }
        a.onWhatsAppReplies = { model.whatsapp.setSmartReplies($0) }
        a.onPage = { nav.openSetting(.settingsPage($0), split: split) }
        return a
    }

    /// Settings' directory: unfolded with the page open beside it picked.
    private func settingsScreen(_ credentials: Credentials) -> some View {
        SettingsScreen(
            state: settingsState(credentials),
            actions: settingsActions,
            selected: split ? nav.selectedSetting.flatMap(SettingsPage.init(route:)) : nil
        )
        .onAppear {
            if model.vocabulary.version == nil { model.vocabulary.reloadSoon() }
            if !model.aiStatus.notFound { model.aiStatus.reloadSoon() }
        }
    }

    /// One of Settings' own pages.
    private func settingsPageScreen(_ page: SettingsPage, _ credentials: Credentials) -> some View {
        SettingsPageScreen(page: page, state: settingsState(credentials), actions: settingsActions)
            .onAppear {
                if page == .transcripts, model.vocabulary.version == nil { model.vocabulary.reloadSoon() }
                if page == .pixel { model.pixel.settingsShown() }
            }
    }

    /// Settings › Transcripts › Vocabulary: read again each time it opens (another phone may
    /// have changed it); held in memory only.
    private var vocabularyScreen: some View {
        let v = model.vocabulary
        return VocabularyScreen(
            state: VocabularyUiState(
                terms: v.terms, editable: v.editable, loading: v.loading, saving: v.saving, offline: v.offline, notFound: v.notFound,
                error: v.error
            ),
            onAdd: { v.change(.add($0)) },
            onRemove: { v.change(.remove($0)) },
            onRetry: { v.reloadSoon() }
        )
        .onAppear { v.reloadSoon() }
    }

    // MARK: Transcripts

    /// A call's transcript from Recents: over the list folded, on the right unfolded (with
    /// its row picked).
    private func openTranscript(_ callId: String) {
        if split {
            if let row = model.recents.entries.first(where: { $0.callId == callId }) { selectedId = row.callId }
            nav.show(.transcript(callId), split: true)
        } else {
            nav.push(.transcript(callId), split: false)
        }
    }

    /// The call's detail: who and when from its history entry, then Link's transcript, read
    /// while the screen shows and dropped from memory when it goes.
    private func transcriptScreen(_ callId: String) -> some View {
        let t = model.transcript
        let entry = model.recents.entries.first { $0.callId == callId } ?? model.conversationSearch.entry(callId)
        let row = entry.map { RecentsRules.row($0, selfDeviceId: model.credentials?.deviceId, seenUpTo: nil, calendar: calendar, names: model.contactNames) }
        let remote = entry.map { TranscriptRules.remoteName($0, names: model.contactNames) } ?? TranscriptRules.otherPerson
        let shown = t.callId == callId ? t.transcript : nil
        let editable = shown?.canEdit == true
        let vocabulary = model.vocabulary
        // Only a contact's name is offered, only once the vocabulary is known, and it goes to
        // Link only when the owner taps Add.
        let caller = entry?.remote.shownNumber.flatMap { model.contactNames.match($0)?.name }
            .flatMap { name in
                editable && vocabulary.editable && !vocabulary.contains(name) && VocabularyRules.refusal(name) == nil ? VocabularyRules.clean(name) : nil
            }
        let state = TranscriptUiState(
            title: row?.title ?? TranscriptRules.title,
            subtitle: row.map { RecentRowView.capitalizedFirst($0.detail) },
            phase: t.callId == callId ? t.phase : .loading,
            summary: shown?.stateValue == .ready ? shown?.summary.flatMap { $0.isEmpty ? nil : $0 } : nil,
            turns: shown?.stateValue == .ready ? shown.map { TranscriptRules.turns($0, remoteName: remote) } ?? [] : [],
            refreshing: t.callId == callId && t.refreshing,
            assistant: entry?.assistant.map(AssistantDetail.init),
            editable: editable,
            summaryUpdating: shown?.summaryUpdating == true,
            saving: t.callId == callId && t.saving,
            callerSpelling: caller,
            followUp: entry.map { e in
                FollowUpUiState(
                    caller: row?.title ?? TranscriptRules.otherPerson,
                    callBack: FollowUpRules.suggestedCallBack(e),
                    when: row.map { RecentRowView.capitalizedFirst($0.detail) }
                )
            }
        )
        return TranscriptScreen(
            state: state,
            onRetry: { model.transcript.retry() },
            onCopy: { PrivateCopy.copy($0) },
            onCallBack: { place($0, fromKeypad: false) },
            onEdit: { await model.transcript.edit($0) },
            onRegenerate: { await model.transcript.regenerate() },
            onAddSpelling: { await vocabulary.add($0) },
            onFollowUp: { [platform] in await platform.saveFollowUp($0) }
        )
        .onAppear {
            model.transcript.open(callId)
            if vocabulary.version == nil && !vocabulary.notFound { vocabulary.reloadSoon() }
        }
        .onDisappear { model.transcript.close(callId) }
    }

    // MARK: The call the assistant has

    /// Its view from Recents' bar: over the list folded, on the right unfolded.
    private func openAssistantCall(_ callId: String) {
        if split {
            nav.show(.assistantCall(callId), split: true)
        } else {
            nav.push(.assistantCall(callId), split: false)
        }
    }

    /// What is said with the assistant, live, and Pick up; read while the screen shows and
    /// dropped from memory when it goes. Once the call is over its detail takes the place.
    private func assistantCallScreen(_ callId: String) -> some View {
        let live = model.live
        let open = live.callId == callId
        let caller = open ? model.liveCaller : nil
        let who = caller?.who ?? ReceptionistRules.caller
        let numberLine: String? = if let caller, let number = caller.number, let contact = caller.contact {
            [PhoneFormat.display(number), contact.label].compactMap { $0 }.joined(separator: " · ")
        } else {
            nil
        }
        let phase = open ? live.phase : .loading
        let state = AssistantCallUiState(
            who: who,
            numberLine: numberLine,
            phase: phase,
            turns: open ? LiveTranscriptRules.turns(live.segments, remoteName: who) : [],
            transcriptMissing: open && live.transcriptMissing,
            canPickUp: open && model.canPickUp,
            pickupError: open ? live.pickupError : nil,
            pickUpOffered: open && model.pickUpOffered,
            suspectedSpam: caller?.suspectedSpam == true
        )
        return AssistantCallScreen(state: state, onPickUp: { pickUp() })
            .onAppear { model.openAssistantCall(callId) }
            .onDisappear { model.live.close(callId) }
            .onChange(of: phase) { _, now in
                if now == .ended { nav.replace(.assistantCall(callId), with: .transcript(callId)) }
            }
    }

    /// Pick up asks for the microphone first if iOS never asked, as Answer does.
    private func pickUp() {
        guard platform.microphonePermission() == .undetermined else {
            model.pickUp()
            return
        }
        Task {
            _ = await platform.requestMicrophone()
            model.pickUp()
        }
    }

    /// Settings › Phones: the phone's own check first; Phones opens only when it passed.
    private func openPhones() {
        let origin = nav
        Task {
            await model.phones.unlock()
            // The check and the following reload can outlast the directory or its selection.
            guard model.phones.unlocked, nav.top(split: split) != .phones else { return }
            if !nav.openUnlockedPhones(from: origin, split: split) { model.phones.lock() }
        }
    }

    /// Phones: Link's list once the check passed. The code's sheet is covered whenever Link
    /// isn't in front, so the app switcher's picture never shows it.
    private var phonesScreen: some View {
        let p = model.phones
        return PhonesScreen(
            state: PhonesUiState(
                unlocked: p.unlocked, checking: p.checking, lockMessage: p.lockMessage,
                phones: p.phones?.map { PhoneRow($0, now: Date()) }, notFound: p.notFound, loadError: p.loadError, busy: p.busy,
                error: p.error, code: p.code.map { EnrollmentCodeUiState($0, expiresAt: p.codeExpiresAt) }, makingCode: p.makingCode, codeError: p.codeError,
                serverKey: model.credentials?.pin, pin: p.pin, pinChange: p.pinChange
            ),
            hidden: scenePhase != .active,
            onUnlock: { Task { await p.unlock() } },
            onRename: { p.rename($0, to: $1) },
            onEnabled: { p.setEnabled($0, $1) },
            onRemove: { p.remove($0) },
            onMakeCode: { p.makeCode(name: $0) },
            onCloseCode: { p.closeCode() },
            onDismissError: { p.dismissError() },
            onPin: { p.startPinChange() },
            onPinDigit: { p.pinType($0) },
            onPinDelete: { p.pinDelete() },
            onClosePin: { p.closePinChange() }
        )
        .refreshable { await p.reload() }
    }

    /// Quiet hours: Link's settings, with the change on its way shown at once.
    private var quietHoursScreen: some View {
        let s = model.settings
        return QuietHoursScreen(
            state: QuietHoursUiState(
                settings: s.quietHours == nil ? nil : s.settings, shown: s.shown, saving: s.saving, pending: s.pending,
                error: s.quietHoursError ?? s.loadError, notFound: s.notFound,
                // The assistant's own switch, here too while it answers calls.
                assistantAnswers: s.shownReceptionist.flatMap { $0.enabled ? $0.duringQuietHours : nil },
                favouritesRing: s.shownAI?.favouritesBreakQuiet
            ),
            check: { s.check($0)?.message },
            onChange: { s.change($0) },
            onAssistant: { s.change(ReceptionistChange.duringQuietHours($0)) },
            onFavourites: { s.change(AIChange.favouritesBreakQuiet($0)) }
        )
    }

    /// Quiet hours are in front.
    private var quietHoursVisible: Bool {
        homeVisible && nav.top(split: split) == .quietHours
    }

    /// Status: Link's last answer, on Link's clock. Its own `TimelineView` keeps "not
    /// current" and the strip moving between answers.
    private var statusScreen: some View {
        TimelineView(.periodic(from: .now, by: 5)) { context in
            let s = model.status
            StatusScreen(state: StatusUiState(
                status: s.status, notFound: s.notFound, unreachable: s.unreachable, paused: s.paused,
                stale: s.stale(at: context.date), answeredAt: s.answeredAt.map(s.serverNow), serverNow: s.serverNow(context.date)
            ))
        }
    }

    /// Settings › Gateway › This Pixel: Link's last answer, on Link's clock, with the change on
    /// its way made on it. Its own `TimelineView` keeps the report's age and "not current" moving
    /// between answers.
    private var thisPixelScreen: some View {
        TimelineView(.periodic(from: .now, by: 5)) { context in
            let p = model.pixel
            ThisPixelScreen(
                state: ThisPixelUiState(
                    status: p.status, shown: p.shown, saving: p.saving, pending: p.pendingChange, error: p.error,
                    notFound: p.notFound, unreachable: p.unreachable, paused: p.paused, stale: p.stale(at: context.date),
                    sinceAnswer: p.answeredAt.map { context.date.timeIntervalSince($0) } ?? 0,
                    answeredAt: p.answeredAt.map(p.serverNow), serverNow: p.serverNow(context.date)
                ),
                onChange: { p.change($0) }
            )
        }
    }

    /// This Pixel is in front.
    private var thisPixelVisible: Bool {
        homeVisible && nav.top(split: split) == .thisPixel
    }

    /// Settings is in front.
    private var settingsVisible: Bool {
        homeVisible && nav.settingsDirectoryVisible(split: split)
    }

    /// Status is in front.
    private var statusVisible: Bool {
        homeVisible && nav.top(split: split) == .status
    }

    /// A list with the signal bars in its toolbar is on screen: unfolded always, folded a
    /// list tab with nothing over it.
    private var barsVisible: Bool {
        homeVisible && (split ? !nav.settingsOpen(split: true) : nav.tab != .keypad && nav.path(nav.tab).isEmpty)
    }

    /// "0.1.0 (1)", from the app's Info.plist.
    static var version: String {
        let info = Bundle.main.infoDictionary
        let name = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String
        return build.map { "\(name) (\($0))" } ?? name
    }

    /// The home is on screen, no call or permissions step over it.
    private var homeVisible: Bool {
        scenePhase == .active && model.credentials != nil && model.onboarded && !reviewPermissions && model.engine.call == nil
    }

    /// Recents' list is on screen: the left pane unfolded, the tab folded.
    private var recentsVisible: Bool {
        homeVisible && nav.recentsVisible(split: split)
    }

    private func recentsShown(_ visible: Bool) {
        if visible {
            if !recentsWasVisible {
                shownSeen = model.recents.seenUpTo
                Task { await model.refreshRecents() }
            }
            model.markRecentsSeen()
        }
        recentsWasVisible = visible
    }

    /// Folded a row opens and closes; unfolded it's picked and its number goes on the keypad
    /// on the right.
    private func rowTapped(_ row: RecentRow) {
        if split {
            selectedId = row.callId
            if let number = row.callBack { model.setKeypad(KeypadText.input(number)) }
            nav.detail = []
        } else {
            expandedId = expandedId == row.callId ? nil : row.callId
        }
    }

    /// A row's swipe: its calls go, and so does what showed it (the row's details, its pick
    /// and, unfolded, the person opened from it on the right).
    private func deleteRow(_ row: RecentRow) {
        let ids = row.callIds
        model.deleteCalls(ids)
        if let id = expandedId, ids.contains(id) { expandedId = nil }
        if let id = selectedId, ids.contains(id) { selectedId = nil }
        if split, let number = row.callBack, case .person(let ref)? = nav.detail.first,
           ref == PersonRules.ref(for: number, names: model.contactNames) {
            nav.detail = []
        }
        if split, case .transcript(let id)? = nav.detail.first, ids.contains(id) { nav.detail = [] }
    }

    /// Asks for the microphone first if iOS never asked, then places the call. A refusal puts
    /// the number on the keypad with the reason under it.
    private func place(_ raw: String, fromKeypad: Bool) {
        withMicrophone { placed(raw, clearKeypad: fromKeypad) { model.call(raw, fromKeypad: fromKeypad) } }
    }

    /// Holding 1 on the empty keypad: Odido's voicemail, with the keypad's Transcribe choice.
    /// Nothing typed to clear.
    private func placeVoicemail() {
        withMicrophone { placed(NumberRules.voicemail, clearKeypad: false) { model.callVoicemail() } }
    }

    /// Runs `then` once iOS has asked for the microphone: at once when it already did (nearly
    /// always), so the call is placed in this tap.
    private func withMicrophone(_ then: @escaping @MainActor () -> Void) {
        guard platform.microphonePermission() == .undetermined else {
            then()
            return
        }
        Task {
            _ = await platform.requestMicrophone()
            then()
        }
    }

    /// Places the call with `call`, then shows a refusal under the number on the keypad, or
    /// clears what was open (and what was typed, with `clearKeypad`).
    private func placed(_ raw: String, clearKeypad: Bool, _ call: () -> Void) {
        call()
        if model.keypadError != nil {
            model.keypadNumber = KeypadText.input(ContactNumber.dialable(raw))
            nav.showKeypad(split: split)
        } else {
            if clearKeypad { model.setKeypad("") }
            selectedId = nil
            expandedId = nil
        }
    }

    private func usePhoneApp() {
        let digits = model.keypadNumber.filter { $0.isASCII && ($0.isNumber || $0 == "+") }
        if let url = URL(string: "tel:\(digits)") { openURL(url) }
    }

    /// Paste on the keypad: the first number in the copied text, cleaned as both apps do
    /// (`PasteRules`), goes on the keypad as if typed; the call button's rules judge it.
    private func paste(_ text: String?) {
        guard let number = text.flatMap(PasteRules.number) else {
            keypadNote = KeypadText.noNumberToPaste
            return
        }
        model.setKeypad(String(number.prefix(KeypadText.maxInput)))
        selectedId = nil
        keypadNote = nil
    }

    /// The contact picker fills the keypad; the number rules then judge it as if typed.
    private func pickForKeypad() {
        Task {
            guard let picked = await platform.pickPhoneNumber() else { return }
            let number = KeypadText.input(ContactNumber.dialable(picked))
            if !number.isEmpty {
                model.setKeypad(number)
                selectedId = nil
            }
        }
    }

    // MARK: - Messages

    private var smsCalendar: SMSCalendar { SMSCalendar(timeZone: .current, today: Date()) }

    private var messagesScreen: some View {
        let sms = model.sms
        let wa = model.whatsapp
        let names = model.contactNames
        let query = typing.messagesQuery
        let words = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let lanes = wa.shown
        var selected: String?
        var selectedChat: String?
        if split, case .conversation(let peer)? = nav.detail.first { selected = peer }
        if split, case .whatsappChat(let chatId)? = nav.detail.first { selectedChat = chatId }
        // With WhatsApp, search finds words in the texts too, as it does in WhatsApp's lane.
        let bodies: Set<String> = lanes && !words.isEmpty
            ? Set(sms.entries.values.filter { $0.message.body.localizedCaseInsensitiveContains(words) }.map(\.message.peer)) : []
        let rows = sms.conversations(calendar: smsCalendar, names: names)
            .filter { ContactSearch.find(query, name: $0.title, number: $0.peer) || bodies.contains($0.peer) }
        let lane = typing.messagesLane
        return MessagesScreen(
            state: MessagesUiState(
                rows: rows,
                banner: sms.banner,
                offline: sms.offline,
                loading: !sms.loaded && sms.entries.isEmpty,
                selectedPeer: selected,
                line: model.line.status,
                query: query,
                favouriteKeys: model.favourites.keys,
                favouritesEditable: model.favouritesEditable,
                whatsapp: lanes
                    ? WhatsAppLaneUiState(
                        lane: lane,
                        rows: lane == .whatsapp && words.isEmpty ? wa.rows(names: names, calendar: smsCalendar) : [],
                        connection: wa.connection,
                        unread: wa.unreadMessages,
                        textsUnread: sms.unreadCount,
                        loading: wa.canRead && !wa.chatsLoaded,
                        selectedChat: selectedChat,
                        searchRows: words.isEmpty ? [] : wa.searchRows(names: names, calendar: smsCalendar),
                        searching: !words.isEmpty && wa.searching,
                        moreChats: wa.chatsNextBefore != nil,
                        unusable: wa.unusable,
                        resuming: wa.resuming,
                        resumeNote: wa.resumeNote
                    ) : nil
            ),
            onRow: { peer in nav.show(.conversation(peer), split: split) },
            // From the WhatsApp lane, New message is WhatsApp's (it says when WhatsApp can't
            // send, with Link WhatsApp and the Text side to pick): never a text by default.
            onNew: { nav.show(lanes && lane == .whatsapp ? .whatsappNew : .newMessage, split: split) },
            onQuery: { q in
                typing.messagesQuery = q
                model.whatsapp.setQuery(q)
            },
            onFavourite: { model.toggleFavourite($0) },
            onCopy: { copy($0) },
            onDelete: { peer in deleteConversation(peer) },
            onSettings: { openSettings() },
            onRefresh: { [model] in
                async let texts: Void = model.sms.refresh()
                async let whatsapp: Void = model.whatsapp.refresh()
                _ = await (texts, whatsapp)
            },
            onLane: { typing.messagesLane = $0 },
            onChat: { chatId in
                if let number = WhatsAppText.newChatNumber(chatId) {
                    // A first send to a number Link hasn't answered: New message for it, with its sends.
                    typing.retargetNewWhatsApp(ContactText.number(number))
                    nav.show(.whatsappNew, split: split)
                } else {
                    nav.show(.whatsappChat(chatId), split: split)
                }
            },
            onWhatsApp: { action in
                switch action {
                case .settings: nav.show(.whatsappSettings, split: split)
                case .resume: resumeWhatsApp()
                }
            },
            onMoreChats: { model.whatsapp.loadMoreChats() }
        )
    }

    /// "Delete conversation?" answered: its messages go, with its draft; unfolded, the
    /// conversation open on the right closes.
    private func deleteConversation(_ peer: String) {
        model.sms.deleteConversation(peer: peer)
        typing.drafts[peer] = nil
        if split, case .conversation(peer)? = nav.detail.first { nav.detail = [] }
    }

    private func conversationScreen(_ peer: String) -> some View {
        let sms = model.sms
        let wa = model.whatsapp
        let chat = wa.directChat(forPeer: peer)
        let draft = typing.drafts[peer] ?? ""
        return ConversationScreen(
            state: ConversationUiState(
                peer: peer,
                contact: SMSRules.contact(peer: peer, names: model.contactNames),
                items: sms.thread(peer: peer, calendar: smsCalendar),
                draft: draft,
                check: sms.composer(draft),
                banner: sms.banner,
                offline: sms.offline,
                composerOn: sms.composerOn,
                lanes: wa.shown,
                whatsappChat: chat?.chatId,
                whatsappUnread: (chat?.unread ?? 0) > 0,
                movedNote: typing.movedToTexts.contains(peer)
            ),
            onDraft: {
                typing.drafts[peer] = $0
                if $0.isEmpty { typing.movedToTexts.remove(peer) }
            },
            onSend: {
                if case .started = model.sms.send(to: peer, body: typing.drafts[peer] ?? "") {
                    typing.drafts[peer] = nil
                    typing.movedToTexts.remove(peer)
                }
            },
            onAction: { action, id in model.sms.perform(action, on: id) },
            onCall: { place(peer, fromKeypad: false) },
            onTitle: SMSRules.looksLikeNumber(peer)
                ? { nav.push(.person(PersonRules.ref(for: peer, names: model.contactNames)), split: split) }
                : nil,
            onWhatsApp: {
                guard let chatId = chat?.chatId else { return }
                typing.messagesLane = .whatsapp
                nav.replaceTop(with: .whatsappChat(chatId), split: split)
            }
        )
    }

    private var newMessageScreen: some View {
        let sms = model.sms
        return NewMessageScreen(
            state: NewMessageUiState(
                to: typing.newTo,
                toError: typing.newToError,
                toContact: model.contactNames.match(typing.newTo),
                draft: typing.newDraft,
                check: sms.composer(typing.newDraft),
                banner: sms.banner,
                offline: sms.offline,
                composerOn: sms.composerOn,
                suggestions: typing.newTo.allSatisfy(\.isWhitespace) ? [] : model.recipientSuggestions(typing.newTo),
                lanes: model.whatsapp.shown && model.whatsapp.connection.linked
            ),
            focusOnAppear: true,
            onTo: { to in
                typing.newTo = to
                typing.newToError = nil
            },
            onDraft: { typing.newDraft = $0 },
            onSend: { sendNew() },
            onContacts: {
                Task {
                    guard let picked = await platform.pickPhoneNumber() else { return }
                    typing.newTo = KeypadText.input(ContactNumber.dialable(picked))
                    typing.newToError = nil
                }
            },
            onPick: { result in
                typing.newTo = KeypadText.input(result.dialable)
                typing.newToError = nil
            },
            onWhatsApp: {
                // "To" goes along only to an empty WhatsApp side: each side keeps its own person
                // and text, and a text never moves to someone else.
                typing.carryToWhatsApp()
                nav.replaceTop(with: .whatsappNew, split: split)
            }
        )
    }

    /// Send on New message: the conversation with that number takes its place.
    private func sendNew() {
        switch model.sms.send(to: typing.newTo, body: typing.newDraft) {
        case .started(let peer):
            typing.newTo = ""
            typing.newDraft = ""
            typing.newToError = nil
            nav.replaceTop(with: .conversation(peer), split: split)
        case .recipient(let refusal):
            typing.newToError = refusal
        case .body, .unavailable:
            // Send is off for these; the composer already says why.
            break
        }
    }

    // MARK: - WhatsApp (design B)

    /// A WhatsApp chat: its messages as Link holds them, the composer that sends only while
    /// WhatsApp is connected, the switch to the same person's texts, and Call through the Gateway.
    private func whatsappChatScreen(_ chatId: String) -> some View {
        let wa = model.whatsapp
        let names = model.contactNames
        let chat = wa.chats[chatId]
        let title = chat.map { WhatsAppText.title($0, names: names) } ?? WhatsAppText.lane
        let group = chat?.kindValue == .group
        let peer = chat.flatMap(WhatsAppText.smsPeer)
        let phone = chat.flatMap { $0.kindValue == .direct ? $0.phone : nil }
        let textsUnread = peer.map { p in model.sms.conversations(calendar: smsCalendar, names: names).first { $0.peer == p }.map { $0.unread > 0 } ?? false } ?? false
        let typingNow = wa.typingNow(chatId)
        let history = wa.history[chatId]
        // Link removed it, or its store is new: the screen says so instead of waiting.
        let gone = wa.gone.contains(chatId)
        return WhatsAppChatScreen(
            state: WhatsAppChatUiState(
                chatId: chatId,
                title: title,
                firstName: chat.map { WhatsAppText.firstName($0, names: names) } ?? title,
                group: group,
                members: chat?.members,
                person: phone.flatMap { names.match($0)?.name },
                items: wa.thread(chatId, names: names, calendar: smsCalendar),
                typing: typingNow.map { t in group ? t.senderName.map(WhatsAppText.typingName) ?? WhatsAppText.typing : WhatsAppText.typing },
                draft: wa.draft(chatId),
                connection: wa.connection,
                canSendHere: chat?.canSend ?? false,
                quickReplies: wa.quickReplies(chatId),
                smsPeer: peer,
                textsUnread: textsUnread,
                callNumber: phone.flatMap { SMSRules.callable(peer: $0) ? PhoneFormat.display($0) : nil },
                // Link's WhatsApp can't be read now (unavailable): what was kept shows, and a
                // chat never read says so instead of waiting.
                loading: wa.canRead && history?.loaded != true && history?.error == nil && !gone,
                error: gone ? WhatsAppText.chatGone : history?.error ?? (!wa.canRead && history?.loaded != true ? WhatsAppText.notAvailableNow : nil),
                problem: typing.whatsappProblems[chatId],
                canLink: wa.canLink,
                resuming: wa.resuming,
                resumeNote: wa.resumeNote,
                canSendPhotos: wa.canSendPhotos(chatId)
            ),
            onDraft: { text in
                typing.whatsappProblems[chatId] = nil
                model.whatsapp.setDraft(text, for: chatId)
            },
            onSend: {
                switch model.whatsapp.send(chatId: chatId) {
                case .started: typing.whatsappProblems[chatId] = nil
                case .problem(let why), .unavailable(let why): typing.whatsappProblems[chatId] = why
                }
            },
            onAction: { action, id in model.whatsapp.perform(action, on: id) },
            onLane: {
                guard let peer else { return }
                typing.messagesLane = .texts
                nav.replaceTop(with: .conversation(peer), split: split)
            },
            onTextInstead: { textInstead(chatId) },
            onResume: { resumeWhatsApp() },
            onSettings: { nav.push(.whatsappSettings, split: split) },
            onCall: { if let phone { place(phone, fromKeypad: false) } },
            onOlder: { model.whatsapp.loadOlder(chatId) },
            onLoadPhoto: { model.whatsapp.loadPhoto($0) },
            onSendPhotos: { drafts in
                switch model.whatsapp.sendPhotos(chatId: chatId, drafts) {
                case .started: typing.whatsappProblems[chatId] = nil
                case .problem(let why), .unavailable(let why): typing.whatsappProblems[chatId] = why
                }
            }
        )
    }

    /// Text … instead: the draft moves to the person's texts, after what's typed there, and the
    /// texts open. Nothing is sent until Send there.
    private func textInstead(_ chatId: String) {
        guard let moved = model.whatsapp.takeDraftForText(chatId) else { return }
        let before = typing.drafts[moved.peer] ?? ""
        typing.drafts[moved.peer] = WhatsAppText.appendDraft(before, moved.text)
        if !moved.text.isEmpty { typing.movedToTexts.insert(moved.peer) }
        typing.whatsappProblems[chatId] = nil
        typing.messagesLane = .texts
        nav.replaceTop(with: .conversation(moved.peer), split: split)
    }

    /// New message › WhatsApp: the number is asked about once it's typed out or picked; Send
    /// opens the chat it went to. Each number keeps its own text (`Typing.retargetNewWhatsApp`).
    private var whatsappNewScreen: some View {
        let wa = model.whatsapp
        let to = typing.newWhatsAppTo
        let number = WhatsAppRules.normalizeNumber(to)
        return WhatsAppNewScreen(
            state: WhatsAppNewUiState(
                to: to,
                toContact: model.contactNames.match(to),
                lookup: wa.lookup(to),
                numberValid: number != nil,
                draft: typing.newWhatsAppDraft,
                connection: wa.connection,
                suggestions: to.allSatisfy(\.isWhitespace) || number != nil ? [] : model.recipientSuggestions(to),
                problem: typing.newWhatsAppProblem,
                sends: wa.newSends(to: to).map(WhatsAppText.bubble),
                canLink: wa.canLink
            ),
            onLane: {
                // "To" goes along only to an empty Text side: its own person and text stay.
                typing.carryToTexts()
                nav.replaceTop(with: .newMessage, split: split)
            },
            onTo: { value in
                typing.retargetNewWhatsApp(value)
            },
            onDraft: { value in
                typing.newWhatsAppDraft = value
                typing.newWhatsAppProblem = nil
            },
            onSend: { sendNewWhatsApp() },
            onContacts: {
                let session = wa.session
                Task {
                    guard let picked = await platform.pickPhoneNumber(), session == wa.session,
                          nav.top(split: split) == .whatsappNew else { return }
                    typing.retargetNewWhatsApp(KeypadText.input(ContactNumber.dialable(picked)))
                    model.whatsapp.lookUpNumber(typing.newWhatsAppTo)
                }
            },
            onPick: { result in
                typing.retargetNewWhatsApp(KeypadText.input(result.dialable))
                model.whatsapp.lookUpNumber(typing.newWhatsAppTo)
            },
            onLookup: { model.whatsapp.lookUpNumber(typing.newWhatsAppTo) },
            onTextInstead: {
                // Not on WhatsApp: the text goes to that number's texts, unsent.
                if let peer = typing.moveNewWhatsAppToTexts() { nav.replaceTop(with: .conversation(peer), split: split) }
            },
            onAction: { action, id in model.whatsapp.perform(action, on: id) },
            onSettings: { nav.push(.whatsappSettings, split: split) }
        )
        .onChange(of: wa.startedChat?.key) {
            // Link answered a send to a new person: their chat takes New message's place, but
            // only while New message still shows that number.
            guard nav.top(split: split) == .whatsappNew, let started = model.whatsapp.startedChat, typing.followStartedChat(started) else { return }
            model.whatsapp.startedChatShown()
            nav.replaceTop(with: .whatsappChat(started.chatId), split: split)
        }
    }

    private func sendNewWhatsApp() {
        let wa = model.whatsapp
        let to = typing.newWhatsAppTo
        switch wa.send(to: to, text: typing.newWhatsAppDraft) {
        case .started:
            typing.newWhatsAppDraft = ""
            typing.newWhatsAppProblem = nil
            // A chat Link already has: it opens at once, with the send in it.
            if case .onWhatsApp(let chatId?)? = wa.lookup(to), wa.chats[chatId] != nil {
                typing.newWhatsAppTo = ""
                nav.replaceTop(with: .whatsappChat(chatId), split: split)
            }
        case .problem(let why), .unavailable(let why):
            typing.newWhatsAppProblem = why
        }
    }

    /// WhatsApp's session ended: New message by WhatsApp, its texts per number, its problems,
    /// the search and every WhatsApp chat on screen go.
    private func forgetWhatsApp() {
        typing.forgetWhatsApp()
        // Pictures decoded for the session that ended.
        WhatsAppImages.forget()
        nav.closeWhatsApp()
    }

    /// Settings › WhatsApp. The QR code shows only while Link is in front.
    private var whatsappSettingsScreen: some View {
        let wa = model.whatsapp
        return WhatsAppSettingsScreen(
            state: WhatsAppSettingsUiState(
                connection: wa.connection, status: wa.status, linkCode: wa.linkCode?.code, linking: wa.linking, busy: wa.busy,
                checking: wa.checkingOwner || wa.resuming, error: wa.error, lockMessage: wa.lockMessage, unlinkAsked: wa.unlinkAsked,
                toast: wa.toast, mismatchHeld: wa.mismatchHeld
            ),
            hidden: scenePhase != .active,
            onReadReceipts: { model.whatsapp.setReadReceipts($0) },
            onPause: { model.whatsapp.setPaused($0) },
            onLink: { model.whatsapp.startLinking() },
            onCancelLink: { model.whatsapp.cancelLinking() },
            onUnlink: { model.whatsapp.askUnlink() },
            onConfirmUnlink: { model.whatsapp.confirmUnlink() },
            onDismissUnlink: { model.whatsapp.dismissUnlink() },
            onToastShown: { model.whatsapp.toastShown() }
        )
        .refreshable { await model.whatsapp.reloadStatus() }
        .onAppear { model.whatsapp.clearError() }
    }

    /// Resume from Messages or a chat: its own check each time (Settings isn't unlocked by
    /// it), acting only while the lane or chat it was tapped on is still there.
    private func resumeWhatsApp() {
        let scope = whatsappResumeScope
        model.whatsapp.resume(still: { whatsappResumeScope == scope })
    }

    /// Where a Resume from Messages or a chat may act (`HomeNavigation.whatsappResumeScope`).
    private var whatsappResumeScope: String {
        model.credentials == nil ? "" : nav.whatsappResumeScope(split: split, lane: typing.messagesLane)
    }

    /// Settings › WhatsApp is in front.
    private var whatsappSettingsVisible: Bool {
        homeVisible && nav.top(split: split) == .whatsappSettings
    }

    /// Settings › WhatsApp is the screen navigated to, whatever covers it for a moment (Face
    /// ID's sheet, a call): leaving it ends WhatsApp's access.
    private var whatsappSettingsOnTop: Bool {
        model.credentials != nil && nav.top(split: split) == .whatsappSettings
    }

    private var messagesVisible: Bool { homeVisible && nav.messagesVisible(split: split) }

    /// The conversation on screen, which marks its received messages read on this phone.
    private var visiblePeer: String? {
        homeVisible ? nav.visiblePeer(split: split) : nil
    }

    /// The WhatsApp chat on screen: Link reads it while it shows and marks it read.
    private var visibleChat: String? {
        homeVisible ? nav.visibleChat(split: split) : nil
    }

    private func messagesShown(_ visible: Bool) {
        if visible && !messagesWasVisible {
            Task { await model.sms.reload() }
        }
        messagesWasVisible = visible
    }

    /// A tapped notification: a text opens Messages (and its conversation once known), a
    /// line alert Settings.
    private func follow(_ route: AppRoute?) {
        guard let route, model.credentials != nil else { return }
        switch route {
        case .messages(let peer):
            // A text: Messages opens on its lane when WhatsApp shows too.
            typing.messagesLane = .texts
            if let peer {
                nav.openConversation(peer, split: split)
            } else if split {
                nav.pick(.messages)
            } else {
                nav.tab = .messages
                nav.messages = []
            }
        case .settings:
            nav.show(.settings, split: split)
        case .linkAI:
            nav.show(.settings, split: split)
            nav.push(.linkAI, split: split)
        case .call(let callId):
            if split, model.recents.entries.contains(where: { $0.callId == callId }) { selectedId = callId }
            nav.openCall(callId, split: split)
        case .assistantCall(let callId):
            nav.openAssistantCall(callId, split: split)
        case .whatsapp(let chatId):
            if let chatId {
                typing.messagesLane = .whatsapp
                nav.openWhatsApp(chatId, split: split)
            } else {
                typing.messagesLane = .whatsapp
                if split { nav.pick(.messages) } else {
                    nav.tab = .messages
                    nav.messages = []
                }
            }
        }
        model.routeHandled()
    }

    /// Sign-out: back to Contacts, with nothing typed or open.
    private func forget() {
        nav.reset()
        typing.drafts = [:]
        typing.newTo = ""
        typing.newDraft = ""
        typing.newToError = nil
        typing.contactsQuery = ""
        typing.recentsQuery = ""
        typing.messagesQuery = ""
        typing.addQuery = ""
        typing.messagesLane = .whatsapp
        typing.newWhatsAppTo = ""
        typing.newWhatsAppDraft = ""
        typing.newWhatsAppDrafts = [:]
        typing.newWhatsAppProblem = nil
        typing.whatsappProblems = [:]
        typing.movedToTexts = []
        editingFavourites = false
        addingFavourite = false
        expandedId = nil
        selectedId = nil
        keypadNote = nil
    }

    // MARK: - Dialogs

    private struct SheetDialog: Identifiable, Equatable {
        let dialog: HomeDialog
        var id: String {
            switch dialog {
            case .signOut: "signOut"
            case .offline(let deviceId): "offline:\(deviceId)"
            case .licences: "licences"
            }
        }
    }

    /// One sheet for the whole change: its steps update it in place.
    private struct AddressSheetItem: Identifiable, Equatable {
        let state: AddressChangeState
        var id: String { "address" }
    }

    private var addressItem: Binding<AddressSheetItem?> {
        Binding(
            get: {
                guard model.engine.call == nil, model.credentials != nil, let a = model.addressChange else { return nil }
                return AddressSheetItem(state: a)
            },
            set: { item in if item == nil { model.cancelAddressChange() } }
        )
    }

    private struct PendingEnrollSheetItem: Identifiable, Equatable {
        let pending: PendingEnrollLink
        var id: String { pending.target.apiBase + "|" + pending.target.pin }
    }

    private var dialogItem: Binding<SheetDialog?> {
        Binding(
            get: {
                guard model.engine.call == nil, model.credentials != nil, let d = model.dialog else { return nil }
                return SheetDialog(dialog: d)
            },
            set: { item in if item == nil { model.dismissDialog() } }
        )
    }

    private var pendingEnrollItem: Binding<PendingEnrollSheetItem?> {
        Binding(
            get: {
                guard model.engine.call == nil, model.credentials == nil, let p = model.pendingEnrollLink else { return nil }
                return PendingEnrollSheetItem(pending: p)
            },
            set: { item in if item == nil { model.dismissExternalEnroll() } }
        )
    }

    @ViewBuilder private func dialog(_ d: HomeDialog) -> some View {
        switch d {
        case .signOut(let busy):
            SignOutSheet(busy: busy, onCancel: { model.dismissDialog() }, onSignOut: { model.signOut() })
        case .offline(let deviceId):
            OfflineSignOutSheet(deviceId: deviceId, onCancel: { model.dismissDialog() }, onSignOutHere: { model.signOutHere() })
        case .licences:
            LicencesSheet(onClose: { model.dismissDialog() })
        }
    }

    // MARK: - Calls

    @ViewBuilder private func callScreen(_ call: CallUi) -> some View {
        if call.phase == .connected {
            TimelineView(.periodic(from: .now, by: 1)) { context in
                renderCallScreen(call, now: context.date)
            }
        } else {
            renderCallScreen(call, now: Date())
        }
    }

    private func renderCallScreen(_ call: CallUi, now: Date) -> some View {
        CallScreen(
            call: call,
            now: now,
            contactId: model.contactNames.person(for: call.number)?.id,
            keypadOpen: keypadOpen,
            transcribe: TranscribeRules.state(call, shown: model.settings.transcripts != nil),
            declineToAssistant: model.declineSendsToAssistant,
            onAnswer: { answer() },
            onDecline: { model.engine.end() },
            onMute: { model.engine.setMuted($0) },
            onToggleKeypad: { keypadOpen.toggle() },
            onDtmf: { model.engine.sendDtmf($0) },
            onSelectRoute: { model.engine.selectRoute($0) },
            onEnd: { model.engine.end() },
            onTranscribe: { model.engine.setTranscribe($0) }
        )
    }

    private func answer() {
        guard platform.microphonePermission() == .undetermined else {
            model.engine.answer()
            return
        }
        Task {
            _ = await platform.requestMicrophone()
            model.engine.answer()
        }
    }

    // MARK: - Foreground

    private func sceneChanged(_ phase: ScenePhase) {
        switch phase {
        case .active:
            if model.credentialsLocked { model.loadCredentials() }
            // A photo changed in Contacts meanwhile comes with the index read again
            // (`contactNames.revision` above); unchanged contacts keep their photos.
            model.foreground(true)
            Task { permissions = await platform.permissions() }
        case .background:
            model.foreground(false)
        default:
            break
        }
    }
}
